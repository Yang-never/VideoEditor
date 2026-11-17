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
 * 只负责按 [ThumbnailTimelineCalculator] 算出的时间点取帧：
 * - 张数：trackWidthPx = durationSeconds × pxPerSecond；
 *         count = clamp(ceil(trackWidthPx / thumbnailSizePx), 3, 40)；
 * - 时间点：每个格子取中点 timeUs = durationUs × (index + 0.5) / count；
 * - 画面统一 centerCrop 成正方形，不负责时间轴布局。
 *
 * Demo 的轨道宽度固定为屏幕可用宽度，所以 pxPerSecond 由
 * “轨道宽度 ÷ 时长”反算；以后加时间轴缩放时传真实 pxPerSecond 即可。
 */
class ThumbnailLoader(
    private val context: Context,
    private val uri: Uri,
) {

    companion object {
        private const val TAG = "ThumbnailLoader"
        private const val THUMBNAIL_SIZE_DP = 40f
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
        callback: (List<Bitmap>) -> Unit,
    ) {
        if (durationUs <= 0L || trackWidth <= 0 || trackHeight <= 0) {
            return
        }
        val width = if (contentWidth > 0) contentWidth else 16
        val height = if (contentHeight > 0) contentHeight else 9
        val contentAspect = width.toFloat() / height.toFloat()

        // Demo 没有时间轴缩放：用轨道宽度反算 pxPerSecond，
        // 让视频片段正好铺满当前可见轨道。
        val density = context.resources.displayMetrics.density
        val thumbnailSizePx = (THUMBNAIL_SIZE_DP * density)
            .roundToInt()
            .coerceAtLeast(1)
        val durationSeconds = durationUs / 1_000_000f
        val pxPerSecond = trackWidth / durationSeconds.coerceAtLeast(0.001f)

        val plan = ThumbnailTimelineCalculator.buildPlan(
            durationUs = durationUs,
            pxPerSecond = pxPerSecond,
            thumbnailSizePx = thumbnailSizePx,
        ) ?: return
        Log.i(
            TAG,
            "缩略图计划：count=${plan.count}, trackWidthPx=${plan.trackWidthPx}, " +
                "pxPerSecond=$pxPerSecond, thumbnailSizePx=$thumbnailSizePx"
        )

        val squareSize = min(plan.thumbnailSizePx, trackHeight)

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
                for (sample in plan.samples) {
                    if (currentRequest != requestId) {
                        break
                    }
                    val bitmap = extractFrame(
                        retriever,
                        sample.timeUs,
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