package com.videopreview.sdk.thumbnail

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * 默认缩略图引擎：包装 ThumbnailLoader，把回调式加载适配成 suspend。
 */
class DefaultThumbnailEngine(
    private val context: Context,
) : ThumbnailEngine {

    override val id: String = "default-thumbnail"

    private var activeLoader: ThumbnailLoader? = null

    override suspend fun load(request: ThumbnailRequest): List<ThumbnailFrame> {
        if (request.durationUs <= 0L || request.trackWidthPx <= 0 || request.trackHeightPx <= 0) {
            return emptyList()
        }
        val density = context.resources.displayMetrics.density
        val thumbnailSizePx = (40f * density).toInt().coerceAtLeast(1)
        val durationSeconds = request.durationUs / 1_000_000f
        val pxPerSecond = request.trackWidthPx / durationSeconds.coerceAtLeast(0.001f)
        val plan = ThumbnailTimelineCalculator.buildPlan(
            durationUs = request.durationUs,
            pxPerSecond = pxPerSecond,
            thumbnailSizePx = thumbnailSizePx,
        ) ?: return emptyList()

        return suspendCancellableCoroutine { continuation ->
            val loader = ThumbnailLoader(context, request.source.uri)
            activeLoader = loader
            loader.load(
                durationUs = request.durationUs,
                contentWidth = request.contentWidth,
                contentHeight = request.contentHeight,
                trackWidth = request.trackWidthPx,
                trackHeight = request.trackHeightPx,
            ) { bitmaps ->
                val frames = plan.samples.mapIndexedNotNull { index, sample ->
                    bitmaps.getOrNull(index)?.let { bitmap ->
                        ThumbnailFrame(index, sample.timeUs, bitmap)
                    }
                }
                if (continuation.isActive) {
                    continuation.resume(frames)
                }
                loader.release()
                if (activeLoader === loader) {
                    activeLoader = null
                }
            }
            continuation.invokeOnCancellation {
                loader.release()
                if (activeLoader === loader) {
                    activeLoader = null
                }
            }
        }
    }

    override fun cancel() {
        activeLoader?.release()
        activeLoader = null
    }
}