package com.cuefactory.core.audio

import com.cuefactory.core.model.FileConflictPolicy
import com.cuefactory.core.model.SampleRange
import com.cuefactory.core.model.SplitError
import com.cuefactory.core.model.SplitMethod
import com.cuefactory.core.model.SplitOutcome
import java.io.File
import com.cuefactory.core.process.BoundedProcessRunner

/**
 * Splits FLAC using an external `ffmpeg` binary (lossless re-encode path).
 *
 * Suitable for Termux host tooling and for an app that ships/points to an
 * aarch64 ffmpeg. Frame-copy is not implemented here — see planner.
 *
 * For short Hybrid edge fragments, pass [sourceWindow] so ffmpeg only sees a
 * few frames instead of decoding from the start of a multi-hundred-MB album.
 */
class FfmpegFlacSplitter(
    private val ffmpegPath: String = "ffmpeg",
    private val timeoutSeconds: Long = 600,
    /** Extra LD_LIBRARY_PATH entries (app-private ffmpeg libs). */
    private val libraryPath: String? = null,
    /**
     * Full argv prefix. On Android 10+ this may be
     * `[/system/bin/linker64, /data/.../ffmpeg]` because app-data exec is blocked.
     */
    private val launchPrefix: List<String> = listOf(ffmpegPath),
) {
    data class TrackRequest(
        val trackIndex: Int,
        val trackNumber: Int,
        val range: SampleRange,
        val outputFile: File,
        val sampleRate: Int,
        /** Vorbis-style metadata for ffmpeg -metadata */
        val metadata: Map<String, String> = emptyMap(),
        val conflictPolicy: FileConflictPolicy = FileConflictPolicy.Skip,
        val cancelled: () -> Boolean = { false },
    )

    /**
     * Contiguous source frames covering [range] (or a superset). Used to build a
     * tiny temp FLAC so atrim does not walk the whole album.
     */
    data class SourceWindow(
        val frames: List<FlacFrameIndex.Frame>,
        /** Original sample number of [frames].first().startSample */
        val windowStartSample: Long,
    )

    fun splitLossless(
        sourceFlac: File,
        request: TrackRequest,
        sourceWindow: SourceWindow? = null,
    ): SplitOutcome {
        if (!sourceFlac.isFile) return fail(request, SplitError.IoError, "Source missing: ${sourceFlac.path}")
        if (request.range.lengthSamples <= 0L) return fail(request, SplitError.InvalidRange, "empty range")
        return SplitOutput.write(sourceFlac, request.outputFile, request.conflictPolicy,
            request.cancelled, request.trackIndex, request.trackNumber) { staged ->
            encode(sourceFlac, request.copy(outputFile = staged, conflictPolicy = FileConflictPolicy.Overwrite), sourceWindow)
        }
    }

    private fun encode(
        sourceFlac: File,
        request: TrackRequest,
        sourceWindow: SourceWindow? = null,
    ): SplitOutcome {
        if (!sourceFlac.isFile) {
            return fail(request, SplitError.IoError, "Source missing: ${sourceFlac.path}")
        }

        val expectedSamples = request.range.lengthSamples
        var tempWindow: File? = null
        return try {
            val sourceInfo = FlacMetadataReader().read(sourceFlac).streamInfo
            require(sourceInfo.sampleRate == request.sampleRate) { "Source sample rate mismatch" }
            require(sourceInfo.totalSamples == 0L || request.range.endSample <= sourceInfo.totalSamples) { "Range exceeds source" }
            val (inputFile, atrimStart, atrimEnd) = if (sourceWindow != null && sourceWindow.frames.isNotEmpty()) {
                val winStart = sourceWindow.windowStartSample
                val winEnd = sourceWindow.frames.last().endSample
                if (request.range.startSample < winStart || request.range.endSample > winEnd) {
                    return fail(
                        request,
                        SplitError.InvalidRange,
                        "Range ${request.range} outside window $winStart..$winEnd",
                    )
                }
                val tmp = File(
                    request.outputFile.parentFile,
                    ".ffwin-${request.trackNumber}-${System.nanoTime()}.flac",
                )
                tempWindow = tmp
                writeWindowFlac(sourceFlac, sourceWindow, tmp)
                Triple(
                    tmp,
                    request.range.startSample - winStart,
                    request.range.endSample - winStart,
                )
            } else {
                Triple(sourceFlac, request.range.startSample, request.range.endSample)
            }

            val atrim =
                "atrim=start_sample=$atrimStart:end_sample=$atrimEnd,asetpts=PTS-STARTPTS"

            val cmd = mutableListOf<String>().apply {
                addAll(if (launchPrefix.isNotEmpty()) launchPrefix else listOf(ffmpegPath))
                addAll(
                    listOf(
                        "-y", // Only our unique staging file, never the final destination.
                        "-nostdin",
                        "-hide_banner",
                        "-loglevel", "error",
                        "-i", inputFile.absolutePath,
                        // Do not accidentally select embedded cover art as output stream.
                        "-map", "0:a:0",
                        "-map_metadata", "-1",
                        "-af", atrim,
                        "-c:a", "flac",
                        // Lossless; 5 is a good speed/size tradeoff for edge fragments.
                        "-compression_level", "5",
                    ),
                )
            }
            for ((k, v) in request.metadata) {
                if (v.isEmpty()) continue
                // ffmpeg flac muxer: album_artist maps more reliably than albumartist alone.
                val key = when (k.lowercase()) {
                    "albumartist" -> "album_artist"
                    "tracknumber" -> "track"
                    else -> k
                }
                cmd += listOf("-metadata", "$key=$v")
            }
            cmd += request.outputFile.absolutePath

            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            val elf = launchPrefix.lastOrNull() ?: ffmpegPath
            File(elf).parentFile?.let { pb.directory(it) }
            if (!libraryPath.isNullOrBlank()) {
                val env = pb.environment()
                val existing = env["LD_LIBRARY_PATH"]
                env["LD_LIBRARY_PATH"] = if (existing.isNullOrBlank()) {
                    libraryPath
                } else {
                    "$libraryPath:$existing"
                }
            }
            val process = BoundedProcessRunner.run(pb, timeoutSeconds, request.cancelled)
            if (process.cancelled) return fail(request, SplitError.Cancelled, "cancelled")
            if (process.timedOut) return fail(request, SplitError.EncoderError, "ffmpeg timeout")
            if (process.exitCode != 0) {
                val detail = process.output.replace('\n', ' ').trim().take(800)
                return fail(request, SplitError.EncoderError, "ffmpeg exit ${process.exitCode}: $detail")
            }
            if (!request.outputFile.isFile || request.outputFile.length() == 0L) {
                return fail(request, SplitError.IoError, "ffmpeg produced no output")
            }

            // Parsing errors must fail closed, never turn unknown metadata into Success.
            val actual = FlacMetadataReader().read(request.outputFile).streamInfo
            require(actual.totalSamples == expectedSamples) {
                "sample count mismatch: expected $expectedSamples got ${actual.totalSamples}"
            }
            require(actual.sampleRate == sourceInfo.sampleRate && actual.channels == sourceInfo.channels &&
                actual.bitsPerSample == sourceInfo.bitsPerSample) { "Encoded stream params mismatch" }
            require(FlacRemuxWriter.audioDataOffset(request.outputFile) < request.outputFile.length()) {
                "ffmpeg produced metadata without audio frames"
            }

            SplitOutcome.Success(
                trackIndex = request.trackIndex,
                trackNumber = request.trackNumber,
                outputPath = request.outputFile.absolutePath,
                durationMs = request.range.durationMs(request.sampleRate),
                method = SplitMethod.LosslessReencode,
                range = request.range,
            )
        } catch (e: Exception) {
            SplitOutput.failure(request.trackIndex, request.trackNumber, e)
        } finally {
            tempWindow?.delete()
        }
    }

    private fun writeWindowFlac(
        source: File,
        window: SourceWindow,
        output: File,
    ) {
        val frames = window.frames
        val streamInfo = FlacMetadataReader().read(source).streamInfo
        val totalSamples = frames.sumOf { it.sampleCount.toLong() }
        FlacRemuxWriter.writeContainer(
            output = output,
            streamInfo = streamInfo,
            totalSamples = totalSamples,
            minBlockSize = frames.minOf { it.sampleCount },
            maxBlockSize = frames.maxOf { it.sampleCount },
            minFrameSize = 0,
            maxFrameSize = 0,
            metadata = emptyMap(),
            vendor = "CueFactory-FfmpegWindow",
        ) { out ->
            FlacFrameRenumber.copyRenumbered(
                source = source,
                frames = frames,
                out = out,
                baseSample = 0L,
                baseFrameIndex = 0,
            )
        }
    }

    /**
     * Re-encode several short sample ranges of [sourceFlac] in ONE ffmpeg invocation.
     *
     * Each request carries its own [TrackRequest.outputFile]; all ranges are cut from the same
     * source with per-input `-ss` seek + `atrim`. This halves the number of process spawns for
     * Hybrid edges (leading + trailing) without changing the produced PCM.
     *
     * Callers must pass at most one request per output file and must verify the outputs
     * afterwards (this method only runs ffmpeg; it does not run SplitOutput transactions).
     */
    fun splitLosslessBatch(
        sourceFlac: File,
        requests: List<TrackRequest>,
        windows: List<SourceWindow?>? = null,
    ): List<SplitOutcome> {
        if (requests.isEmpty()) return emptyList()
        if (requests.size == 1) {
            return listOf(splitLossless(sourceFlac, requests[0], windows?.getOrNull(0)))
        }
        if (!sourceFlac.isFile) {
            return requests.map { fail(it, SplitError.IoError, "Source missing: ${sourceFlac.path}") }
        }
        if (requests.any { it.range.lengthSamples <= 0L }) {
            return requests.map {
                if (it.range.lengthSamples <= 0L) fail(it, SplitError.InvalidRange, "empty range")
                else fail(it, SplitError.InvalidRange, "batch rejected: another range was empty")
            }
        }
        val tempWindows = mutableListOf<File>()
        try {
            val sourceInfo = FlacMetadataReader().read(sourceFlac).streamInfo
            for ((index, request) in requests.withIndex()) {
                if (sourceInfo.sampleRate != request.sampleRate) {
                    return requests.map { fail(it, SplitError.EncoderError, "Source sample rate mismatch") }
                }
                if (sourceInfo.totalSamples != 0L && request.range.endSample > sourceInfo.totalSamples) {
                    return requests.map { fail(it, SplitError.InvalidRange, "Range exceeds source") }
                }
            }
            // Build one tiny window per request when given; otherwise seek the source directly.
            val inputs = requests.mapIndexed { i, request ->
                val window = windows?.getOrNull(i)
                if (window != null && window.frames.isNotEmpty()) {
                    val winStart = window.windowStartSample
                    val winEnd = window.frames.last().endSample
                    if (request.range.startSample < winStart || request.range.endSample > winEnd) {
                        return requests.map { fail(it, SplitError.InvalidRange, "Range ${it.range} outside window $winStart..$winEnd") }
                    }
                    val tmp = File(request.outputFile.parentFile, ".ffwin-${request.trackNumber}-${System.nanoTime()}-$i.flac")
                    tempWindows += tmp
                    writeWindowFlac(sourceFlac, window, tmp)
                    WindowInput(tmp, request.range.startSample - winStart, request.range.endSample - winStart)
                } else {
                    WindowInput(sourceFlac, request.range.startSample, request.range.endSample)
                }
            }
            val cmd = mutableListOf<String>()
            cmd += if (launchPrefix.isNotEmpty()) launchPrefix else listOf(ffmpegPath)
            cmd += listOf("-y", "-nostdin", "-hide_banner", "-loglevel", "error")
            for (input in inputs) {
                cmd += listOf("-i", input.inputFile.absolutePath)
            }
            // One filter graph cutting each input to its exact sample range. Ranges are always
            // relative to the (window) input; we never use time-based -ss because microsecond
            // rounding of the timestamp can be off by one sample.
            val graph = inputs.mapIndexed { i, input ->
                "[$i:a:0]atrim=start_sample=${input.startSample}:end_sample=${input.endSample},asetpts=PTS-STARTPTS[e$i]"
            }.joinToString(";")
            cmd += "-filter_complex"
            cmd += graph
            for (i in requests.indices) {
                cmd += listOf("-map", "[e$i]", "-map_metadata", "-1", "-c:a", "flac", "-compression_level", "5", "-f", "flac")
                val request = requests[i]
                for ((k, v) in request.metadata) {
                    if (v.isEmpty()) continue
                    val key = when (k.lowercase()) {
                        "albumartist" -> "album_artist"
                        "tracknumber" -> "track"
                        else -> k
                    }
                    cmd += listOf("-metadata", "$key=$v")
                }
                cmd += request.outputFile.absolutePath
            }
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            val elf = launchPrefix.lastOrNull() ?: ffmpegPath
            File(elf).parentFile?.let { pb.directory(it) }
            if (!libraryPath.isNullOrBlank()) {
                val env = pb.environment()
                val existing = env["LD_LIBRARY_PATH"]
                env["LD_LIBRARY_PATH"] = if (existing.isNullOrBlank()) libraryPath else "$libraryPath:$existing"
            }
            val cancelled = { requests.any { it.cancelled() } }
            val process = BoundedProcessRunner.run(pb, timeoutSeconds, cancelled)
            if (process.cancelled) return requests.map { fail(it, SplitError.Cancelled, "cancelled") }
            if (process.timedOut) return requests.map { fail(it, SplitError.EncoderError, "ffmpeg timeout") }
            if (process.exitCode != 0) {
                val detail = process.output.replace('\n', ' ').trim().take(800)
                return requests.map { fail(it, SplitError.EncoderError, "ffmpeg exit ${process.exitCode}: $detail") }
            }
            return requests.mapIndexed { i, request ->
                val expected = request.range.lengthSamples
                val out = request.outputFile
                if (!out.isFile || out.length() == 0L) {
                    fail(request, SplitError.IoError, "ffmpeg produced no output")
                } else {
                    try {
                        val actual = FlacMetadataReader().read(out).streamInfo
                        when {
                            actual.totalSamples != expected -> fail(
                                request, SplitError.EncoderError,
                                "sample count mismatch: expected $expected got ${actual.totalSamples}",
                            )
                            actual.sampleRate != sourceInfo.sampleRate || actual.channels != sourceInfo.channels ||
                                actual.bitsPerSample != sourceInfo.bitsPerSample ->
                                fail(request, SplitError.EncoderError, "Encoded stream params mismatch")
                            FlacRemuxWriter.audioDataOffset(out) >= out.length() ->
                                fail(request, SplitError.EncoderError, "ffmpeg produced metadata without audio frames")
                            else -> SplitOutcome.Success(
                                trackIndex = request.trackIndex,
                                trackNumber = request.trackNumber,
                                outputPath = out.absolutePath,
                                durationMs = request.range.durationMs(request.sampleRate),
                                method = SplitMethod.LosslessReencode,
                                range = request.range,
                            )
                        }
                    } catch (e: Exception) {
                        SplitOutput.failure(request.trackIndex, request.trackNumber, e)
                    }
                }
            }
        } catch (e: Exception) {
            return requests.map { SplitOutput.failure(it.trackIndex, it.trackNumber, e) }
        } finally {
            tempWindows.forEach { it.delete() }
        }
    }

    private data class WindowInput(val inputFile: File, val startSample: Long, val endSample: Long)

    private fun fail(
        request: TrackRequest,
        reason: SplitError,
        message: String,
    ) = SplitOutcome.Failure(
        trackIndex = request.trackIndex,
        trackNumber = request.trackNumber,
        reason = reason,
        message = message,
    )

}
