package com.gppfrc.video

internal object ExportTiming {
    fun between(previousUs: Long, currentUs: Long, factor: Int, emit: (Long, Float) -> Unit) {
        var lastUs = previousUs
        for (step in 1 until factor) {
            val ptsUs = previousUs + (currentUs - previousUs) * step / factor
            if (ptsUs > lastUs && ptsUs < currentUs) {
                emit(ptsUs, step.toFloat() / factor)
                lastUs = ptsUs
            }
        }
    }

    fun endUs(lastUs: Long, declaredDurationUs: Long, lastIntervalUs: Long, nominalFps: Double): Long =
        if (declaredDurationUs > lastUs) declaredDurationUs else {
            val fallback = (1_000_000 / nominalFps).toLong().coerceAtLeast(1)
            lastUs + lastIntervalUs.takeIf { it > 0 }.let { it ?: fallback }
        }
}
