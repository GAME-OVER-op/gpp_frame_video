package com.gppfrc.video

internal object ExportRates {
    val multipliers = listOf(2, 3, 4, 6, 8)
}

internal enum class FrameChange { Duplicate, Motion, Cut }

/** Keep the decoded cadence, but interpolate across groups of repeated pictures. */
internal class InterpolationTimeline(private val multiplier: Int) {
    private val pending = ArrayDeque<Long>()
    private var anchorUs = -1L
    private var lastInputUs = -1L
    private var holding = false
    var duplicates = 0
        private set
    val hasAnchor get() = anchorUs >= 0

    /** Emits buffered slots *before* the new anchor. The caller renders accepted frames at their own PTS. */
    fun accept(ptsUs: Long, change: FrameChange, emit: (Long, Float?) -> Unit): Boolean {
        if (!hasAnchor) {
            anchorUs = ptsUs
            lastInputUs = ptsUs
            return true
        }
        ExportTiming.between(lastInputUs, ptsUs, multiplier) { timestamp, _ -> pending.addLast(timestamp) }
        lastInputUs = ptsUs
        val interval = ptsUs - anchorUs
        if (change == FrameChange.Duplicate) {
            duplicates++
            pending.addLast(ptsUs)
            // Flush long holds as input arrives and bound buffering even with unusually dense PTS.
            if (interval > MAX_MOTION_GAP_US || pending.size >= MAX_PENDING) {
                flush(null, emit)
                holding = true
                anchorUs = ptsUs // still showing exactly the same texture
            }
            return false
        }
        flush(ptsUs.takeIf { change == FrameChange.Motion && interval <= MAX_MOTION_GAP_US && !holding }, emit)
        anchorUs = ptsUs
        holding = false
        return true
    }

    fun finish(emit: (Long, Float?) -> Unit) = flush(null, emit)

    private fun flush(nextAnchorUs: Long?, emit: (Long, Float?) -> Unit) {
        while (pending.isNotEmpty()) {
            val timestamp = pending.removeFirst()
            val weight = nextAnchorUs?.let { (timestamp - anchorUs).toFloat() / (it - anchorUs) }
            emit(timestamp, weight)
        }
    }

    private companion object {
        const val MAX_MOTION_GAP_US = 150_000L
        const val MAX_PENDING = 2_048
    }
}
