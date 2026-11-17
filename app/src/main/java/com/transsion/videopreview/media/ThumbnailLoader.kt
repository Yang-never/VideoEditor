package com.transsion.videopreview.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 视频缩略图加载器。
 *
 * 数量算法（标准“按轨道宽度铺满”思路）：
 *   thumbHeight = 轨道高度
 *   thumbWidth  = thumbHeight * 视频显示宽高比
 *   count       = clamp(floor((轨道宽 + gap) / (thumbWidth + gap)), 1, MAX)
 *
 * 取帧时间点用每个格子的中心：
 *   timeUs = durationUs * (index + 0.5) / count
 *
 * 这样首尾不会取到空白帧，也不会全挤在关键帧上。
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

        // 标准做法：每个缩略图槽位最多占轨道宽度的 1/8，
        // 同时不能超过“按轨道高度铺满”的宽高比宽度，避免 16:9 被拉成细条。
        val targetSlotWidth = trackWidth / 8f
        val fullHeightWidth = trackHeight * contentAspect
        val slotWidth = min(fullHeightWidth, targetSlotWidth).coerceAtLeast(1f)
        val thumbWidth = slotWidth.roundToInt().coerceAtLeast(1)
        val thumbHeight = (slotWidth / contentAspect)
            .roundToInt()
            .coerceIn(1, trackHeight)

        val count = max(
            1,
            ((trackWidth + gapPx).toFloat() / (thumbWidth + gapPx).toFloat()).toInt()
        ).coerceAtMost(MAX_THUMBNAILS)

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
                    val bitmap = extractFrame(retriever, timeUs, thumbWidth, thumbHeight)
                    if (bitmap != null) {
                        bitmaps.add(bitmap)
                    }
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
    ): Bitmap? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    width,
                    height
                )
            } else {
                val original = retriever.getFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC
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
        } catch (exception: Throwable) {
            Log.w(TAG, "取缩略图失败：timeUs=$timeUs", exception)
            null
        }
    }
}