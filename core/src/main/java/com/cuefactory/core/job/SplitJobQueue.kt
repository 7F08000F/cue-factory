package com.cuefactory.core.job

import com.cuefactory.core.audio.AlbumSplitCoordinator
import com.cuefactory.core.model.AlbumSplitResult
import com.cuefactory.core.model.ConcurrencyConfig
import com.cuefactory.core.model.FileConflictPolicy
import com.cuefactory.core.model.JobState
import com.cuefactory.core.model.MatchedAlbum
import com.cuefactory.core.model.SplitError
import com.cuefactory.core.model.SplitJob
import com.cuefactory.core.model.SplitMethod
import com.cuefactory.core.model.SplitOutcome
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/** Process-local queue. Each pending or running attempt owns its cancellation token. */
class SplitJobQueue(
    private val coordinatorFactory: () -> AlbumSplitCoordinator = { AlbumSplitCoordinator() },
    initialConcurrency: ConcurrencyConfig = ConcurrencyConfig.Balanced,
    private val listener: ((List<SplitJob>) -> Unit)? = null,
) {
    private val lock = Any()
    private var concurrency = initialConcurrency
    private val jobs = mutableMapOf<String, SplitJob>()
    private val attempts = mutableMapOf<String, Attempt>()
    private var closed = false
    private var notificationPending = false
    private var publishing = false
    private val pool = ThreadPoolExecutor(
        initialConcurrency.jobParallelism, initialConcurrency.jobParallelism,
        0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(),
    )

    private inner class Attempt(
        val id: String,
        val outputRoot: File,
        val directoryTemplate: String,
        val fileNameTemplate: String,
        val conflictPolicy: FileConflictPolicy,
    ) : Runnable {
        val cancelled = AtomicBoolean(false)
        override fun run() = runAttempt(this)
    }

    fun snapshot(): List<SplitJob> = synchronized(lock) { snapshotLocked() }

    fun setConcurrency(config: ConcurrencyConfig) = synchronized(lock) {
        if (closed) return@synchronized
        concurrency = config
        val size = config.jobParallelism
        if (size > pool.maximumPoolSize) {
            pool.maximumPoolSize = size
            pool.corePoolSize = size
        } else {
            pool.corePoolSize = size
            pool.maximumPoolSize = size
        }
    }

    fun enqueue(
        album: MatchedAlbum,
        outputRoot: File,
        directoryTemplate: String = "{album_artist}/{album}",
        fileNameTemplate: String = "{track:02d}. {title}",
        conflictPolicy: FileConflictPolicy = FileConflictPolicy.Skip,
    ): String {
        val id = UUID.randomUUID().toString()
        synchronized(lock) {
            check(!closed) { "Split queue is closed" }
            scheduleLocked(SplitJob(id, album), Attempt(id, outputRoot, directoryTemplate, fileNameTemplate, conflictPolicy))
        }
        publish()
        return id
    }

    fun cancel(jobId: String) {
        synchronized(lock) {
            if (!cancelLocked(jobId)) return
        }
        publish()
    }

    /** Returns whether a fresh attempt was queued. */
    fun retry(
        jobId: String,
        outputRoot: File,
        directoryTemplate: String = "{album_artist}/{album}",
        fileNameTemplate: String = "{track:02d}. {title}",
        conflictPolicy: FileConflictPolicy = FileConflictPolicy.Skip,
    ): Boolean {
        synchronized(lock) {
            if (closed) return false
            val existing = jobs[jobId] ?: return false
            if (existing.state !in RETRYABLE) return false
            val job = SplitJob(jobId, existing.album, message = "等待重试…")
            scheduleLocked(job, Attempt(jobId, outputRoot, directoryTemplate, fileNameTemplate, conflictPolicy))
        }
        publish()
        return true
    }

    /** Close permanently without waiting for active attempts to finish cleaning up. */
    fun shutdown() {
        synchronized(lock) {
            if (closed) return
            closed = true
            attempts.keys.toList().forEach { cancelLocked(it) }
            pool.shutdown()
        }
        publish()
    }

    private fun scheduleLocked(job: SplitJob, attempt: Attempt) {
        // Workers take the same lock before starting, so they cannot see a half-registered attempt.
        pool.execute(attempt)
        attempts[job.id] = attempt
        putLocked(job)
    }

    private fun cancelLocked(id: String): Boolean {
        val attempt = attempts[id] ?: return false
        val job = jobs.getValue(id)
        return when (job.state) {
            JobState.Pending -> {
                attempt.cancelled.set(true)
                attempts.remove(id)
                pool.remove(attempt)
                putLocked(job.copy(state = JobState.Cancelled, message = "已取消"))
                true
            }
            JobState.Running -> {
                attempt.cancelled.set(true)
                putLocked(job.copy(state = JobState.Cancelling, message = "正在取消…"))
                true
            }
            else -> false
        }
    }

    private fun runAttempt(attempt: Attempt) {
        val (job, workerThreads) = synchronized(lock) {
            if (attempts[attempt.id] !== attempt) return
            val job = jobs.getValue(attempt.id)
            putLocked(job.copy(state = JobState.Running, message = "准备中…"))
            job to concurrency.workerThreads
        }
        var result: AlbumSplitResult? = null
        var failure: Exception? = null
        try {
            publish()
            if (attempt.cancelled.get()) return
            val totalTracks = job.totalTracks.coerceAtLeast(1)
            val prepWeight = 0.08f
            result = coordinatorFactory().split(AlbumSplitCoordinator.Request(
                album = job.album,
                outputRoot = attempt.outputRoot,
                directoryTemplate = attempt.directoryTemplate,
                fileNameTemplate = attempt.fileNameTemplate,
                workerThreads = workerThreads,
                conflictPolicy = attempt.conflictPolicy,
                cancelled = attempt.cancelled,
                onPhase = { message, hint ->
                    updateRunning(attempt) {
                        it.copy(message = message, progress = maxOf(it.progress, hint.coerceIn(0f, prepWeight)))
                    }
                },
                onTrackStart = { number, method ->
                    val label = when (method) {
                        SplitMethod.FrameCopy -> "FrameCopy"
                        SplitMethod.HybridBoundary -> "Hybrid"
                        SplitMethod.LosslessReencode -> "Reencode"
                    }
                    updateRunning(attempt) { it.copy(message = "正在切分轨 $number · $label") }
                },
                onTrackDone = { outcome ->
                    updateRunning(attempt) {
                        val done = (it.completedTracks + 1).coerceAtMost(totalTracks)
                        val message = when (outcome) {
                            is SplitOutcome.Success -> "轨 ${outcome.trackNumber} 完成 · ${outcome.method.name}"
                            is SplitOutcome.Skipped -> "轨 ${outcome.trackNumber} 已跳过：文件存在"
                            is SplitOutcome.Failure -> "轨 ${outcome.trackNumber ?: "?"} 失败: ${outcome.message}"
                        }
                        it.copy(completedTracks = done, progress = prepWeight + (1f - prepWeight) * done / totalTracks, message = message)
                    }
                },
            ))
        } catch (e: Exception) {
            failure = e
        } finally {
            finish(attempt, result, failure)
        }
    }

    private fun finish(attempt: Attempt, result: AlbumSplitResult?, failure: Exception?) {
        synchronized(lock) {
            if (attempts[attempt.id] !== attempt) return
            val job = jobs.getValue(attempt.id)
            val state = when {
                result?.isComplete == true -> JobState.Succeeded
                result?.successes?.isNotEmpty() == true -> JobState.PartialSuccess
                attempt.cancelled.get() -> JobState.Cancelled
                result?.skipped?.isNotEmpty() == true -> JobState.PartialSuccess
                else -> JobState.Failed
            }
            // Retire this attempt before exposing a state from which retry can enqueue another one.
            attempts.remove(attempt.id)
            val processed = result?.outcomes?.count { it !is SplitOutcome.Failure || it.reason != SplitError.Cancelled }
            putLocked(job.copy(
                state = state,
                progress = if (state == JobState.Succeeded) 1f else job.progress,
                completedTracks = processed?.coerceAtMost(job.totalTracks) ?: job.completedTracks,
                result = result,
                message = when {
                    state == JobState.Cancelled -> "已取消"
                    result != null -> resultSummary(result)
                    else -> failure?.message ?: "切分任务异常结束"
                },
            ))
        }
        publish()
    }

    private fun resultSummary(result: AlbumSplitResult): String = buildString {
        append(result.successes.size).append('/').append(result.outcomes.size).append(" written")
        if (result.skipped.isNotEmpty()) append(", ${result.skipped.size} skipped")
        if (result.failures.isNotEmpty()) append(", ${result.failures.size} fail")
        append(" · Hybrid")
        result.failures.firstOrNull { it.reason == SplitError.InvalidRange }
            ?.let { append(" · ").append(it.message) }
    }

    private fun updateRunning(attempt: Attempt, transform: (SplitJob) -> SplitJob) {
        synchronized(lock) {
            if (attempts[attempt.id] !== attempt) return
            val job = jobs.getValue(attempt.id)
            if (job.state != JobState.Running) return
            putLocked(transform(job))
        }
        publish()
    }

    private fun snapshotLocked(): List<SplitJob> = jobs.values.sortedBy { it.id }

    private fun putLocked(job: SplitJob) {
        jobs[job.id] = job
        if (listener != null) notificationPending = true
    }

    private fun publish() {
        val observe = listener ?: return
        synchronized(lock) {
            if (publishing || !notificationPending) return
            publishing = true
        }
        // Deliver in order outside the state lock. Slow or reentrant observers may skip intermediate progress.
        while (true) {
            val jobs = synchronized(lock) {
                if (!notificationPending) {
                    publishing = false
                    return
                }
                notificationPending = false
                snapshotLocked()
            }
            try {
                observe(jobs)
            } catch (e: Exception) {
                LOGGER.log(Level.WARNING, "Split queue observer failed", e)
            }
        }
    }

    private companion object {
        val RETRYABLE = setOf(JobState.Failed, JobState.Cancelled, JobState.PartialSuccess)
        val LOGGER: Logger = Logger.getLogger(SplitJobQueue::class.java.name)
    }
}
