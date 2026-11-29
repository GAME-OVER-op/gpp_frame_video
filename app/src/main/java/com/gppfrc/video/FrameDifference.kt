package com.gppfrc.video

import java.nio.ByteBuffer

internal const val DEFAULT_DUPLICATE_SENSITIVITY = 50

/** Classify the GPU's RGBA8 tile summaries: mean difference, changed coverage, strong coverage. */
internal class FrameDifference(private val sensitivity: Int) {
    init {
        require(sensitivity in 0..100)
    }

    private val duplicateMean = threshold(0, 3, 8)
    private val localMean = threshold(1, 4, 8)
    private val localChanged = threshold(8, 24, 56)
    private val localStrong = threshold(4, 12, 24)

    fun classify(tiles: ByteBuffer, count: Int): FrameChange {
        var sum = 0
        var hasLocalChange = false
        var mostlyDifferent = 0
        for (i in 0 until count) {
            val mean = tiles.get(i * 4).toInt() and 255
            val changed = tiles.get(i * 4 + 1).toInt() and 255
            val strong = tiles.get(i * 4 + 2).toInt() and 255
            sum += mean
            hasLocalChange = hasLocalChange || strong >= localStrong || (changed >= localChanged && mean >= localMean)
            if (mean >= 32 && strong >= 90) mostlyDifferent++
        }
        return when {
            mostlyDifferent * 5 >= count * 4 && sum >= 45 * count -> FrameChange.Cut
            sensitivity > 0 && !hasLocalChange && sum <= duplicateMean * count -> FrameChange.Duplicate
            else -> FrameChange.Motion
        }
    }

    // The middle of the slider matches the original detector. Raising it only loosens duplicate
    // criteria; it cannot change the cut decision for a given pair of frames.
    private fun threshold(low: Int, mid: Int, high: Int): Int = if (sensitivity <= DEFAULT_DUPLICATE_SENSITIVITY) {
        low + (mid - low) * sensitivity / DEFAULT_DUPLICATE_SENSITIVITY
    } else {
        mid + (high - mid) * (sensitivity - DEFAULT_DUPLICATE_SENSITIVITY) / DEFAULT_DUPLICATE_SENSITIVITY
    }
}
