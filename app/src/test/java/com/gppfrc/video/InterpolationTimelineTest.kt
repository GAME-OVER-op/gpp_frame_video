package com.gppfrc.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InterpolationTimelineTest {
    @Test fun replacesDuplicateSlotsUsingTheWholeGapBetweenDifferentPictures() {
        val timeline = InterpolationTimeline(2)
        val samples = mutableListOf<Pair<Long, Float?>>()
        fun frame(pts: Long, change: FrameChange) {
            if (timeline.accept(pts, change) { at, weight -> samples.add(at to weight) }) samples.add(pts to null)
        }
        frame(10_000, FrameChange.Motion)
        frame(26_667, FrameChange.Duplicate)
        frame(43_333, FrameChange.Duplicate)
        assertEquals(listOf(10_000L to null), samples)
        frame(60_000, FrameChange.Motion)
        assertEquals(2, timeline.duplicates)
        assertEquals(listOf(10_000L, 18_333L, 26_667L, 35_000L, 43_333L, 51_666L, 60_000L), samples.map { it.first })
        assertEquals(0.5f, samples[3].second!!, .00001f)
        assertEquals(0.33334f, samples[2].second!!, .00001f)
    }

    @Test fun cutLongHoldAndTrailingDuplicatesNeverBlend() {
        val timeline = InterpolationTimeline(8)
        val samples = mutableListOf<Pair<Long, Float?>>()
        val flush: (Long, Float?) -> Unit = { at, weight -> samples.add(at to weight) }
        val input = listOf(
            0L to FrameChange.Motion,
            16_667L to FrameChange.Duplicate,
            33_333L to FrameChange.Cut,
            200_000L to FrameChange.Duplicate,
            216_667L to FrameChange.Motion,
            233_333L to FrameChange.Duplicate,
        )
        for ((pts, change) in input) {
            if (timeline.accept(pts, change, flush)) samples.add(pts to null)
        }
        timeline.finish(flush)
        assertEquals((input.size - 1) * 8 + 1, samples.size)
        assertEquals(input.last().first, samples.last().first)
        assertEquals(3, timeline.duplicates)
        assertTrue(samples.zipWithNext().all { (a, b) -> a.first < b.first })
        samples.forEach { assertNull(it.second) }
    }

    @Test fun sameCadenceWithSixAndEightFoldMultipliers() {
        for (factor in listOf(6, 8)) {
            val timeline = InterpolationTimeline(factor)
            val samples = mutableListOf<Pair<Long, Float?>>()
            timeline.accept(0, FrameChange.Motion) { _, _ -> error("no preceding frame") }
            timeline.accept(24_000, FrameChange.Motion) { at, weight -> samples.add(at to weight) }
            assertEquals((1 until factor).map { 24_000L * it / factor }, samples.map { it.first })
            assertEquals(0.5f, samples[factor / 2 - 1].second!!, 0f)
        }
    }
}
