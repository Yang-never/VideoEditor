package com.videopreview.sdk.thumbnail

import android.graphics.Bitmap
import com.videopreview.sdk.core.MediaSource

data class ThumbnailRequest(
    val source: MediaSource,
    val durationUs: Long,
    val contentWidth: Int,
    val contentHeight: Int,
    val trackWidthPx: Int,
    val trackHeightPx: Int,
)

data class ThumbnailFrame(
    val index: Int,
    val timeUs: Long,
    val bitmap: Bitmap,
)

interface ThumbnailEngine {
    suspend fun load(request: ThumbnailRequest): List<ThumbnailFrame>
    fun cancel()
}