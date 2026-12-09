package com.videopreview.crop

import org.junit.Assert.assertEquals
import org.junit.Test

class CropTransformSdkTest {

    @Test
    fun fullCropProducesIdentity() {
        val m = CropTransformSdk.buildCropMatrix(0f, 0f, 1f, 1f)
        assertEquals(1f, m[0], 0.0001f)
        assertEquals(1f, m[5], 0.0001f)
        assertEquals(0f, m[12], 0.0001f)
        assertEquals(0f, m[13], 0.0001f)
    }

    @Test
    fun screenCropMapsCropRectToContentRect() {
        val base = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val m = CropTransformSdk.buildCropScreenMatrix(
            base = base,
            contentLeft = 0f,
            contentTop = 0f,
            contentWidth = 100f,
            contentHeight = 100f,
            cropLeft = 25f,
            cropTop = 25f,
            cropRight = 75f,
            cropBottom = 75f,
        )
        assertEquals(2f, m[0], 0.0001f)
        assertEquals(2f, m[4], 0.0001f)
        assertEquals(-50f, m[2], 0.0001f)
        assertEquals(-50f, m[5], 0.0001f)
    }


    @Test
    fun nonSquareCropFillsOutputWithoutLetterbox() {
        val base = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val m = CropTransformSdk.buildCropScreenMatrix(
            base = base,
            contentLeft = 0f,
            contentTop = 0f,
            contentWidth = 100f,
            contentHeight = 100f,
            cropLeft = 0f,
            cropTop = 0f,
            cropRight = 25f,
            cropBottom = 100f,
        )
        assertEquals(4f, m[0], 0.0001f)
        assertEquals(1f, m[4], 0.0001f)
        val leftTopX = m[0] * 0f + m[1] * 0f + m[2]
        val rightBottomX = m[0] * 25f + m[1] * 100f + m[2]
        assertEquals(0f, leftTopX, 0.0001f)
        assertEquals(100f, rightBottomX, 0.0001f)
    }

    @Test
    fun centerCropMapsCenterToCenter() {
        val m = CropTransformSdk.buildCropMatrix(0.25f, 0.25f, 0.75f, 0.75f)
        val x = m[0] * 0f + m[4] * 0f + m[12]
        val y = m[1] * 0f + m[5] * 0f + m[13]
        assertEquals(0f, x, 0.0001f)
        assertEquals(0f, y, 0.0001f)
        assertEquals(2f, m[0], 0.0001f)
        assertEquals(2f, m[5], 0.0001f)
    }
}
