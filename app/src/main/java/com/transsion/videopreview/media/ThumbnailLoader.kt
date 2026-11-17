package com.transsion.videopreview.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 视频缩略图加载器（单线程后台执行）。
 *
 * 数量算法：
 * 1. 按 32dp 最小可读宽度，算轨道最多能放多少张；
 * 2. 按“至少每 2 秒一张”算时长需要多少张；
 * 3. 取两者交集，并保证短素材至少 10 张、最多 20 张。
 *
 * 取帧时间点用每个格子的中心：
 *   timeUs = durationUs * (index + 0.5) / count
 *
 * 画面统一 centerCrop 成正方形：
 * - 先按视频比例取一张“能盖住正方形”的 cover；
 * - 再从 cover 中心裁出 squareSize × squareSize；
 * - 避免直接缩放成正方形导致拉伸。
 */
class ThumbnailLoader(
    private val context: Context,
    private val uri: Uri,
) {

    companion object {
        private const val TAG = "ThumbnailLoader"
        private const val MAX_THUMBNAILS = 20
    }

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile
    private var requestId = 0

    fun load(
        durationUs: Long,
        contentWidth: Int,
        contentHeight: Int,
        trackWidth: Int,
        trackHeight: Int,
        gapPx: Int,
        callback: (List<Bitmap>) -> Unit,
    ) {
        if (durationUs <= 0L || trackWidth <= 0 || trackHeight <= 0) {
            return
        }
        val width = if (contentWidth > 0) contentWidth else 16
        val height = if (contentHeight > 0) contentHeight else 9
        val contentAspect = width.toFloat() / height.toFloat()

        // 标准时间轴思路：
        // 1) 先按“最小可读缩略图宽度”算轨道最多能放几张；
        // 2) 再按“至少每 2 秒一张”算时长需要几张；
        // 3) 两者取交集，并保证至少 10 张，短素材也能铺满轨道。
        val density = context.resources.displayMetrics.density
        val minThumbWidthPx = (32f * density).roundToInt().coerceAtLeast(1)
        val maxCountByWidth = max(
            1,
            ((trackWidth + gapPx).toFloat() / (minThumbWidthPx + gapPx).toFloat()).toInt()
        ).coerceAtMost(MAX_THUMBNAILS)

        val minCount = min(10, maxCountByWidth)
        val intervalUs = max(2_000_000L, durationUs / maxCountByWidth)
        val countByDuration = ceil(durationUs.toDouble() / intervalUs.toDouble()).toInt()
        val count = countByDuration.coerceIn(minCount, maxCountByWidth)

        val slotWidth = (trackWidth - gapPx * (count - 1)).toFloat() / count
        // 所有缩略图统一成正方形：边长取槽宽和轨道高度的较小值。
        val squareSize = min(
            slotWidth.roundToInt().coerceAtLeast(1),
            trackHeight
        )

        // 先按视频比例取一张“能盖住正方形”的图，再 centerCrop 成正方形，
        // 避免 getScaledFrameAtTime 直接压成正方形导致画面拉伸。
        val coverWidth: Int
        val coverHeight: Int
        if (contentAspect >= 1f) {
            coverHeight = squareSize
            coverWidth = (squareSize * contentAspect).roundToInt().coerceAtLeast(squareSize)
        } else {
            coverWidth = squareSize
            coverHeight = (squareSize / contentAspect).roundToInt().coerceAtLeast(squareSize)
        }

        val currentRequest = ++requestId
        executor.execute {
            val bitmaps = mutableListOf<Bitmap>()
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                for (index in 0 until count) {
                    if (currentRequest != requestId) {
                        break
                    }
                    val timeUs = (durationUs * (index + 0.5) / count)
                        .toLong()
                        .coerceIn(0L, (durationUs - 1L).coerceAtLeast(0L))
                    val bitmap = extractFrame(
                        retriever,
                        timeUs,
                        coverWidth,
                        coverHeight,
                        squareSize
                    )
                    // 失败也保留槽位，避免列表变短导致后续缩略图与时间点错位
                    bitmaps.add(bitmap ?: createPlaceholder(squareSize))
                }
            } catch (exception: Throwable) {
                Log.w(TAG, "加载缩略图失败", exception)
            } finally {
                runCatching { retriever.release() }
            }

            if (currentRequest != requestId) {
                bitmaps.forEach { bitmap ->
                    if (!bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                }
                return@execute
            }
            callback(bitmaps)
        }
    }

    fun release() {
        requestId += 1
        executor.shutdownNow()
    }

    private fun extractFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        width: Int,
        height: Int,
        squareSize: Int,
    ): Bitmap? {
        return try {
            val cover = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    width,
                    height
                )
            } else {
                val original = retriever.getFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST
                )
                if (original == null) {
                    null
                } else {
                    Bitmap.createScaledBitmap(original, width, height, true).also {
                        if (it !== original && !original.isRecycled) {
                            original.recycle()
                        }
                    }
                }
            }
            cover?.let { centerCropToSquare(it, squareSize) }
        } catch (exception: Throwable) {
            Log.w(TAG, "取缩略图失败：timeUs=$timeUs", exception)
            null
        }
    }

    private fun createPlaceholder(size: Int): Bitmap {
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFF222222.toInt())
        }
    }

    private fun centerCropToSquare(bitmap: Bitmap, size: Int): Bitmap {
        var source = bitmap
        if (source.width < size || source.height < size) {
            val scale = max(
                size.toFloat() / source.width.toFloat(),
                size.toFloat() / source.height.toFloat()
            )
            val scaledWidth = ceil(source.width * scale).toInt().coerceAtLeast(size)
            val scaledHeight = ceil(source.height * scale).toInt().coerceAtLeast(size)
            val scaled = Bitmap.createScaledBitmap(source, scaledWidth, scaledHeight, true)
            if (scaled !== source && !source.isRecycled) {
                source.recycle()
            }
            source = scaled
        }

        val left = (source.width - size) / 2
        val top = (source.height - size) / 2
        val cropped = Bitmap.createBitmap(source, left, top, size, size)
        if (cropped !== source && !source.isRecycled) {
            source.recycle()
        }
        return cropped
    }
}