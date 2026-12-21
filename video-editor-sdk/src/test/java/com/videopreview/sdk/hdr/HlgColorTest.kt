package com.videopreview.sdk.hdr

import org.junit.Assert.assertEquals
import org.junit.Test

class HlgColorTest {

    @Test
    fun oetfKnownPoints() {
        assertEquals(0.0, HlgColor.oetf(0.0), 1e-9)
        assertEquals(0.5, HlgColor.oetf(1.0 / 12.0), 1e-9)
        assertEquals(1.0, HlgColor.oetf(1.0), 1e-6)
    }

    @Test
    fun oetfRoundTrip() {
        var x = 0.0
        while (x <= 1.0) {
            val signal = HlgColor.oetf(x)
            val linear = HlgColor.inverseOetf(signal)
            assertEquals("x=$x", x, linear, 1e-6)
            x += 0.05
        }
    }

    @Test
    fun ootfWhiteStaysWhite() {
        val white = HlgColor.ootf(doubleArrayOf(1.0, 1.0, 1.0))
        assertEquals(1.0, white[0], 1e-9)
        assertEquals(1.0, white[1], 1e-9)
        assertEquals(1.0, white[2], 1e-9)
    }

    @Test
    fun bt2020ToBt709WhiteStaysWhite() {
        val white = HlgColor.bt2020ToBt709(doubleArrayOf(1.0, 1.0, 1.0))
        assertEquals(1.0, white[0], 3e-4)
        assertEquals(1.0, white[1], 3e-4)
        assertEquals(1.0, white[2], 3e-4)
    }

    @Test
    fun bt2020ToBt709KeepsNeutralGray() {
        val gray = HlgColor.bt2020ToBt709(doubleArrayOf(0.5, 0.5, 0.5))
        assertEquals(0.5, gray[0], 1e-4)
        assertEquals(0.5, gray[1], 1e-4)
        assertEquals(0.5, gray[2], 1e-4)
    }
}
