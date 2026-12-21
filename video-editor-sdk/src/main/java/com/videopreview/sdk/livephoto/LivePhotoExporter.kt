package com.videopreview.sdk.livephoto

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.videopreview.sdk.exporting.VideoExporter
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * LivePhoto 导出：先导出 HDR/SDR MP4，再取封面、写 XMP、追加 MP4。
 */
class LivePhotoExporter(private val context: Context) {

    companion object {
        private const val TAG = "LivePhotoExporter"
    }

    data class Result(
        val uri: Uri,
        val displayPath: String,
        val hdrPreserved: Boolean = false,
        val hdrToneMappedToSdr: Boolean = false,
    )

    fun export(
        info: LivePhotoParser.Parsed,
        trimStartUs: Long,
        trimEndUs: Long,
        muteAudio: Boolean,
        coverPositionUs: Long,
        coverChanged: Boolean,
        onProgress: ((Int) -> Unit)? = null,
    ): Result {
        val cache = File(context.cacheDir, "livephoto_export").apply { mkdirs() }
        val videoFile = File(cache, "motion_${System.nanoTime()}.mp4")
        val outputFile = File(cache, "live_${System.nanoTime()}.jpg")
        try {
            val videoResult = VideoExporter(context).exportToFile(
                sourceUri = Uri.fromFile(info.videoFile),
                outputFile = videoFile,
                muteAudio = muteAudio,
                trimStartUs = trimStartUs,
                trimEndUs = trimEndUs,
                onProgress = { percent -> onProgress?.invoke((percent * 0.9f).toInt()) },
            )
            val start = trimStartUs.coerceAtLeast(0L)
            val videoDurationUs = durationUs(info.videoFile)
            val end = if (trimEndUs > 0L && trimEndUs < Long.MAX_VALUE / 2) {
                trimEndUs.coerceAtLeast(start)
            } else {
                videoDurationUs.coerceAtLeast(start + 1L)
            }
            val coverInsideTrim = coverPositionUs in start..end
            val coverOffsetUs = if (coverInsideTrim) coverPositionUs - start else 0L
            val useOriginalCover = !coverChanged && coverInsideTrim
            val coverBytes = if (!useOriginalCover) {
                frameAt(videoFile, coverOffsetUs)?.let { bitmap ->
                    encodeCover(bitmap, videoResult.hdrPreserved)
                } ?: info.primaryFile.readBytes()
            } else {
                info.primaryFile.readBytes()
            }

            val xmp = LivePhotoParser.buildXmp(
                coverPtsUs = coverOffsetUs.coerceAtLeast(0L),
                videoLength = videoFile.length(),
                videoTimestamp = info.videoTimestamp,
                slowMotion = info.slowMotion,
                fromCamera = info.fromCamera,
            )
            val jpeg = LivePhotoParser.injectXmp(coverBytes, xmp)
            FileOutputStream(outputFile).use { output ->
                output.write(jpeg)
                videoFile.inputStream().use { it.copyTo(output) }
            }
            onProgress?.invoke(95)
            val published = publish(outputFile)
            onProgress?.invoke(100)
            return Result(
                uri = published,
                displayPath = published.toString(),
                hdrPreserved = videoResult.hdrPreserved,
                hdrToneMappedToSdr = videoResult.hdrToneMappedToSdr,
            )
        } finally {
            runCatching { videoFile.delete() }
            runCatching { outputFile.delete() }
        }
    }

    private fun frameAt(videoFile: File, positionUs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.fromFile(videoFile))
            val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val params = MediaMetadataRetriever.BitmapParams().apply {
                    preferredConfig = Bitmap.Config.RGBA_F16
                }
                retriever.getFrameAtTime(
                    positionUs.coerceAtLeast(0L),
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    params,
                )
            } else {
                retriever.getFrameAtTime(
                    positionUs.coerceAtLeast(0L),
                    MediaMetadataRetriever.OPTION_CLOSEST,
                )
            }
            frame?.let {
                Log.i(
                    TAG,
                    "封面帧：config=${it.config}, colorSpace=${it.colorSpace}" +
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            ", gainmap=${it.hasGainmap()}"
                        } else {
                            ""
                        },
                )
            }
            frame
        } catch (error: Throwable) {
            Log.w(TAG, "取封面帧失败：position=$positionUs", error)
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun encodeCover(frame: Bitmap, hdrPreserved: Boolean): ByteArray {
        if (hdrPreserved && Build.VERSION.SDK_INT >= 34) {
            runCatching { encodeHdrCover(frame) }
                .getOrNull()
                ?.let {
                    frame.recycle()
                    return it
                }
        }
        return java.io.ByteArrayOutputStream().use { stream ->
            frame.compress(Bitmap.CompressFormat.JPEG, 95, stream)
            frame.recycle()
            stream.toByteArray()
        }
    }

    /**
     * 用 10bit 视频帧生成 Ultra HDR JPEG：
     * SDR 主图 + gain map + Gainmap 元数据。
     * 平台不支持或编码失败时由调用方回退 SDR JPEG。
     */
    private fun encodeHdrCover(frame: Bitmap): ByteArray? {
        if (frame.config != Bitmap.Config.RGBA_1010102 &&
            frame.config != Bitmap.Config.RGBA_F16
        ) {
            return null
        }
        val base = frame.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        val gain = buildGainMap(frame, base) ?: run {
            base.recycle()
            return null
        }
        val gainmap = android.graphics.Gainmap(gain).apply {
            setRatioMax(4f, 4f, 4f)
            setRatioMin(1f, 1f, 1f)
            setGamma(1f, 1f, 1f)
            setDisplayRatioForFullHdr(2f)
        }
        base.setGainmap(gainmap)
        val bytes = java.io.ByteArrayOutputStream().use { stream ->
            val ok = base.compress(Bitmap.CompressFormat.JPEG, 95, stream)
            if (!ok) null else stream.toByteArray()
        }
        base.recycle()
        gain.recycle()
        return bytes
    }

    private fun buildGainMap(frame: Bitmap, base: Bitmap): Bitmap? {
        val width = frame.width
        val height = frame.height
        if (width <= 0 || height <= 0 || base.width != width || base.height != height) {
            return null
        }
        val hdrPixels = java.nio.ByteBuffer.allocateDirect(width * height * 4)
            .order(java.nio.ByteOrder.nativeOrder())
        val sdrPixels = java.nio.ByteBuffer.allocateDirect(width * height * 4)
            .order(java.nio.ByteOrder.nativeOrder())
        frame.copyPixelsToBuffer(hdrPixels)
        base.copyPixelsToBuffer(sdrPixels)
        hdrPixels.rewind()
        sdrPixels.rewind()

        val gainWidth = maxOf(1, width / 4)
        val gainHeight = maxOf(1, height / 4)
        val gain = Bitmap.createBitmap(gainWidth, gainHeight, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(gainWidth * gainHeight)
        val cellW = maxOf(1, width / gainWidth)
        val cellH = maxOf(1, height / gainHeight)
        for (gy in 0 until gainHeight) {
            for (gx in 0 until gainWidth) {
                var hdrLum = 0.0
                var sdrLum = 0.0
                var count = 0
                for (y in gy * cellH until minOf(height, (gy + 1) * cellH)) {
                    for (x in gx * cellW until minOf(width, (gx + 1) * cellW)) {
                        val index = (y * width + x) * 4
                        val hdr = hdrPixels.getInt(index)
                        val sdr = sdrPixels.getInt(index)
                        val hr = (hdr and 0x3FF) / 1023.0
                        val hg = ((hdr ushr 10) and 0x3FF) / 1023.0
                        val hb = ((hdr ushr 20) and 0x3FF) / 1023.0
                        val sr = ((sdr ushr 16) and 0xFF) / 255.0
                        val sg = ((sdr ushr 8) and 0xFF) / 255.0
                        val sb = (sdr and 0xFF) / 255.0
                        hdrLum += 0.2126 * hr + 0.7152 * hg + 0.0722 * hb
                        sdrLum += 0.2126 * sr + 0.7152 * sg + 0.0722 * sb
                        count++
                    }
                }
                val ratio = if (sdrLum > 1e-6 && count > 0) {
                    (hdrLum / sdrLum).coerceIn(1.0, 4.0)
                } else {
                    1.0
                }
                val logRatio = kotlin.math.ln(ratio) / kotlin.math.ln(4.0)
                val gray = (logRatio.coerceIn(0.0, 1.0) * 255.0).toInt()
                pixels[gy * gainWidth + gx] = android.graphics.Color.rgb(gray, gray, gray)
            }
        }
        gain.setPixels(pixels, 0, gainWidth, 0, 0, gainWidth, gainHeight)
        return gain
    }

    private fun durationUs(videoFile: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.fromFile(videoFile))
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.times(1000L)
                ?: 0L
        } catch (error: Throwable) {
            Log.w(TAG, "读取视频时长失败", error)
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun publish(file: File): Uri {
        val displayName = "IMG_${
            SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        }.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/VideoPreview",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Images.Media.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY
            )
            val uri = resolver.insert(collection, values)
                ?: error("MediaStore 插入 LivePhoto 失败")
            try {
                resolver.openOutputStream(uri)?.use { output ->
                    file.inputStream().use { it.copyTo(output) }
                } ?: error("打开 LivePhoto 输出流失败")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (error: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }
            return uri
        }
        @Suppress("DEPRECATION")
        val target = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
            "VideoPreview/$displayName",
        ).apply { parentFile?.mkdirs() }
        file.copyTo(target, overwrite = true)
        @Suppress("DEPRECATION")
        MediaStore.Images.Media.insertImage(
            context.contentResolver,
            target.absolutePath,
            displayName,
            null,
        )
        return Uri.fromFile(target)
    }
}
