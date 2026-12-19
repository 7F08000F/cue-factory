package com.cuefactory.core.audio

import com.cuefactory.core.cue.SplitCueValidation
import com.cuefactory.core.model.CueSheet
import com.cuefactory.core.model.CueTrack
import com.cuefactory.core.model.SampleRange

/**
 * Computes per-track sample ranges from a CUE sheet.
 *
 * Boundaries use INDEX 01 and the next track's INDEX 01 (or source EOF).
 * The first track's pre-start samples are not exported separately. INDEX 00 does not change boundaries.
 */
object TrackRangeCalculator {

    data class TrackRange(
        val track: CueTrack,
        val trackIndex: Int,
        val range: SampleRange,
    )

    fun ranges(
        sheet: CueSheet,
        totalSamples: Long,
        sampleRate: Int = 44_100,
    ): List<TrackRange> {
        require(totalSamples > 0) { "Source FLAC has no known positive sample count" }
        require(sampleRate > 0) { "Invalid source sample rate: $sampleRate" }
        val tracks = SplitCueValidation.tracks(sheet)
        val starts = tracks.map { track ->
            for (index in track.indexes) {
                require(index.time.toSamples(sampleRate) in 0 until totalSamples) {
                    "Track ${track.number} INDEX ${index.number} is outside the source ($totalSamples samples)"
                }
            }
            track.index(1)!!.time.toSamples(sampleRate)
        }
        return tracks.mapIndexed { i, track ->
            val start = starts[i]
            val end = starts.getOrElse(i + 1) { totalSamples }
            require(start < end) { "Track ${track.number} has an empty or reversed sample range" }
            TrackRange(track, i, SampleRange(start, end))
        }
    }
}
