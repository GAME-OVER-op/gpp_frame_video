package com.gppfrc.video

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class FrameDifferenceTest {
    @Test fun zeroKeepsEvenIdenticalFramesAndOneStartsFiltering() {
        val repeat = tiles(Triple(0, 0, 0))
        assertEquals(FrameChange.Motion, classify(0, repeat))
        assertEquals(FrameChange.Duplicate, classify(1, repeat))
    }

    @Test fun defaultKeepsSmallLocalMotionThatHigherSensitivityCanFilter() {
        val smallChange = tiles(Triple(6, 32, 16), Triple(0, 0, 0))
        val compressionNoise = tiles(Triple(2, 0, 0))
        assertEquals(FrameChange.Motion, classify(50, smallChange))
        assertEquals(FrameChange.Duplicate, classify(100, smallChange))
        assertEquals(FrameChange.Motion, classify(20, compressionNoise))
        assertEquals(FrameChange.Duplicate, classify(50, compressionNoise))
    }

    @Test fun cutDetectionDoesNotDependOnSensitivity() {
        val cut = tiles(Triple(65, 180, 128), Triple(55, 240, 144))
        for (level in 0..100) assertEquals(FrameChange.Cut, classify(level, cut))
    }

    private fun classify(level: Int, tiles: ByteBuffer) = FrameDifference(level).classify(tiles, tiles.capacity() / 4)

    private fun tiles(vararg values: Triple<Int, Int, Int>) = ByteBuffer.allocate(values.size * 4).apply {
        for ((mean, changed, strong) in values) {
            put(mean.toByte()).put(changed.toByte()).put(strong.toByte()).put(0)
        }
    }
}
