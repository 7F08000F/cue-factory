package com.cuefactory.core.model

enum class JobState {
    Pending,
    Running,
    Cancelling,
    Succeeded,
    PartialSuccess,
    Failed,
    Cancelled,
}

/**
 * One queue unit: typically one matched album to split.
 */
data class SplitJob(
    val id: String,
    val album: MatchedAlbum,
    val state: JobState = JobState.Pending,
    /** 0.0 .. 1.0 overall progress when known. */
    val progress: Float = 0f,
    val completedTracks: Int = 0,
    val totalTracks: Int = album.sheet.trackCount,
    val message: String? = null,
    val result: AlbumSplitResult? = null,
)

/**
 * Runtime concurrency knobs (user-adjustable).
 */
data class ConcurrencyConfig(
    /** How many album jobs run at once. */
    val jobParallelism: Int = 1,
    /** Worker threads for CPU/IO bound split work. */
    val workerThreads: Int = 2,
) {
    init {
        require(jobParallelism in 1..16) { "jobParallelism must be 1..16" }
        require(workerThreads in 1..32) { "workerThreads must be 1..32" }
    }

    companion object {
        /** Prefer stability over peak throughput (mobile + large ffmpeg). */
        val Balanced = ConcurrencyConfig(jobParallelism = 1, workerThreads = 1)
        val Performance = ConcurrencyConfig(jobParallelism = 1, workerThreads = 2)
    }
}
