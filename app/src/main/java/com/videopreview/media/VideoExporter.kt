package com.videopreview.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 视频导出：不解码、不重编码，直接把源文件的视频轨和音频轨
 * 通过 MediaExtractor + MediaMuxer 无损重新封装成 MP4。
 *
 * Android 10+ 写入 MediaStore 的 Movies/VideoPreview；
 * 低版本回退到应用外部目录。
 */
class VideoExporter(private val context: Context) {

    data class Result(
        val uri: Uri,
        val displayPath: String,
    )

    fun export(sourceUri: Uri): Result {
        val outputName = "VideoPreview_${
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        }.mp4"
        val tempFile = File(context.cacheDir, "export_$outputName")

        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var pendingUri: Uri? = null

        try {
            extractor.setDataSource(context, sourceUri, null)

            val videoTrackIndex = findTrack(extractor, "video/")
                ?: error("源文件没有视频轨")
            val audioTrackIndex = findTrack(extractor, "audio/")

            val videoFormat = extractor.getTrackFormat(videoTrackIndex)
            val videoRotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else {
                0
            }

            muxer = MediaMuxer(
                tempFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            if (videoRotation != 0) {
                muxer.setOrientationHint(videoRotation)
            }

            val videoOutputTrack = muxer.addTrack(videoFormat)
            val audioOutputTrack = if (audioTrackIndex != null) {
                muxer.addTrack(extractor.getTrackFormat(audioTrackIndex))
            } else {
                null
            }
            muxer.start()

            copyTrack(extractor, muxer, videoTrackIndex, videoOutputTrack)
            if (audioTrackIndex != null && audioOutputTrack != null) {
                copyTrack(extractor, muxer, audioTrackIndex, audioOutputTrack)
            }

            muxer.stop()
            muxer.release()
            muxer = null

            return publish(tempFile, outputName) { uri ->
                pendingUri = uri
            }
        } catch (exception: Throwable) {
            pendingUri?.let { uri ->
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
            throw exception
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
            runCatching { tempFile.delete() }
        }
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index)
                .getString(MediaFormat.KEY_MIME)
                ?: continue
            if (mime.startsWith(prefix)) {
                return index
            }
        }
        return null
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        inputTrack: Int,
        outputTrack: Int,
    ) {
        extractor.selectTrack(inputTrack)
        val buffer = java.nio.ByteBuffer.allocateDirect(4 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()

        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                break
            }
            info.set(
                0,
                size,
                extractor.sampleTime,
                if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
            )
            muxer.writeSampleData(outputTrack, buffer, info)
            extractor.advance()
        }
        extractor.unselectTrack(inputTrack)
    }

    private fun publish(
        tempFile: File,
        displayName: String,
        onPending: (Uri) -> Unit,
    ): Result {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/VideoPreview"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(
                MediaStore.VOLUME_EXTERNAL_PRIMARY
            )
            val uri = resolver.insert(collection, values)
                ?: error("无法创建媒体库记录")
            onPending(uri)

            resolver.openOutputStream(uri)?.use { output ->
                tempFile.inputStream().use { input ->
                    input.copyTo(output)
                }
            } ?: error("无法打开媒体库输出文件")

            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            return Result(uri, "${Environment.DIRECTORY_MOVIES}/VideoPreview/$displayName")
        }

        val directory = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: context.filesDir
        val outputDirectory = File(directory, "VideoPreview").apply { mkdirs() }
        val outputFile = File(outputDirectory, displayName)
        tempFile.copyTo(outputFile, overwrite = true)
        MediaScannerConnection.scanFile(
            context,
            arrayOf(outputFile.absolutePath),
            arrayOf("video/mp4"),
            null
        )
        return Result(Uri.fromFile(outputFile), outputFile.absolutePath)
    }
}