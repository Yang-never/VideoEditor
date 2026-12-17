package com.videopreview.sdk.adjust

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.videopreview.sdk.core.AdjustState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 智能调节：抽取当前帧，统计亮度分布、饱和度、色偏，再映射成一组调节参数。
 *
 * 属于应用层“轻量图像分析”，不依赖 native；结果仍走 [AdjustState]，
 * 与手动滑杆完全同一条渲染/导出链路。
 */
class SmartAdjustAnalyzer(private val context: Context) {

    suspend fun analyze(uri: Uri, positionUs: Long): AdjustState? =
        withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val frame = retriever.getFrameAtTime(
                    positionUs.coerceAtLeast(0L),
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                ) ?: return@withContext null
                val scaled = Bitmap.createScaledBitmap(frame, 64, 64, true)
                if (scaled !== frame) {
                    frame.recycle()
                }
                analyzeBitmap(scaled).also { scaled.recycle() }
            } catch (exception: Throwable) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }

    /** 纯统计逻辑，便于单元测试（Bitmap 可用 Android 单测/仪器测试）。 */
    fun analyzeBitmap(bitmap: Bitmap): AdjustState {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) {
            return AdjustState(smart = 1f)
        }
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)

        val histogram = IntArray(64)
        var sumLuma = 0.0
        var sumSaturation = 0.0
        var sumRed = 0.0
        var sumGreen = 0.0
        var sumBlue = 0.0
        var count = 0

        for (color in pixels) {
            val r = ((color shr 16) and 0xFF) / 255.0
            val g = ((color shr 8) and 0xFF) / 255.0
            val b = (color and 0xFF) / 255.0
            val luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
            val maxChannel = maxOf(r, g, b)
            val minChannel = minOf(r, g, b)
            val saturation = if (maxChannel <= 0.0) 0.0 else (maxChannel - minChannel) / maxChannel

            histogram[(luma * 63.0).toInt().coerceIn(0, 63)]++
            sumLuma += luma
            sumSaturation += saturation
            sumRed += r
            sumGreen += g
            sumBlue += b
            count++
        }

        if (count == 0) {
            return AdjustState(smart = 1f)
        }

        val meanLuma = sumLuma / count
        val meanSaturation = sumSaturation / count
        val meanRed = sumRed / count
        val meanGreen = sumGreen / count
        val meanBlue = sumBlue / count

        val p05 = percentile(histogram, 0.05)
        val p95 = percentile(histogram, 0.95)
        val dynamicRange = p95 - p05

        val brightness = ((0.5 - meanLuma) * 1.2).toFloat().coerceIn(-0.35f, 0.35f)
        val contrast = when {
            dynamicRange < 0.45 -> 0.28f
            dynamicRange > 0.90 -> -0.12f
            else -> 0.06f
        }
        val shadows = if (p05 < 0.08) 0.30f else 0f
        val highlights = if (p95 > 0.92) -0.25f else 0f
        val blacks = if (p05 > 0.12) -0.20f else 0f
        val saturation = ((0.35 - meanSaturation) * 1.5)
            .toFloat()
            .coerceIn(-0.30f, 0.35f)
        val temperature = ((meanBlue - meanRed) * 1.5)
            .toFloat()
            .coerceIn(-0.25f, 0.25f)
        val tint = ((meanGreen - (meanRed + meanBlue) / 2.0) * -1.2)
            .toFloat()
            .coerceIn(-0.20f, 0.20f)

        return AdjustState(
            contrast = contrast,
            brightness = brightness,
            exposure = (brightness * 0.6f).coerceIn(-0.5f, 0.5f),
            highlights = highlights,
            shadows = shadows,
            blacks = blacks,
            saturation = saturation,
            temperature = temperature,
            tint = tint,
            smart = 1f,
        ).clamped()
    }

    private fun percentile(histogram: IntArray, fraction: Double): Double {
        val total = histogram.sum().coerceAtLeast(1)
        val target = (total * fraction).toInt().coerceIn(0, total - 1)
        var accum = 0
        for (index in histogram.indices) {
            accum += histogram[index]
            if (accum > target) {
                return index / 63.0
            }
        }
        return 1.0
    }
}
