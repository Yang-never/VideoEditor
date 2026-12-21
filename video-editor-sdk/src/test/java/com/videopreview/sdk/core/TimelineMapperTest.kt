package com.videopreview.sdk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TimelineMapperTest {

    private val sourceDuration = 10_000_000L
    private val segments = listOf(
        SpeedSegment(2_000_000L, 4_000_000L, 0.5f),
        SpeedSegment(6_000_000L, 8_000_000L, 2f),
    )

    @Test
    fun outputDurationCountsGapsAndSegments() {
        // 2s 正常 + 2s/0.5=4s + 2s 正常 + 2s/2=1s + 2s 正常 = 11s
        assertEquals(11_000_000L, TimelineMapper.outputDurationUs(sourceDuration, segments))
    }

    @Test
    fun sourceToOutput() {
        assertEquals(1_000_000L, TimelineMapper.sourceToOutputUs(1_000_000L, segments))
        assertEquals(2_000_000L, TimelineMapper.sourceToOutputUs(2_000_000L, segments))
        assertEquals(4_000_000L, TimelineMapper.sourceToOutputUs(3_000_000L, segments))
        assertEquals(6_000_000L, TimelineMapper.sourceToOutputUs(4_000_000L, segments))
        assertEquals(8_000_000L, TimelineMapper.sourceToOutputUs(6_000_000L, segments))
        assertEquals(8_500_000L, TimelineMapper.sourceToOutputUs(7_000_000L, segments))
        assertEquals(9_000_000L, TimelineMapper.sourceToOutputUs(8_000_000L, segments))
        assertEquals(11_000_000L, TimelineMapper.sourceToOutputUs(10_000_000L, segments))
    }

    @Test
    fun outputToSource() {
        assertEquals(1_000_000L, TimelineMapper.outputToSourceUs(1_000_000L, segments))
        assertEquals(2_000_000L, TimelineMapper.outputToSourceUs(2_000_000L, segments))
        assertEquals(3_000_000L, TimelineMapper.outputToSourceUs(4_000_000L, segments))
        assertEquals(4_000_000L, TimelineMapper.outputToSourceUs(6_000_000L, segments))
        assertEquals(5_000_000L, TimelineMapper.outputToSourceUs(7_000_000L, segments))
        assertEquals(6_000_000L, TimelineMapper.outputToSourceUs(8_000_000L, segments))
        assertEquals(8_000_000L, TimelineMapper.outputToSourceUs(9_000_000L, segments))
        assertEquals(9_000_000L, TimelineMapper.outputToSourceUs(10_000_000L, segments))
        assertEquals(10_000_000L, TimelineMapper.outputToSourceUs(11_000_000L, segments))
    }

    @Test
    fun speedAtSourceUsesSegmentOrNormal() {
        assertEquals(1f, TimelineMapper.speedAtSource(1_000_000L, segments))
        assertEquals(0.5f, TimelineMapper.speedAtSource(3_000_000L, segments))
        assertEquals(2f, TimelineMapper.speedAtSource(7_000_000L, segments))
        assertEquals(1f, TimelineMapper.speedAtSource(9_000_000L, segments))
    }

    @Test
    fun overlappingSegmentsAreClipped() {
        val raw = listOf(
            SpeedSegment(0L, 5_000_000L, 0.5f),
            SpeedSegment(3_000_000L, 6_000_000L, 2f),
        )
        val sanitized = TimelineMapper.sanitize(10_000_000L, raw)
        assertEquals(2, sanitized.size)
        assertEquals(5_000_000L, sanitized[1].startUs)
    }

    @Test
    fun speedRampIsIntegratedAndInvertible() {
        val ramp = SpeedSegment(2_000_000L, 6_000_000L, 1f, 0.5f)
        val output = TimelineMapper.segmentOutputDurationUs(ramp)
        // ∫ 4s / (1 → 0.5) = 4 * ln(0.5) / (0.5 - 1) ≈ 5.545s
        assertTrue(abs(output - 5_545_000L) <= 2_000L)

        val midOutput = TimelineMapper.segmentSourceToOutput(ramp, 2_000_000L)
        val back = TimelineMapper.segmentOutputToSource(ramp, midOutput)
        assertTrue(abs(back - 2_000_000L) <= 2_000L)

        val atEnd = TimelineMapper.segmentOutputToSource(ramp, output)
        assertTrue(abs(atEnd - 4_000_000L) <= 2_000L)
    }
}
