package com.cuefactory.core.audio

import com.cuefactory.core.model.CueSheet
import com.cuefactory.core.model.SampleRange
import com.cuefactory.core.model.SplitError
import com.cuefactory.core.model.SplitMethod

/**
 * Plans internal work for the only supported strategy, Hybrid.
 * Real aligned boundaries copy frames; unaligned boundaries reencode edges.
 * An unavailable index requires an exact full-range fallback, never heuristic copying.
 */
class FlacSplitPlanner {

    data class PlannedTrack(
        val trackIndex: Int,
        val trackNumber: Int,
        val title: String?,
        val range: SampleRange,
        val method: SplitMethod,
        val rejection: SplitError? = null,
        val note: String? = null,
    )

    data class Plan(
        val sampleRate: Int,
        val totalSamples: Long,
        val fixedBlockSize: Int?,
        val tracks: List<PlannedTrack>,
        val indexVerified: Boolean = false,
    ) {
        val frameCopyCount: Int
            get() = tracks.count { it.method == SplitMethod.FrameCopy && it.rejection == null }
        val hybridCount: Int
            get() = tracks.count { it.method == SplitMethod.HybridBoundary && it.rejection == null }
        val reencodeCount: Int
            get() = tracks.count { it.method == SplitMethod.LosslessReencode }
    }

    fun plan(
        sheet: CueSheet,
        streamInfo: FlacMetadataReader.StreamInfo,
        frameIndex: FlacFrameIndex.Index? = null,
    ): Plan = plan(
        TrackRangeCalculator.ranges(sheet, streamInfo.totalSamples, streamInfo.sampleRate), streamInfo, frameIndex,
    )

    internal fun plan(
        ranges: List<TrackRangeCalculator.TrackRange>,
        streamInfo: FlacMetadataReader.StreamInfo,
        frameIndex: FlacFrameIndex.Index?,
    ): Plan {
        val fixed = streamInfo.minBlockSize
            .takeIf { it > 0 && it == streamInfo.maxBlockSize }

        val tracks = ranges.map { tr ->
            val method = when {
                frameIndex == null -> SplitMethod.LosslessReencode
                frameIndex.findBoundary(tr.range.startSample) != null &&
                    frameIndex.findBoundary(tr.range.endSample) != null -> SplitMethod.FrameCopy
                else -> SplitMethod.HybridBoundary
            }
            PlannedTrack(
                trackIndex = tr.trackIndex,
                trackNumber = tr.track.number,
                title = tr.track.title,
                range = tr.range,
                method = method,
                note = when (method) {
                    SplitMethod.FrameCopy -> "hybrid: aligned (index verified)"
                    SplitMethod.HybridBoundary -> "hybrid: edge re-encode + interior frame copy"
                    SplitMethod.LosslessReencode -> "hybrid fallback: frame index unavailable"
                },
            )
        }

        return Plan(
            sampleRate = streamInfo.sampleRate,
            totalSamples = streamInfo.totalSamples,
            fixedBlockSize = fixed,
            tracks = tracks,
            indexVerified = frameIndex != null,
        )
    }

}
