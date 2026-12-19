package com.cuefactory.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.cuefactory.app.service.SplitForegroundService
import com.cuefactory.app.util.AppLog
import com.cuefactory.app.util.StorageAccess
import com.cuefactory.core.match.MatchEngine
import com.cuefactory.core.model.JobState
import com.cuefactory.core.model.MatchReport
import com.cuefactory.core.model.SplitJob
import com.cuefactory.core.settings.AppSettings
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

class CueFactoryViewModel(app: Application) : AndroidViewModel(app) {
    private val container = AppContainer.get(app)
    private val scanCancel = AtomicBoolean(false)

    private val _state = MutableStateFlow(
        UiState(
            settings = container.settingsRepository.get(),
            hasAllFilesAccess = StorageAccess.hasAllFilesAccess(),
            scanPathInput = container.settingsRepository.get().lastScanPath.ifBlank {
                // App cannot read Termux $HOME; samples staged on shared storage
                "/storage/emulated/0/CueFactory/samples"
            },
        ),
    )
    private fun <T> select(project: (UiState) -> T): StateFlow<T> =
        _state.map(project).distinctUntilChanged().stateIn(
            viewModelScope, SharingStarted.WhileSubscribed(5_000), project(_state.value),
        )

    val shellState = select { it.toShellUiState() }
    val scanState = select { it.toScanUiState() }
    val jobsState = select { it.jobs }
    val settingsState = select { it.toSettingsUiState() }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val jobWindow = JobUpdateWindow()
    private val jobUiFlush = Runnable {
        publishJobs()
    }

    private fun publishJobs() {
        val previous = jobWindow.visible
        val jobs = jobWindow.flush(SystemClock.uptimeMillis()) ?: return
        jobs.forEach { job ->
            val old = previous.firstOrNull { it.id == job.id }
            // Log transitions and track milestones, not historical terminal rows on every tick.
            if (old == null || old.state != job.state || old.completedTracks != job.completedTracks || old.message != job.message) {
                AppLog.i(
                    "job ${job.id.take(8)} ${job.state} " +
                        "${job.completedTracks}/${job.totalTracks} " +
                        "p=${(job.progress * 100).toInt()}% " + (job.message ?: ""),
                )
            }
        }
        _state.update { it.copy(jobs = jobs) }
    }

    // AppContainer invokes listeners on the main thread; window and callbacks share that owner.
    private val jobListener: (List<SplitJob>) -> Unit = { jobs ->
        val delay = jobWindow.offer(jobs, SystemClock.uptimeMillis())
        mainHandler.removeCallbacks(jobUiFlush)
        when (delay) {
            null -> Unit
            0L -> publishJobs()
            else -> mainHandler.postDelayed(jobUiFlush, delay)
        }
    }

    init {
        container.addJobListener(jobListener)
        AppLog.i("ViewModel ready · scan=${_state.value.scanPathInput}")
    }

    override fun onCleared() {
        container.removeJobListener(jobListener)
        mainHandler.removeCallbacks(jobUiFlush)
        scanCancel.set(true)
        super.onCleared()
    }

    fun setTab(index: Int) {
        _state.update { it.copy(activeTab = index) }
    }

    fun updateScanPath(path: String) {
        _state.update { it.copy(scanPathInput = path) }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = container.settingsRepository.update(transform)
        container.jobQueue.setConcurrency(next.concurrency)
        _state.update { it.copy(settings = next) }
    }

    fun setStorageAccess(hasAllFiles: Boolean) {
        _state.update { it.copy(hasAllFilesAccess = hasAllFiles) }
    }

    fun startScan() {
        val path = _state.value.scanPathInput.trim()
        if (path.isEmpty()) {
            _state.update { it.copy(statusMessage = "请填写要扫描的目录路径") }
            return
        }
        if (_state.value.scanning) return
        val root = File(path)
        val allFiles = StorageAccess.hasAllFilesAccess()
        _state.update { it.copy(hasAllFilesAccess = allFiles) }
        if (!allFiles) {
            AppLog.w("scan blocked: no MANAGE_EXTERNAL_STORAGE")
            _state.update {
                it.copy(statusMessage = "需要「所有文件访问」权限才能扫描相册/Music 路径。请点「授权存储」后重试。")
            }
            return
        }
        scanCancel.set(false)
        AppLog.i("scan start: $path allFiles=$allFiles")
        _state.update {
            it.copy(
                scanning = true,
                scanProgress = null,
                scanErrors = emptyList(),
                statusMessage = "正在扫描…",
                matched = emptyList(),
                ambiguous = emptyList(),
                unmatched = emptyList(),
                selectedMatchedPaths = emptySet(),
            )
        }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    require(root.exists()) { "路径不存在：$path" }
                    require(StorageAccess.canListDirectory(root)) { "无法读取目录（权限或路径不可访问）：$path" }
                    var lastProgressMs = 0L
                    container.scanner.scan(
                        roots = listOf(root),
                        cancelled = scanCancel,
                        onProgress = { progress ->
                            val now = SystemClock.uptimeMillis()
                            if (now - lastProgressMs >= 100L) {
                                lastProgressMs = now
                                _state.update { ui -> ui.copy(scanProgress = progress) }
                            }
                        },
                    )
                }
                if (result.cancelled) {
                    AppLog.i("scan cancelled")
                    _state.update {
                        it.copy(scanning = false, statusMessage = "扫描已取消", scanErrors = result.errors)
                    }
                    return@launch
                }
                val charset = container.settingsRepository.get().cueCharset
                val report: MatchReport = withContext(Dispatchers.IO) {
                    MatchEngine(charsetName = charset).match(
                        audioSources = result.audioSources,
                        externalCues = result.externalCues,
                        embeddedByAudioPath = result.embeddedByAudioPath,
                    )
                }
                ensureActive()
                if (scanCancel.get()) {
                    _state.update { it.copy(scanning = false, statusMessage = "扫描已取消") }
                    return@launch
                }
                AppLog.i(
                    "scan done audio=${result.audioSources.size} cue=${result.externalCues.size} " +
                        "embedded=${result.embeddedByAudioPath.size} matched=${report.matched.size} " +
                        "amb=${report.ambiguous.size} unmatched=${report.unmatched.size}",
                )
                container.settingsRepository.update { it.copy(lastScanPath = path) }
                _state.update {
                    it.copy(
                        scanning = false,
                        settings = container.settingsRepository.get(),
                        matched = report.matched,
                        ambiguous = report.ambiguous,
                        unmatched = report.unmatched,
                        selectedMatchedPaths = report.matched.map { m -> m.audio.path }.toSet(),
                        scanErrors = result.errors + report.cueErrors,
                        statusMessage = "扫描完成：匹配 ${report.matched.size} · 歧义 ${report.ambiguous.size} · 未匹配 ${report.unmatched.size}",
                        activeTab = 0,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e("scan failed: ${e.message}", e)
                _state.update { it.copy(scanning = false, statusMessage = "扫描失败：${e.message}") }
            }
        }
    }

    fun cancelScan() {
        AppLog.i("scan cancel requested")
        scanCancel.set(true)
    }

    fun setGlobalCharset(charsetName: String?) {
        updateSettings { it.copy(cueCharset = charsetName) }
        // Re-parse currently displayed matched albums with new charset
        val current = _state.value.matched
        if (current.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val engine = MatchEngine(charsetName = charsetName)
            val updated = current.map { album ->
                engine.reparseWithCharset(album, charsetName) ?: album
            }
            _state.update {
                if (it.matched != current || it.settings.cueCharset != charsetName) it else it.copy(
                    matched = updated,
                    statusMessage = "已用 ${charsetName ?: "自动"} 重新解析 ${updated.size} 项",
                )
            }
        }
    }

    fun reparseAlbumCharset(audioPath: String, charsetName: String?) {
        val album = _state.value.matched.firstOrNull { it.audio.path == audioPath } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val engine = MatchEngine(charsetName = charsetName)
            val next = engine.reparseWithCharset(album, charsetName) ?: return@launch
            _state.update { ui ->
                ui.copy(
                    matched = ui.matched.map { if (it == album) next else it },
                    statusMessage = "${next.sheet.title ?: next.audio.fileName} · ${charsetName ?: "自动"}",
                )
            }
        }
    }

    fun toggleMatched(path: String) {
        _state.update { ui ->
            val next = ui.selectedMatchedPaths.toMutableSet()
            if (!next.add(path)) next.remove(path)
            ui.copy(selectedMatchedPaths = next)
        }
    }

    fun selectAllMatched(select: Boolean) {
        _state.update { ui ->
            ui.copy(
                selectedMatchedPaths = if (select) {
                    ui.matched.map { it.audio.path }.toSet()
                } else {
                    emptySet()
                },
            )
        }
    }

    fun confirmAmbiguous(ambiguityIndex: Int, audioPath: String, cuePath: String) {
        val amb = _state.value.ambiguous.getOrNull(ambiguityIndex) ?: return
        val audio = amb.audioCandidates.firstOrNull { it.path == audioPath } ?: return
        val cue = amb.cueCandidates.firstOrNull { it.path == cuePath } ?: return
        val charset = _state.value.settings.cueCharset
        viewModelScope.launch {
            try {
                val album = withContext(Dispatchers.IO) {
                    MatchEngine(charsetName = charset).confirm(audio, cue)
                } ?: return@launch
                _state.update { ui ->
                    // A scan or another confirmation may have replaced this row while parsing.
                    if (amb !in ui.ambiguous || ui.settings.cueCharset != charset) ui else ui.copy(
                        matched = (ui.matched + album).distinctBy { it.audio.path },
                        ambiguous = ui.ambiguous - amb,
                        selectedMatchedPaths = ui.selectedMatchedPaths + album.audio.path,
                        statusMessage = "已确认：${album.sheet.title ?: album.audio.fileName}",
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(statusMessage = "确认失败：${e.message}") }
            }
        }
    }

    fun enqueueSelected() {
        val ui = _state.value
        if (ui.preparingJobs || ui.scanning) return
        val output = ui.settings.outputRootPath.ifBlank {
            "/storage/emulated/0/CueFactory/split-out"
        }
        val outDir = File(output)
        if (ui.settings.outputRootPath.isBlank()) {
            updateSettings { it.copy(outputRootPath = outDir.absolutePath) }
        }
        val selected = ui.matched.filter { it.audio.path in ui.selectedMatchedPaths }
        if (selected.isEmpty()) {
            _state.update { it.copy(statusMessage = "请先勾选要切分的匹配专辑") }
            return
        }
        // Only FLAC for now
        val flacOnly = selected.filter { it.audio.fileName.lowercase().endsWith(".flac") }
        if (flacOnly.isEmpty()) {
            _state.update { it.copy(statusMessage = "当前版本仅支持 FLAC 切分") }
            return
        }
        _state.update { it.copy(preparingJobs = true) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    require(outDir.isDirectory || outDir.mkdirs()) { "无法创建输出目录：$outDir" }
                }
                // hybrid-only branch: always Hybrid (needs ffmpeg for edge re-encode).
                AppLog.i(
                    "enqueue ${flacOnly.size} album(s) → ${outDir.absolutePath} strategy=Hybrid",
                )

                _state.update { it.copy(statusMessage = "正在准备 ffmpeg…") }
                val ffmpeg = withContext(Dispatchers.IO) {
                    container.ensureFfmpeg(forceReinstall = false)
                }
                AppLog.i(
                    "ffmpeg ready=${ffmpeg.ready} path=${ffmpeg.ffmpegPath} " +
                        "lib=${ffmpeg.libraryPath} msg=${ffmpeg.message}",
                )
                if (!ffmpeg.ready) {
                    _state.update {
                        it.copy(
                            statusMessage = "ffmpeg 未就绪：${ffmpeg.message}",
                            settings = container.settingsRepository.get(),
                        )
                    }
                    return@launch
                }
                updateSettings { it.copy(ffmpegPath = ffmpeg.ffmpegPath) }

                // Soft cap only — user stepper still controls 1..8; avoid runaway OOM
                val safeWorkers = ui.settings.concurrency.workerThreads.coerceIn(1, 8)
                val safeJobs = ui.settings.concurrency.jobParallelism.coerceIn(1, 4)
                container.jobQueue.setConcurrency(
                    ui.settings.concurrency.copy(
                        jobParallelism = safeJobs,
                        workerThreads = safeWorkers,
                    ),
                )

                flacOnly.forEach { album ->
                    val id = container.jobQueue.enqueue(
                        album = album,
                        outputRoot = outDir,
                        directoryTemplate = ui.settings.outputTemplate.directoryTemplate,
                        fileNameTemplate = ui.settings.outputTemplate.fileNameTemplate,
                        conflictPolicy = ui.settings.conflictPolicy,
                    )
                    AppLog.i(
                        "job $id · ${album.sheet.title ?: album.audio.fileName} · " +
                            "${album.sheet.trackCount} tracks · strategy=Hybrid · " +
                            "workers=$safeWorkers",
                    )
                }
                SplitForegroundService.start(getApplication())
                _state.update {
                    it.copy(
                        statusMessage = "已入队 ${flacOnly.size} 个任务（Hybrid）→ ${outDir.absolutePath}",
                        activeTab = 1,
                        settings = container.settingsRepository.get(),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e("enqueue crashed: ${e.message}", e)
                _state.update {
                    it.copy(statusMessage = "入队失败：${e.javaClass.simpleName}: ${e.message}")
                }
            } finally {
                _state.update { it.copy(preparingJobs = false) }
            }
        }
    }

    fun cancelJob(id: String) {
        container.jobQueue.cancel(id)
    }

    fun retryJob(id: String) {
        val out = File(
            _state.value.settings.outputRootPath.ifBlank {
                File(getApplication<Application>().getExternalFilesDir(null), "split").absolutePath
            },
        )
        val accepted = container.jobQueue.retry(
            jobId = id,
            outputRoot = out,
            directoryTemplate = _state.value.settings.outputTemplate.directoryTemplate,
            fileNameTemplate = _state.value.settings.outputTemplate.fileNameTemplate,
            conflictPolicy = _state.value.settings.conflictPolicy,
        )
        if (accepted) SplitForegroundService.start(getApplication())
    }

    fun clearStatus() {
        _state.update { it.copy(statusMessage = null) }
    }

    fun hasActiveJobs(jobs: List<SplitJob> = _state.value.jobs): Boolean =
        jobs.any {
            it.state == JobState.Running || it.state == JobState.Pending || it.state == JobState.Cancelling
        }
}
