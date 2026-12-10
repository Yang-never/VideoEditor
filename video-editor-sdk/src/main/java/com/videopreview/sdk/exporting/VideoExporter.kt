package com.videopreview.sdk.exporting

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
import android.util.Log
import android.provider.MediaStore
import com.videopreview.sdk.preview.EglCore
import com.videopreview.sdk.preview.TextureRenderer
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * 静音/有声导出：
 *
 * 视频：MediaExtractor → MediaCodec 解码 → OpenGL → MediaCodec H.264 编码
 * 音频：MediaExtractor → MediaCodec 解码 PCM → MediaCodec AAC 编码
 *
 * 视频和音频都会重新编码；muteAudio=true 时不创建音频轨。
 * trimStartUs/trimEndUs 为后续裁剪导出预留。
 */
class VideoExporter(private val context: Context) {

    data class Result(
        val uri: Uri,
        val displayPath: String,
    )

    private data class EncodedAudio(
        val format: MediaFormat,
        val samples: List<EncodedSample>,
    )

    private data class EncodedSample(
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int,
    )

    fun export(
        sourceUri: Uri,
        muteAudio: Boolean = false,
        trimStartUs: Long = 0L,
        trimEndUs: Long = Long.MAX_VALUE,
        transform: FloatArray? = null,
        outputAspect: Float? = null,
        outputWidth: Int? = null,
        outputHeight: Int? = null,
        onProgress: ((Int) -> Unit)? = null,
    ): Result {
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
            val videoTrackIndex = findTrack(extractor, "video/")
                ?: error("源文件没有视频轨")
            val sourceFormat = extractor.getTrackFormat(videoTrackIndex)
            val sourceDurationUs = sourceFormat.getLongOrZero(MediaFormat.KEY_DURATION)
            val startUs = trimStartUs.coerceAtLeast(0L)
            val endUs = when {
                trimEndUs > 0L && trimEndUs < Long.MAX_VALUE / 2 -> trimEndUs
                sourceDurationUs > startUs -> sourceDurationUs
                else -> Long.MAX_VALUE
            }
            if (endUs <= startUs) {
                error("裁剪范围无效")
            }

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
            val sourceAspect = displayWidth.toFloat() / displayHeight
            val requestedWidth = outputWidth?.takeIf { it >= 2 }
            val requestedHeight = outputHeight?.takeIf { it >= 2 }
            val requestedAspect = if (requestedWidth != null && requestedHeight != null) {
                requestedWidth.toFloat() / requestedHeight
            } else {
                null
            }
            val aspect = (requestedAspect ?: outputAspect ?: sourceAspect)
                .coerceIn(0.05f, 20f)
            val encodedWidth: Int
            val encodedHeight: Int
            if (requestedWidth != null && requestedHeight != null) {
                encodedWidth = (requestedWidth / 2 * 2).coerceAtLeast(2)
                encodedHeight = (requestedHeight / 2 * 2).coerceAtLeast(2)
            } else if (aspect >= sourceAspect) {
                encodedWidth = (displayWidth / 2 * 2).coerceAtLeast(2)
                encodedHeight = (encodedWidth / aspect).toInt().let { it / 2 * 2 }.coerceAtLeast(2)
            } else {
                encodedHeight = (displayHeight / 2 * 2).coerceAtLeast(2)
                encodedWidth = (encodedHeight * aspect).toInt().let { it / 2 * 2 }.coerceAtLeast(2)
            }
            val frameRate = sourceFormat.getIntOrZero(MediaFormat.KEY_FRAME_RATE)
                .takeIf { it in 15..60 } ?: 30

            val audioData = if (muteAudio) {
                null
            } else {
                encodeAudio(sourceUri, startUs, endUs)
            }

            extractor.selectTrack(videoTrackIndex)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            eglCore = EglCore().also { it.makeCurrentOffscreen() }
            renderer = TextureRenderer(eglCore, fillViewport = true).also {
                it.setVideoSize(sourceWidth, sourceHeight)
                it.setRotation(rotation)
                it.setTransform(transform)
            }

            decoder = MediaCodec.createDecoderByType(
                sourceFormat.getString(MediaFormat.KEY_MIME) ?: "video/avc"
            ).also {
                it.configure(sourceFormat, renderer.inputSurface, null, 0)
                it.start()
            }

            Log.i(
                "CropExport",
                "export display=${displayWidth}x$displayHeight output=${encodedWidth}x$encodedHeight " +
                    "aspect=$aspect transform=${transform?.joinToString()}",
            )
            val encoderFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                encodedWidth,
                encodedHeight
            ).apply {
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    (encodedWidth * encodedHeight * 4).coerceIn(2_000_000, 20_000_000)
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
                encoderEglSurface = encoderEglSurface,
                audioData = audioData,
                trimStartUs = startUs,
                trimEndUs = endUs,
                onProgress = onProgress,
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

    /**
     * 音频重新编码：源音频 → PCM → AAC。
     * 返回值同时携带 AAC 输出格式和压缩样本，最后统一写入 MediaMuxer。
     */
    private fun encodeAudio(
        sourceUri: Uri,
        trimStartUs: Long,
        trimEndUs: Long,
    ): EncodedAudio? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, sourceUri, null)
            val audioTrackIndex = findTrack(extractor, "audio/") ?: return null
            val sourceFormat = extractor.getTrackFormat(audioTrackIndex)
            extractor.selectTrack(audioTrackIndex)
            extractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val sampleRate = sourceFormat.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE)
                .takeIf { it > 0 } ?: 44_100
            val channelCount = sourceFormat.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT)
                .takeIf { it > 0 } ?: 2

            decoder = MediaCodec.createDecoderByType(
                sourceFormat.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"
            ).also {
                it.configure(sourceFormat, null, null, 0)
                it.start()
            }

            val encoderFormat = MediaFormat.createAudioFormat(
                "audio/mp4a-latm",
                sampleRate,
                channelCount
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }
            encoder = MediaCodec.createEncoderByType("audio/mp4a-latm")
            encoder.configure(
                encoderFormat,
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
            encoder.start()

            val decoderInfo = MediaCodec.BufferInfo()
            val encoderInfo = MediaCodec.BufferInfo()
            val samples = ArrayList<EncodedSample>()
            var outputFormat: MediaFormat? = null
            var inputEnded = false
            var decoderDone = false
            var encoderDone = false
            var encoderSignaled = false
            var loops = 0

            fun drainEncoder(endOfStream: Boolean) {
                while (true) {
                    val index = encoder!!.dequeueOutputBuffer(encoderInfo, 10_000L)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            outputFormat = encoder!!.outputFormat
                        }

                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) {
                                return
                            }
                            Thread.sleep(5L)
                        }

                        index >= 0 -> {
                            val buffer = encoder!!.getOutputBuffer(index)
                            val isConfig = encoderInfo.flags and
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (buffer != null &&
                                encoderInfo.size > 0 &&
                                !isConfig
                            ) {
                                buffer.position(encoderInfo.offset)
                                buffer.limit(encoderInfo.offset + encoderInfo.size)
                                val bytes = ByteArray(encoderInfo.size)
                                buffer.get(bytes)
                                samples.add(
                                    EncodedSample(
                                        data = bytes,
                                        ptsUs = encoderInfo.presentationTimeUs,
                                        flags = encoderInfo.flags and
                                            MediaCodec.BUFFER_FLAG_KEY_FRAME
                                    )
                                )
                            }
                            encoder!!.releaseOutputBuffer(index, false)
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

            fun queuePcm(buffer: ByteBuffer, offset: Int, size: Int, ptsUs: Long) {
                var remaining = size
                var position = offset
                while (remaining > 0) {
                    val inputIndex = encoder!!.dequeueInputBuffer(10_000L)
                    if (inputIndex < 0) {
                        drainEncoder(false)
                        continue
                    }
                    val inputBuffer = encoder!!.getInputBuffer(inputIndex)
                    if (inputBuffer == null) {
                        error("音频编码器输入 buffer 为空")
                    }
                    inputBuffer.clear()
                    val chunk = min(remaining, inputBuffer.capacity())
                    buffer.position(position)
                    buffer.limit(position + chunk)
                    inputBuffer.put(buffer)
                    encoder!!.queueInputBuffer(
                        inputIndex,
                        0,
                        chunk,
                        ptsUs,
                        0
                    )
                    remaining -= chunk
                    position += chunk
                }
            }

            fun signalEncoderEos() {
                while (true) {
                    val inputIndex = encoder!!.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        encoder!!.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        return
                    }
                    drainEncoder(false)
                }
            }

            while (!decoderDone || !encoderDone) {
                loops++
                if (loops > 2_000_000) {
                    error("音频编码超时")
                }

                if (!inputEnded) {
                    val inputIndex = decoder!!.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder!!.getInputBuffer(inputIndex)
                        if (inputBuffer == null) {
                            inputEnded = true
                        } else {
                            inputBuffer.clear()
                            val size = extractor.readSampleData(inputBuffer, 0)
                            val sampleTime = extractor.sampleTime
                            if (size < 0 || sampleTime >= trimEndUs) {
                                decoder!!.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputEnded = true
                            } else {
                                decoder!!.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    size,
                                    sampleTime,
                                    0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                if (!decoderDone) {
                    val outputIndex = decoder!!.dequeueOutputBuffer(decoderInfo, 10_000L)
                    if (outputIndex >= 0) {
                        val pcmBuffer = decoder!!.getOutputBuffer(outputIndex)
                        val isEnd = decoderInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val sourcePts = decoderInfo.presentationTimeUs
                        if (pcmBuffer != null &&
                            decoderInfo.size > 0 &&
                            sourcePts >= trimStartUs &&
                            sourcePts < trimEndUs
                        ) {
                            queuePcm(
                                pcmBuffer,
                                decoderInfo.offset,
                                decoderInfo.size,
                                (sourcePts - trimStartUs).coerceAtLeast(0L)
                            )
                        }
                        decoder!!.releaseOutputBuffer(outputIndex, false)
                        if (isEnd) {
                            decoderDone = true
                            if (!encoderSignaled) {
                                encoderSignaled = true
                                signalEncoderEos()
                            }
                        }
                    }
                }

                drainEncoder(endOfStream = decoderDone)
            }

            val format = outputFormat ?: error("音频编码器没有输出格式")
            return if (samples.isEmpty()) null else EncodedAudio(format, samples)
        } finally {
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun transcode(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        encoder: MediaCodec,
        muxer: MediaMuxer,
        renderer: TextureRenderer,
        encoderEglSurface: android.opengl.EGLSurface,
        audioData: EncodedAudio?,
        trimStartUs: Long,
        trimEndUs: Long,
        onProgress: ((Int) -> Unit)?,
    ) {
        val decoderInfo = MediaCodec.BufferInfo()
        val encoderInfo = MediaCodec.BufferInfo()
        var inputEnded = false
        var decoderDone = false
        var encoderDone = false
        var muxerStarted = false
        var outputTrack = -1
        var audioOutputTrack = -1
        var audioWritten = false
        var lastProgress = -1

        fun drainEncoder(endOfStream: Boolean) {
            while (true) {
                val index = encoder.dequeueOutputBuffer(encoderInfo, 10_000L)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            outputTrack = muxer.addTrack(encoder.outputFormat)
                            if (audioData != null) {
                                audioOutputTrack = muxer.addTrack(audioData.format)
                            }
                            muxer.start()
                            muxerStarted = true
                            if (audioData != null && !audioWritten) {
                                audioWritten = true
                                val audioInfo = MediaCodec.BufferInfo()
                                audioData.samples.forEach { sample ->
                                    audioInfo.set(
                                        0,
                                        sample.data.size,
                                        sample.ptsUs,
                                        sample.flags
                                    )
                                    muxer.writeSampleData(
                                        audioOutputTrack,
                                        ByteBuffer.wrap(sample.data),
                                        audioInfo
                                    )
                                }
                            }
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
                        val sampleTime = extractor.sampleTime
                        if (size < 0 || sampleTime >= trimEndUs) {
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
                                sampleTime,
                                0
                            )
                            extractor.advance()
                        }
                    }
                }
            }

            if (!decoderDone) {
                val outputIndex = decoder.dequeueOutputBuffer(decoderInfo, 10_000L)
                if (outputIndex >= 0) {
                    val hasFrame = decoderInfo.size > 0
                    val sourcePts = decoderInfo.presentationTimeUs
                    val inRange = sourcePts >= trimStartUs && sourcePts < trimEndUs
                    val shouldRender = hasFrame && inRange
                    decoder.releaseOutputBuffer(outputIndex, shouldRender)
                    if (shouldRender) {
                        renderer.drawFrame(
                            encoderEglSurface,
                            (sourcePts - trimStartUs).coerceAtLeast(0L) * 1000L
                        )
                        val duration = (trimEndUs - trimStartUs).coerceAtLeast(1L)
                        val progress = (
                            ((sourcePts - trimStartUs) * 100L / duration)
                                .toInt()
                                .coerceIn(0, 99)
                            )
                        if (progress != lastProgress) {
                            lastProgress = progress
                            onProgress?.invoke(progress)
                        }
                    }
                    if (decoderInfo.flags and
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    ) {
                        decoderDone = true
                        encoder.signalEndOfInputStream()
                    }
                }
            }

            drainEncoder(endOfStream = decoderDone)
        }

        onProgress?.invoke(100)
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

    private fun MediaFormat.getIntOrZero(key: String): Int {
        if (!containsKey(key)) {
            return 0
        }
        return runCatching { getInteger(key) }.getOrDefault(0)
    }

    private fun MediaFormat.getLongOrZero(key: String): Long {
        if (!containsKey(key)) {
            return 0L
        }
        return runCatching { getLong(key) }.getOrDefault(0L)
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