package com.videopreview.sdk.audio

import com.videopreview.sdk.core.SpeedSegment
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class PcmTimeStretchTest {

    private val sampleRate = 8_000
    private val seconds = 1
    private val channels = 1
    private val pcm = ShortArray(sampleRate * seconds) { index ->
        (sin(2.0 * Math.PI * 440.0 * index / sampleRate) * 12000).toInt().toShort()
    }

    @Test
    fun halfSpeedExpandsDuration() {
        val stretched = PcmTimeStretch.stretchTimeline(
            pcm = pcm,
            channels = channels,
            sampleRate = sampleRate,
            sourceDurationUs = 1_000_000L,
            segments = listOf(SpeedSegment(0L, 1_000_000L, 0.5f, 0.5f)),
        )
        val ratio = stretched.size.toDouble() / pcm.size
        assertTrue("ratio=$ratio", ratio in 1.8..2.2)
    }

    @Test
    fun doubleSpeedCompressesDuration() {
        val stretched = PcmTimeStretch.stretchTimeline(
            pcm = pcm,
            channels = channels,
            sampleRate = sampleRate,
            sourceDurationUs = 1_000_000L,
            segments = listOf(SpeedSegment(0L, 1_000_000L, 2f, 2f)),
        )
        val ratio = stretched.size.toDouble() / pcm.size
        assertTrue("ratio=$ratio", ratio in 0.4..0.7)
    }

    @Test
    fun rampSegmentKeepsSamples() {
        val stretched = PcmTimeStretch.stretchTimeline(
            pcm = pcm,
            channels = channels,
            sampleRate = sampleRate,
            sourceDurationUs = 1_000_000L,
            segments = listOf(SpeedSegment(0L, 1_000_000L, 1f, 0.5f)),
        )
        assertTrue(stretched.isNotEmpty())
    }
}
