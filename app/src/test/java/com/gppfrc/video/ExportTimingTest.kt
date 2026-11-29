package com.gppfrc.video

import org.junit.Assert.assertEquals
import org.junit.Test

class ExportTimingTest {
    @Test fun unevenIntervalsKeepOriginalTimeline() {
        val times = mutableListOf<Long>()
        ExportTiming.between(100_000, 140_000, 4) { pts, _ -> times += pts }
        ExportTiming.between(140_000, 200_000, 4) { pts, _ -> times += pts }
        assertEquals(listOf(110_000L, 120_000L, 130_000L, 155_000L, 170_000L, 185_000L), times)
    }

    @Test fun tinyIntervalNeverDuplicatesTime() {
        val times = mutableListOf<Long>()
        ExportTiming.between(10, 12, 4) { pts, _ -> times += pts }
        assertEquals(listOf(11L), times)
    }

    @Test fun tailUsesOriginalTrackDurationThenLastInterval() {
        assertEquals(175_000L, ExportTiming.endUs(150_000, 175_000, 40_000, 30.0))
        assertEquals(190_000L, ExportTiming.endUs(150_000, 0, 40_000, 30.0))
        assertEquals(40_000L, ExportTiming.endUs(0, 0, 0, 25.0))
    }
}
