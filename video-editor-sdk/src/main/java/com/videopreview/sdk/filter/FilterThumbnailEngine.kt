package com.videopreview.sdk.filter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.util.Log
import com.videopreview.sdk.core.FilterId
import com.videopreview.sdk.core.MediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** 一张“封面 + 单个滤镜”的缩略图。 */
data class FilterThumbnail(
    val id: FilterId,
    val bitmap: Bitmap,
)

interface FilterThumbnailEngine {
    suspend fun load(source: MediaSource, ids: List<FilterId>): List<FilterThumbnail>
}

/**
 * 非实时滤镜缩略图：取视频封面帧，按每个滤镜的 LUT 做一次 CPU 查表。
 *
 * 不启动 GL、不影响预览；只在导入后执行一次。
 */
class DefaultFilterThumbnailEngine(
    private val context: Context,
) : FilterThumbnailEngine {

    companion object {
        private const val TAG = "FilterThumbnail"
        private const val TARGET_HEIGHT = 240
    }

    private val repository = LutRepository(context)

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        val normalized = ((degrees % 360) + 360) % 360
        if (normalized == 0) {
            return bitmap
        }
        val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
        return Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true,
        )
    }

    override suspend fun load(
        source: MediaSource,
        ids: List<FilterId>,
    ): List<FilterThumbnail> = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        var frame: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            retriever.setDataSource(context, source.uri)
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            val raw = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return@withContext emptyList()
            val rotated = rotate(raw, rotation)
            frame = rotated
            if (rotated !== raw) {
                raw.recycle()
            }
            val width = (rotated.width * TARGET_HEIGHT.toFloat() / rotated.height)
                .roundToInt()
                .coerceAtLeast(1)
            scaled = Bitmap.createScaledBitmap(rotated, width, TARGET_HEIGHT, true)

            val pixels = IntArray(scaled.width * scaled.height)
            scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)

            ids.mapNotNull { id ->
                runCatching {
                    val filtered = LutComposer.applyToArgb(repository.get(id), pixels)
                    FilterThumbnail(
                        id = id,
                        bitmap = Bitmap.createBitmap(
                            filtered,
                            scaled.width,
                            scaled.height,
                            Bitmap.Config.ARGB_8888,
                        ),
                    )
                }.onFailure {
                    Log.w(TAG, "生成滤镜缩略图失败：${id.assetName}", it)
                }.getOrNull()
            }
        } catch (exception: Throwable) {
            Log.e(TAG, "读取封面失败", exception)
            emptyList()
        } finally {
            runCatching { retriever.release() }
            if (scaled != null && scaled !== frame) {
                scaled.recycle()
            }
            frame?.recycle()
        }
    }
}
