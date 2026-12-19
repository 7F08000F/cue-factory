package com.cuefactory.app

import com.cuefactory.core.model.SplitJob

/** Main-thread confined. Call with a monotonic clock, never wall time. */
internal class JobUpdateWindow(private val intervalMs: Long = 250L) {
    var visible: List<SplitJob> = emptyList()
        private set
    private var pending: List<SplitJob>? = null
    private var lastFlush: Long? = null

    /** null: no update, zero: publish now, positive: remaining time to the fixed deadline. */
    fun offer(jobs: List<SplitJob>, now: Long): Long? {
        if (jobs == visible) {
            pending = null
            return null
        }
        pending = jobs
        val transition = jobs.size != visible.size || jobs.indices.any {
            jobs[it].id != visible[it].id || jobs[it].state != visible[it].state
        }
        if (transition) return 0L
        return lastFlush?.let { (intervalMs - (now - it)).coerceAtLeast(0L) } ?: 0L
    }

    fun flush(now: Long): List<SplitJob>? {
        val jobs = pending ?: return null
        pending = null
        visible = jobs
        lastFlush = now
        return jobs
    }
}
