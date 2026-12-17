package com.videopreview.sdk.adjust

import com.videopreview.sdk.core.AdjustState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdjustChainTest {

    private val chain = AdjustChain()

    @Test
    fun identityHasNoEffect() {
        val uniforms = chain.uniforms(AdjustState())
        assertFalse(uniforms.hasAdjustment)
        assertTrue(chain.activeEffectIds(AdjustState()).isEmpty())
    }

    @Test
    fun toneEffectOnly() {
        val state = AdjustState(contrast = 0.4f, exposure = 0.5f)
        val uniforms = chain.uniforms(state)
        assertEquals(0.4f, uniforms.contrast, 1e-6f)
        assertEquals(0.5f, uniforms.exposure, 1e-6f)
        assertEquals(listOf("tone"), chain.activeEffectIds(state))
        assertTrue(uniforms.hasAdjustment)
    }

    @Test
    fun effectsComposeInOrder() {
        val state = AdjustState(
            contrast = 0.2f,
            saturation = 0.3f,
            sharpen = 0.4f,
            vignette = 0.5f,
        )
        val uniforms = chain.uniforms(state)
        assertEquals(0.2f, uniforms.contrast, 1e-6f)
        assertEquals(0.3f, uniforms.saturation, 1e-6f)
        assertEquals(0.4f, uniforms.sharpen, 1e-6f)
        assertEquals(0.5f, uniforms.vignette, 1e-6f)
        assertEquals(listOf("tone", "color", "detail", "vignette"), chain.activeEffectIds(state))
        assertTrue(uniforms.hasDetail)
        assertTrue(uniforms.hasVignette)
    }

    @Test
    fun resetReturnsToIdentity() {
        val adjusted = AdjustState(
            brightness = 0.5f,
            saturation = -0.4f,
            noiseReduction = 0.6f,
        )
        assertTrue(chain.uniforms(adjusted).hasAdjustment)
        assertFalse(chain.uniforms(AdjustState()).hasAdjustment)
    }

    @Test
    fun clampedKeepsRanges() {
        val state = AdjustState(
            exposure = 9f,
            sharpen = 2f,
            vignette = -3f,
        ).clamped()
        assertEquals(2f, state.exposure, 1e-6f)
        assertEquals(1f, state.sharpen, 1e-6f)
        assertEquals(-1f, state.vignette, 1e-6f)
    }

    @Test
    fun customEffectCanBeInserted() {
        val custom = object : AdjustEffect {
            override val id = "custom"
            override val order = 5
            override fun isActive(state: AdjustState) = state.brightness != 0f
            override fun apply(builder: AdjustUniformBuilder, state: AdjustState) {
                builder.vignette = state.brightness * 2f
            }
        }
        val customChain = AdjustChain(listOf(ToneAdjustEffect, custom))
        val uniforms = customChain.uniforms(AdjustState(brightness = 0.1f))
        assertEquals(0.2f, uniforms.vignette, 1e-6f)
        assertEquals(listOf("custom", "tone"), customChain.activeEffectIds(AdjustState(brightness = 0.1f)))
    }
}
