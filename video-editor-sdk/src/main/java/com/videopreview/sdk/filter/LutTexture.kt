package com.videopreview.sdk.filter

import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把合成后的 3D LUT 上传成 GL 2D 图集纹理。
 *
 * 纹理规格与 assets 里的 LUT 图一致：198×198 RGBA，6×6 个 33×33 tile。
 * 必须在持有 EGLContext 的渲染线程调用。
 */
class LutTexture {

    companion object {
        private const val SIZE = LutRepository.SIZE
        private const val IMAGE_SIZE = LutRepository.IMAGE_SIZE
    }

    var textureId: Int = 0
        private set

    fun upload(lut: LutData) {
        require(lut.size == SIZE) { "LUT 尺寸不匹配：${lut.size}" }
        if (textureId == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            textureId = ids[0]
        }

        val buffer = ByteBuffer.allocateDirect(IMAGE_SIZE * IMAGE_SIZE * 4)
            .order(ByteOrder.nativeOrder())
        val pixels = ByteArray(IMAGE_SIZE * IMAGE_SIZE * 4)
        for (b in 0 until SIZE) {
            val tileX = (b % LutRepository.TILES) * SIZE
            val tileY = (b / LutRepository.TILES) * SIZE
            for (g in 0 until SIZE) {
                val row = (tileY + g) * IMAGE_SIZE + tileX
                for (r in 0 until SIZE) {
                    val index = ((b * SIZE + g) * SIZE + r) * 3
                    val offset = (row + r) * 4
                    pixels[offset] = toByte(lut.values[index])
                    pixels[offset + 1] = toByte(lut.values[index + 1])
                    pixels[offset + 2] = toByte(lut.values[index + 2])
                    pixels[offset + 3] = 0xFF.toByte()
                }
            }
        }
        buffer.put(pixels)
        buffer.position(0)

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA8,
            IMAGE_SIZE,
            IMAGE_SIZE,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            buffer
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    private fun toByte(value: Float): Byte =
        (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()

    fun release() {
        if (textureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
    }
}
