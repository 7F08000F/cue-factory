package com.cuefactory.core.cue

import com.cuefactory.core.model.CueSheet
import com.cuefactory.core.model.CueTrack

/** Structural checks for the single-source splitter, independent of how the CUE was decoded. */
internal object SplitCueValidation {
    fun tracks(sheet: CueSheet): List<CueTrack> {
        require(sheet.files.size == 1) { "Only single-FILE CUE sheets are supported (found ${sheet.files.size} sections)" }
        val tracks = sheet.files.single().tracks
        require(tracks.isNotEmpty()) { "CUE contains no tracks" }
        var previousNumber = 0
        var previousStart = -1L
        var previousLastIndex = -1L
        for (track in tracks) {
            val label = "Track ${track.number}"
            require(track.number > previousNumber) { "$label: track numbers must be positive and strictly increasing" }
            require(track.type.equals("AUDIO", ignoreCase = true)) { "$label: non-AUDIO tracks are not supported" }
            val start = track.index(1)?.time?.toSectors()
                ?: throw IllegalArgumentException("$label: missing INDEX 01")
            require(start > previousStart) { "$label: INDEX 01 must be after the previous track start" }
            require(start > previousLastIndex) { "$label: a previous track INDEX overlaps this track" }
            var previousIndex = -1
            var previousTime = -1L
            for (index in track.indexes) {
                val time = index.time.toSectors()
                require(index.number in 0..99 && index.number > previousIndex) { "$label: INDEX numbers must be unique and increasing" }
                require(time >= previousTime) { "$label: INDEX times must not go backwards" }
                previousIndex = index.number
                previousTime = time
            }
            previousNumber = track.number
            previousStart = start
            previousLastIndex = previousTime
        }
        return tracks
    }
}