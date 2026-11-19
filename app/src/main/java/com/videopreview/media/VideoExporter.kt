package com.videopreview.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.videopreview.gl.EglCore
import com.videopreview.gl.TextureRenderer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 静音导出：
 *
 * MediaExtractor 选视频轨
 *   → MediaCodec 解码到 Surface ①
 *   → SurfaceTexture / OpenGL
 *   → MediaCodec H.264 编码器输入 Surface
 *   → MediaMuxer 封装 MP4
 *
 * 导出结果只有视频，没有音频轨，所以是静音视频。
 * 这不是 remux，而是重新编码。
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
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var eglCore: EglCore? = null
        var renderer: TextureRenderer? = null
        var encoderEglSurface: android.opengl.EGLSurface? = null
        var pendingUri: Uri? = null

        try {
            extractor.setDataSource(context, sourceUri, null)
            val videoTrackIndex = findVideoTrack(extractor)
                ?: error("源文件没有视频轨")
            val sourceFormat = extractor.getTrackFormat(videoTrackIndex)
            extractor.selectTrack(videoTrackIndex)

            val sourceWidth = sourceFormat.getIntOrZero(MediaFormat.KEY_WIDTH)
            val sourceHeight = sourceFormat.getIntOrZero(MediaFormat.KEY_HEIGHT)
            if (sourceWidth <= 0 || sourceHeight <= 0) {
                error("视频尺寸异常：${sourceWidth}x$sourceHeight")
            }
            val rotation = if (sourceFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                sourceFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else {
                0
            }
            val displayWidth = if (rotation % 180 == 0) sourceWidth else sourceHeight
            val displayHeight = if (rotation % 180 == 0) sourceHeight else sourceWidth
            val outputWidth = (displayWidth / 2 * 2).coerceAtLeast(2)
            val outputHeight = (displayHeight / 2 * 2).coerceAtLeast(2)
            val frameRate = sourceFormat.getIntOrZero(MediaFormat.KEY_FRAME_RATE)
                .takeIf { it in 15..60 } ?: 30

            eglCore = EglCore().also { it.makeCurrentOffscreen() }
            renderer = TextureRenderer(eglCore).also {
                it.setVideoSize(sourceWidth, sourceHeight)
                it.setRotation(rotation)
            }

            decoder = MediaCodec.createDecoderByType(
                sourceFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc"
            ).also {
                it.configure(sourceFormat, renderer.inputSurface, null, 0)
                it.start()
            }

            val encoderFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                outputWidth,
                outputHeight
            ).apply {
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    (outputWidth * outputHeight * 4).coerceIn(2_000_000, 20_000_000)
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(
                encoderFormat,
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
            val encoderInputSurface = encoder.createInputSurface()
            encoder.start()
            encoderEglSurface = eglCore.createWindowSurface(encoderInputSurface)

            muxer = MediaMuxer(
                tempFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )

            transcode(
                extractor = extractor,
                decoder = decoder,
                encoder = encoder,
                muxer = muxer,
                renderer = renderer,
                encoderEglSurface = encoderEglSurface
            )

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
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { renderer?.release() }
            encoderEglSurface?.let { surface ->
                runCatching { eglCore?.releaseSurface(surface) }
            }
            runCatching { eglCore?.release() }
            runCatching { extractor.release() }
            runCatching { tempFile.delete() }
        }
    }

    private fun transcode(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        encoder: MediaCodec,
        muxer: MediaMuxer,
        renderer: TextureRenderer,
        encoderEglSurface: android.opengl.EGLSurface,
    ) {
        val decoderInfo = MediaCodec.BufferInfo()
        val encoderInfo = MediaCodec.BufferInfo()
        var inputEnded = false
        var decoderDone = false
        var encoderDone = false
        var muxerStarted = false
        var outputTrack = -1

        fun drainEncoder(endOfStream: Boolean) {
            while (true) {
                val index = encoder.dequeueOutputBuffer(encoderInfo, 10_000L)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            outputTrack = muxer.addTrack(encoder.outputFormat)
                            muxer.start()
                            muxerStarted = true
                        }
                    }

                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) {
                            return
                        }
                        Thread.sleep(5L)
                    }

                    index >= 0 -> {
                        val buffer = encoder.getOutputBuffer(index)
                        val isConfig =
                            encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (buffer != null &&
                            encoderInfo.size > 0 &&
                            !isConfig &&
                            muxerStarted
                        ) {
                            buffer.position(encoderInfo.offset)
                            buffer.limit(encoderInfo.offset + encoderInfo.size)
                            muxer.writeSampleData(outputTrack, buffer, encoderInfo)
                        }
                        encoder.releaseOutputBuffer(index, false)
                        if (encoderInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        ) {
                            encoderDone = true
                            return
                        }
                    }
                }
            }
        }

        try {
            while (!decoderDone || !encoderDone) {
                if (!inputEnded) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                        if (inputBuffer == null) {
                            inputEnded = true
                        } else {
                            inputBuffer.clear()
                            val size = extractor.readSampleData(inputBuffer, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputEnded = true
                            } else {
                                decoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    size,
                                    extractor.sampleTime,
                                    0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                if (!decoderDone) {
                    when (val outputIndex = decoder.dequeueOutputBuffer(decoderInfo, 10_000L)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outputFormat = decoder.outputFormat
                            val width = outputFormat.getIntOrZero(MediaFormat.KEY_WIDTH)
                            val height = outputFormat.getIntOrZero(MediaFormat.KEY_HEIGHT)
                            if (width > 0 && height > 0) {
                                renderer.setVideoSize(width, height)
                            }
                        }

                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                        else -> {
                            if (outputIndex >= 0) {
                                val isEnd = decoderInfo.flags and
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                val hasFrame = decoderInfo.size > 0
                                decoder.releaseOutputBuffer(outputIndex, hasFrame)
                                if (hasFrame) {
                                    renderer.drawFrame(encoderEglSurface)
                                }
                                if (isEnd) {
                                    decoderDone = true
                                    encoder.signalEndOfInputStream()
                                }
                            }
                        }
                    }
                }

                drainEncoder(endOfStream = decoderDone)
            }
        } catch (exception: Throwable) {
            throw exception
        }
    }

    private fun findVideoTrack(extractor: MediaExtractor): Int? {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index)
                .getString(MediaFormat.KEY_MIME)
                ?: continue
            if (mime.startsWith("video/")) {
                return index
            }
        }
        return null
    }

    private fun MediaFormat.getIntOrZero(key: String): Int {
        if (!containsKey(key)) {
            return 0
        }
        return runCatching { getInteger(key) }.getOrDefault(0)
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