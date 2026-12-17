package com.videopreview.sdk.filter

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import com.videopreview.sdk.core.FilterId

/**
 * 从 SDK assets/luts 读取 LUT 图。
 *
 * 图片规格：198×198 RGBA，6×6 个 33×33 tile；
 * tile 索引 = b 分量，tile 内 x = r，y = g。
 */
class LutRepository(private val context: Context) : LutProvider {

    companion object {
        private const val TAG = "LutRepository"
        const val SIZE = 33
        const val TILES = 6
        const val IMAGE_SIZE = SIZE * TILES
    }

    private val cache = mutableMapOf<FilterId, LutData>()

    override fun get(id: FilterId): LutData {
        cache[id]?.let { return it }
        val loaded = runCatching { load(id) }
            .getOrElse { exception ->
                Log.e(TAG, "加载 LUT 失败：${id.assetName}", exception)
                identity()
            }
        cache[id] = loaded
        return loaded
    }

    private fun load(id: FilterId): LutData {
        val stream = context.assets.open("luts/${id.assetName}.png")
        val bitmap = stream.use { BitmapFactory.decodeStream(it) }
            ?: error("LUT 图片解码失败：${id.assetName}")
        try {
            if (bitmap.width != IMAGE_SIZE || bitmap.height != IMAGE_SIZE) {
                error("LUT 尺寸错误：${bitmap.width}x${bitmap.height}")
            }
            val pixels = IntArray(IMAGE_SIZE * IMAGE_SIZE)
            bitmap.getPixels(pixels, 0, IMAGE_SIZE, 0, 0, IMAGE_SIZE, IMAGE_SIZE)

            val values = FloatArray(SIZE * SIZE * SIZE * 3)
            for (b in 0 until SIZE) {
                val tileX = (b % TILES) * SIZE
                val tileY = (b / TILES) * SIZE
                for (g in 0 until SIZE) {
                    val row = (tileY + g) * IMAGE_SIZE + tileX
                    for (r in 0 until SIZE) {
                        val color = pixels[row + r]
                        val index = ((b * SIZE + g) * SIZE + r) * 3
                        values[index] = ((color shr 16) and 0xFF) / 255f
                        values[index + 1] = ((color shr 8) and 0xFF) / 255f
                        values[index + 2] = (color and 0xFF) / 255f
                    }
                }
            }
            Log.i(TAG, "LUT 加载完成：${id.assetName}")
            return LutData(SIZE, values)
        } finally {
            bitmap.recycle()
        }
    }

    private fun identity(): LutData {
        val values = FloatArray(SIZE * SIZE * SIZE * 3)
        for (b in 0 until SIZE) {
            for (g in 0 until SIZE) {
                for (r in 0 until SIZE) {
                    val index = ((b * SIZE + g) * SIZE + r) * 3
                    values[index] = r / (SIZE - 1f)
                    values[index + 1] = g / (SIZE - 1f)
                    values[index + 2] = b / (SIZE - 1f)
                }
            }
        }
        return LutData(SIZE, values)
    }
}
