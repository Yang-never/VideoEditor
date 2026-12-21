package com.videopreview.sdk.exporting

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.videopreview.sdk.core.HdrInfo
import com.videopreview.sdk.core.HdrType
import com.videopreview.sdk.preview.EglCore
import com.videopreview.sdk.preview.TextureRenderer
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * 视频导出：MediaExtractor → MediaCodec 解码 → OpenGL → MediaCodec 编码 → MediaMuxer。
 *
 * HDR 策略：
 *  - HLG 源 + HEVC Main10 编码器 + 10bit EGLConfig → 输出 HLG 10bit；
 *  - 任一条件不满足 → tone map 成 SDR（AVC），并在 Result 中标记；
 *  - HDR10 源当前按 SDR 输出并标记（应用层写不了 mdcv/clli）。
 */
class VideoExporter(private val context: Context) {

    data class Result(
        val uri: Uri,
        val displayPath: String,
        val hdrPreserved: Boolean = false,
        val hdrToneMappedToSdr: Boolean = false,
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

    private data class SourceInfo(
        val trackIndex: Int,
        val format: MediaFormat,
        val mime: String,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val durationUs: Long,
        val hasAudio: Boolean,
        val hdr: HdrInfo,
    )

    companion object {
        private const val TAG = "VideoExporter"
        private const val DEFAULT_FRAME_RATE = 30
    }

    fun export(
        sourceUri: Uri,
        muteAudio: Boolean = false,
        trimStartUs: Long = 0L,
        trimEndUs: Long = Long.MAX_VALUE,
        onProgress: ((Int) -> Unit)? = null,
    ): Result {
        val outputName = "VideoPreview_${
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        }.mp4"
        val tempFile = File(context.cacheDir, "export_$outputName")
        val source = probe(sourceUri)
        val startUs = trimStartUs.coerceIn(0L, source.durationUs.coerceAtLeast(0L))
        val endUs = when {
            trimEndUs > 0L && trimEndUs < Long.MAX_VALUE / 2 -> trimEndUs
            source.durationUs > startUs -> source.durationUs
            else -> Long.MAX_VALUE
        }
        if (endUs <= startUs) {
            error("裁剪范围无效")
        }

        return try {
            reEncode(
                sourceUri = sourceUri,
                source = source,
                startUs = startUs,
                endUs = endUs,
                muteAudio = muteAudio,
                allowHdr = true,
                tempFile = tempFile,
                outputName = outputName,
                onProgress = onProgress,
            )
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    /**
     * 导出到指定文件，不写入 MediaStore；供 LivePhoto 先导出 MP4 使用。
     */
    fun exportToFile(
        sourceUri: Uri,
        outputFile: File,
        muteAudio: Boolean = false,
        trimStartUs: Long = 0L,
        trimEndUs: Long = Long.MAX_VALUE,
        onProgress: ((Int) -> Unit)? = null,
    ): Result {
        val source = probe(sourceUri)
        val startUs = trimStartUs.coerceIn(0L, source.durationUs.coerceAtLeast(0L))
        val endUs = when {
            trimEndUs > 0L && trimEndUs < Long.MAX_VALUE / 2 -> trimEndUs
            source.durationUs > startUs -> source.durationUs
            else -> Long.MAX_VALUE
        }
        if (endUs <= startUs) {
            error("裁剪范围无效")
        }
        outputFile.parentFile?.mkdirs()
        val tempFile = File(context.cacheDir, "export_${System.nanoTime()}.mp4")
        return try {
            reEncode(
                sourceUri = sourceUri,
                source = source,
                startUs = startUs,
                endUs = endUs,
                muteAudio = muteAudio,
                allowHdr = true,
                tempFile = tempFile,
                outputName = outputFile.name,
                outputFile = outputFile,
                onProgress = onProgress,
            )
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun probe(sourceUri: Uri): SourceInfo {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, sourceUri, null)
            var videoTrack = -1
            var audioTrack = -1
            var videoFormat: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrack < 0) {
                    videoTrack = index
                    videoFormat = format
                } else if (mime.startsWith("audio/") && audioTrack < 0) {
                    audioTrack = index
                }
            }
            val format = videoFormat ?: error("源文件没有视频轨")
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val width = format.getIntOrZero(MediaFormat.KEY_WIDTH)
            val height = format.getIntOrZero(MediaFormat.KEY_HEIGHT)
            if (width <= 0 || height <= 0) {
                error("视频尺寸异常：${width}x$height")
            }
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                normalizeRotation(format.getInteger(MediaFormat.KEY_ROTATION))
            } else {
                readRotationFallback(sourceUri)
            }
            val hdr = HdrInfo.fromFormat(format, mime, width, height)
            Log.i(
                TAG,
                "源：${mime} ${width}x$height rot=$rotation hdr=${hdr.label} " +
                    "transfer=${hdr.colorTransfer} bit=${hdr.bitDepth}"
            )
            return SourceInfo(
                trackIndex = videoTrack,
                format = format,
                mime = mime,
                width = width,
                height = height,
                rotation = rotation,
                durationUs = format.getLongOrZero(MediaFormat.KEY_DURATION),
                hasAudio = audioTrack >= 0,
                hdr = hdr,
            )
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun reEncode(
        sourceUri: Uri,
        source: SourceInfo,
        startUs: Long,
        endUs: Long,
        muteAudio: Boolean,
        allowHdr: Boolean,
        tempFile: File,
        outputName: String,
        outputFile: File? = null,
        onProgress: ((Int) -> Unit)?,
    ): Result {
        return try {
            reEncodeOnce(
                sourceUri, source, startUs, endUs, muteAudio,
                allowHdr, tempFile, outputName, outputFile, onProgress,
            )
        } catch (exception: Throwable) {
            if (allowHdr) {
                Log.w(TAG, "HDR 导出失败，回退 SDR：${exception.message}", exception)
                reEncodeOnce(
                    sourceUri, source, startUs, endUs, muteAudio,
                    allowHdr = false, tempFile, outputName, outputFile, onProgress,
                )
            } else {
                throw exception
            }
        }
    }

    private fun reEncodeOnce(
        sourceUri: Uri,
        source: SourceInfo,
        startUs: Long,
        endUs: Long,
        muteAudio: Boolean,
        allowHdr: Boolean,
        tempFile: File,
        outputName: String,
        outputFile: File?,
        onProgress: ((Int) -> Unit)?,
    ): Result {
        val rotated = source.rotation % 180 != 0
        val displayWidth = if (rotated) source.height else source.width
        val displayHeight = if (rotated) source.width else source.height
        val outputWidth = even(displayWidth)
        val outputHeight = even(displayHeight)

        val frameRate = source.format.getIntOrZero(MediaFormat.KEY_FRAME_RATE)
            .takeIf { it in 15..120 } ?: DEFAULT_FRAME_RATE
        val hdrEncoder = if (allowHdr && source.hdr.type == HdrType.HLG) {
            HdrCodecSupport.findHevcMain10Encoder(outputWidth, outputHeight, frameRate)
        } else {
            null
        }

        var useHdr = hdrEncoder != null
        var eglCore = EglCore(preferTenBit = useHdr)
        if (useHdr && !eglCore.isTenBit) {
            Log.w(TAG, "没有 10bit EGLConfig，回退 SDR")
            eglCore.release()
            eglCore = EglCore(preferTenBit = false)
            useHdr = false
        }

        val audio = if (muteAudio) null else encodeAudio(sourceUri, startUs, endUs)

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var renderer: TextureRenderer? = null
        var encoderEglSurface: android.opengl.EGLSurface? = null

        try {
            extractor.setDataSource(context, sourceUri, null)
            extractor.selectTrack(source.trackIndex)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            eglCore.makeCurrentOffscreen()
            val videoRenderer = TextureRenderer(eglCore).also {
                it.setVideoSize(source.width, source.height)
                it.setRotation(source.rotation)
                it.setHdrInfo(source.hdr)
                it.setMode(
                    when {
                        useHdr -> TextureRenderer.Mode.HLG_PASSTHROUGH
                        source.hdr.isHdr -> TextureRenderer.Mode.HLG_TO_SDR
                        else -> TextureRenderer.Mode.SDR
                    }
                )
            }
            renderer = videoRenderer

            decoder = MediaCodec.createDecoderByType(source.mime).also {
                it.configure(source.format, videoRenderer.inputSurface, null, 0)
                it.start()
            }

            val encoderMime = if (useHdr) {
                MediaFormat.MIMETYPE_VIDEO_HEVC
            } else {
                MediaFormat.MIMETYPE_VIDEO_AVC
            }
            val encoderFormat = MediaFormat.createVideoFormat(
                encoderMime, outputWidth, outputHeight
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    if (useHdr) {
                        (outputWidth * outputHeight * 6).coerceIn(8_000_000, 40_000_000)
                    } else {
                        (outputWidth * outputHeight * 4).coerceIn(2_000_000, 20_000_000)
                    }
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (useHdr) {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, HdrInfo.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, HdrInfo.COLOR_TRANSFER_HLG)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, HdrInfo.COLOR_RANGE_LIMITED)
                    setInteger(
                        MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                    )
                }
            }

            val codec = (if (useHdr) {
                MediaCodec.createByCodecName(hdrEncoder!!.name)
            } else {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }).also {
                it.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            encoder = codec
            val encoderInputSurface = codec.createInputSurface()
            codec.start()
            encoderEglSurface = eglCore.createWindowSurface(encoderInputSurface)

            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            transcode(
                extractor = extractor,
                decoder = decoder,
                encoder = encoder,
                muxer = muxer,
                renderer = renderer,
                encoderEglSurface = encoderEglSurface,
                audio = audio,
                startUs = startUs,
                endUs = endUs,
                useHdr = useHdr,
                onProgress = onProgress,
            )

            muxer.stop()
            muxer.release()
            muxer = null

            Log.i(
                TAG,
                "导出完成：source=${source.hdr.label}, output=${if (useHdr) "HLG" else "SDR"}, " +
                    "size=${outputWidth}x${outputHeight}, bitDepth=${if (useHdr) 10 else 8}"
            )
            val result = if (outputFile != null) {
                tempFile.copyTo(outputFile, overwrite = true)
                Result(
                    uri = Uri.fromFile(outputFile),
                    displayPath = outputFile.absolutePath,
                )
            } else {
                publish(tempFile, outputName)
            }
            return result.copy(
                hdrPreserved = useHdr,
                hdrToneMappedToSdr = source.hdr.isHdr && !useHdr,
            )
        } finally {
            runCatching { muxer?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { renderer?.release() }
            encoderEglSurface?.let { surface ->
                runCatching { eglCore.releaseSurface(surface) }
            }
            runCatching { eglCore.release() }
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
        audio: EncodedAudio?,
        startUs: Long,
        endUs: Long,
        useHdr: Boolean,
        onProgress: ((Int) -> Unit)?,
    ) {
        val decoderInfo = MediaCodec.BufferInfo()
        val encoderInfo = MediaCodec.BufferInfo()
        var inputEnded = false
        var decoderDone = false
        var encoderDone = false
        var muxerStarted = false
        var outputTrack = -1
        var audioTrack = -1
        var audioWritten = false
        var lastProgress = -1
        val durationUs = (endUs - startUs).coerceAtLeast(1L)

        fun drainEncoder(endOfStream: Boolean) {
            while (true) {
                val index = encoder.dequeueOutputBuffer(encoderInfo, 10_000L)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            val muxFormat = encoder.outputFormat
                            if (useHdr) {
                                muxFormat.setInteger(
                                    MediaFormat.KEY_COLOR_STANDARD,
                                    HdrInfo.COLOR_STANDARD_BT2020
                                )
                                muxFormat.setInteger(
                                    MediaFormat.KEY_COLOR_TRANSFER,
                                    HdrInfo.COLOR_TRANSFER_HLG
                                )
                                muxFormat.setInteger(
                                    MediaFormat.KEY_COLOR_RANGE,
                                    HdrInfo.COLOR_RANGE_LIMITED
                                )
                            }
                            outputTrack = muxer.addTrack(muxFormat)
                            if (audio != null) {
                                audioTrack = muxer.addTrack(audio.format)
                            }
                            muxer.start()
                            muxerStarted = true
                            if (audio != null && !audioWritten) {
                                audioWritten = true
                                writeAudioSamples(muxer, audio, audioTrack)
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
                        if (size < 0 || sampleTime >= endUs) {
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
                    val inRange = sourcePts >= startUs && sourcePts < endUs
                    val shouldRender = hasFrame && inRange
                    decoder.releaseOutputBuffer(outputIndex, shouldRender)
                    if (shouldRender) {
                        renderer.drawFrame(
                            encoderEglSurface,
                            (sourcePts - startUs).coerceAtLeast(0L) * 1000L,
                            scaleToFit = false,
                        )
                        val progress = (
                            (sourcePts - startUs) * 100L / durationUs
                            ).toInt().coerceIn(0, 99)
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

    private fun writeAudioSamples(
        muxer: MediaMuxer,
        audio: EncodedAudio,
        trackIndex: Int,
    ) {
        val audioInfo = MediaCodec.BufferInfo()
        audio.samples.forEach { sample ->
            audioInfo.set(0, sample.data.size, sample.ptsUs, sample.flags)
            muxer.writeSampleData(
                trackIndex,
                ByteBuffer.wrap(sample.data),
                audioInfo,
            )
        }
    }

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
                        ?: error("音频编码器输入 buffer 为空")
                    inputBuffer.clear()
                    val chunk = min(remaining, inputBuffer.capacity())
                    buffer.position(position)
                    buffer.limit(position + chunk)
                    inputBuffer.put(buffer)
                    encoder!!.queueInputBuffer(inputIndex, 0, chunk, ptsUs, 0)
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
                                (sourcePts - trimStartUs).coerceAtLeast(0L),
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

    private fun readRotationFallback(sourceUri: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, sourceUri)
            val degrees = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            normalizeRotation(degrees)
        } catch (exception: Throwable) {
            Log.w(TAG, "读取 rotation 失败，按 0 处理", exception)
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun normalizeRotation(degrees: Int): Int {
        return ((degrees % 360) + 360) % 360
    }

    private fun even(value: Int): Int = (value / 2 * 2).coerceAtLeast(2)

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

    private fun publish(tempFile: File, displayName: String): Result {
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
