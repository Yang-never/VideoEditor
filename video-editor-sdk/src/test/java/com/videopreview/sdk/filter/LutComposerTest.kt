package com.videopreview.sdk.filter

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class LutComposerTest {

    private fun invertLut(size: Int = 5): LutData {
        val values = FloatArray(size * size * size * 3)
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val index = ((b * size + g) * size + r) * 3
                    values[index] = 1f - r / (size - 1f)
                    values[index + 1] = 1f - g / (size - 1f)
                    values[index + 2] = 1f - b / (size - 1f)
                }
            }
        }
        return LutData(size, values)
    }

    @Test
    fun identityKeepsColor() {
        val identity = LutComposer.identity()
        val sampled = LutComposer.sample(identity, 0.25f, 0.5f, 0.75f)
        assertArrayEquals(floatArrayOf(0.25f, 0.5f, 0.75f), sampled, 0.01f)
    }

    @Test
    fun invertLutFlipsChannels() {
        val sampled = LutComposer.sample(invertLut(), 0.25f, 0.5f, 0.75f)
        assertArrayEquals(floatArrayOf(0.75f, 0.5f, 0.25f), sampled, 0.02f)
    }
}
