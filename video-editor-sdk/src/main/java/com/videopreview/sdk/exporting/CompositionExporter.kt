package com.videopreview.sdk.exporting

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import com.videopreview.sdk.preview.EglCore
import com.videopreview.sdk.preview.TextureRenderer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 单 Encoder + 单 Muxer 的两段视频合成。
 *
 * 视频：
 * - 输出编码器只创建一次
 * - 每段单独解码/渲染
 * - 第二段 PTS 加上前一段实际输出时长
 *
 * 音频：
 * - 一个 AAC 编码器
 * - 统一 OutputSpec 的 sampleRate/channelCount
 * - 不同采样率/声道做线性重采样和声道转换
 * - 缺失音频补静音
 */
class CompositionExporter(private val context: Context) {

    companion object {
        private const val TAG = "CompositionExporter"
        private const val TIMEOUT_US = 10_000L
    }

    private data class AudioPcm(
        val samples: ShortArray,
        val sampleRate: Int,
        val channelCount: Int,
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
        request: CompositionExportRequest,
        onProgress: ((Int) -> Unit)? = null,
    ): VideoExporter.Result {
        require(request.clips.isNotEmpty()) { "至少需要一个 Clip" }
        require(request.clips.size <= 2) { "当前最多支持两个 Clip" }

        val output = request.output ?: deriveOutputSpec(request.clips.first())
        val outputName = "VideoComposition_${
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        }.mp4"
        val tempFile = File(context.cacheDir, "composition_$outputName")

        try {
            val audio = if (request.muteAudio) {
                null
            } else {
                encodeAudio(request.clips, output) { percent ->
                    onProgress?.invoke((percent * 20 / 100).coerceIn(0, 20))
                }
            }

            transcodeVideo(
                clips = request.clips,
                output = output,
                audio = audio,
                outputFile = tempFile,
                onProgress = { percent ->
                    onProgress?.invoke((20 + percent * 80 / 100).coerceIn(20, 100))
                },
            )

            return VideoExporter(context).publish(
                tempFile = tempFile,
                displayName = outputName,
            ) {}
        } catch (error: Throwable) {
            Log.e(TAG, "composition failed", error)
            throw error
        } finally {
            runCatching { tempFile.delete() }
        }
    }

    private fun deriveOutputSpec(first: ExportClip): CompositionOutputSpec {
        val width = (first.metadata.displayWidth / 2 * 2).coerceAtLeast(2)
        val height = (first.metadata.displayHeight / 2 * 2).coerceAtLeast(2)
        val sampleRate = first.metadata.sampleRate.takeIf { it > 0 } ?: 48_000
        val channels = first.metadata.channelCount.coerceIn(1, 2)
        return CompositionOutputSpec(
            width = width,
            height = height,
            frameRate = 30,
            sampleRate = sampleRate,
            channelCount = channels,
        )
    }

    // ---------------------------------------------------------------------
    // Audio
    // ---------------------------------------------------------------------

    private fun encodeAudio(
        clips: List<ExportClip>,
        output: CompositionOutputSpec,
        onProgress: ((Int) -> Unit)?,
    ): EncodedAudio? {
        if (clips.none { it.metadata.hasAudio }) {
            return null
        }

        val encoder = MediaCodec.createEncoderByType("audio/mp4a-latm")
        var outputFormat: MediaFormat? = null
        val samples = mutableListOf<EncodedSample>()
        val encoderInfo = MediaCodec.BufferInfo()

        try {
            val format = MediaFormat.createAudioFormat(
                "audio/mp4a-latm",
                output.sampleRate,
                output.channelCount,
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            var encodedDone = false
            fun drainEncoder(endOfStream: Boolean) {
                while (true) {
                    val index = encoder.dequeueOutputBuffer(encoderInfo, TIMEOUT_US)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            outputFormat = encoder.outputFormat
                        }

                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) return
                            Thread.sleep(5L)
                        }

                        index >= 0 -> {
                            val buffer = encoder.getOutputBuffer(index)
                            val isConfig = encoderInfo.flags and
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (buffer != null &&
                                encoderInfo.size > 0 &&
                                !isConfig
                            ) {
                                val bytes = ByteArray(encoderInfo.size)
                                buffer.position(encoderInfo.offset)
                                buffer.limit(encoderInfo.offset + encoderInfo.size)
                                buffer.get(bytes)
                                samples.add(
                                    EncodedSample(
                                        data = bytes,
                                        ptsUs = encoderInfo.presentationTimeUs,
                                        flags = encoderInfo.flags and
                                            MediaCodec.BUFFER_FLAG_KEY_FRAME,
                                    )
                                )
                            }
                            encoder.releaseOutputBuffer(index, false)
                            if (encoderInfo.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            ) {
                                encodedDone = true
                                return
                            }
                        }
                    }
                }
            }

            var offsetUs = 0L
            clips.forEachIndexed { index, clip ->
                val pcm = decodePcm(clip)
                val pcmBytes = convertPcm(
                    pcm = pcm,
                    durationUs = clip.range.durationUs,
                    output = output,
                )
                feedPcm(
                    encoder = encoder,
                    pcm = pcmBytes,
                    sampleRate = output.sampleRate,
                    channelCount = output.channelCount,
                    offsetUs = offsetUs,
                    drain = ::drainEncoder,
                )
                offsetUs += clip.range.durationUs
                onProgress?.invoke((index + 1) * 100 / clips.size)
            }

            while (true) {
                val inputIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
                if (inputIndex >= 0) {
                    encoder.queueInputBuffer(
                        inputIndex,
                        0,
                        0,
                        0L,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                    )
                    break
                }
                drainEncoder(false)
            }

            while (!encodedDone) {
                drainEncoder(true)
            }

            val audioFormat = outputFormat ?: return null
            return if (samples.isEmpty()) null else EncodedAudio(audioFormat, samples)
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
        }
    }

    private fun decodePcm(clip: ExportClip): AudioPcm? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, clip.source.uri, null)
            val track = findTrack(extractor, "audio/") ?: return null
            val sourceFormat = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            extractor.seekTo(clip.range.startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val sampleRate = sourceFormat.safeInt(MediaFormat.KEY_SAMPLE_RATE)
                .takeIf { it > 0 } ?: 48_000
            val channelCount = sourceFormat.safeInt(MediaFormat.KEY_CHANNEL_COUNT)
                .takeIf { it > 0 } ?: 2

            decoder = MediaCodec.createDecoderByType(
                sourceFormat.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm"
            ).also {
                it.configure(sourceFormat, null, null, 0)
                it.start()
            }

            val out = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputDone = false
            var loops = 0

            while (!outputDone) {
                loops++
                if (loops > 1_000_000) error("音频解码超时")
                if (!inputEnded) {
                    val inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = decoder.getInputBuffer(inputIndex)
                        if (inputBuffer == null) {
                            inputEnded = true
                        } else {
                            inputBuffer.clear()
                            val size = extractor.readSampleData(inputBuffer, 0)
                            val sampleTime = extractor.sampleTime
                            if (size < 0 || sampleTime >= clip.range.endUs) {
                                decoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEnded = true
                            } else {
                                decoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    size,
                                    sampleTime,
                                    0,
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outputIndex = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outputIndex >= 0) {
                    val buffer = decoder.getOutputBuffer(outputIndex)
                    val isEnd = info.flags and
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    if (buffer != null &&
                        info.size > 0 &&
                        info.presentationTimeUs >= clip.range.startUs &&
                        info.presentationTimeUs < clip.range.endUs
                    ) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buffer.get(bytes)
                        out.write(bytes)
                    }
                    decoder.releaseOutputBuffer(outputIndex, false)
                    if (isEnd) outputDone = true
                }
            }

            if (out.size() < 2) return null
            val byteBuffer = ByteBuffer.wrap(out.toByteArray())
                .order(ByteOrder.nativeOrder())
            val shorts = ShortArray(out.size() / 2)
            byteBuffer.asShortBuffer().get(shorts)
            return AudioPcm(shorts, sampleRate, channelCount)
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun convertPcm(
        pcm: AudioPcm?,
        durationUs: Long,
        output: CompositionOutputSpec,
    ): ByteArray {
        val outFrames = max(
            1,
            (durationUs * output.sampleRate / 1_000_000L).toInt(),
        )
        val frameBytes = output.channelCount * 2
        val result = ByteBuffer.allocate(outFrames * frameBytes)
            .order(ByteOrder.nativeOrder())
        val outShorts = result.asShortBuffer()

        if (pcm == null || pcm.samples.isEmpty()) {
            repeat(outFrames * output.channelCount) { outShorts.put(0) }
            return result.array()
        }

        val srcFrames = pcm.samples.size / pcm.channelCount
        for (frame in 0 until outFrames) {
            val srcPos = frame.toDouble() * pcm.sampleRate / output.sampleRate
            val srcIndex = srcPos.toInt().coerceIn(0, srcFrames - 1)
            val nextIndex = (srcIndex + 1).coerceAtMost(srcFrames - 1)
            val fraction = srcPos - srcIndex

            for (channel in 0 until output.channelCount) {
                val srcChannel = when {
                    pcm.channelCount == output.channelCount -> channel
                    pcm.channelCount == 1 -> 0
                    channel == 0 -> 0
                    else -> 1
                }
                val a = pcm.samples[srcIndex * pcm.channelCount + srcChannel]
                val b = pcm.samples[nextIndex * pcm.channelCount + srcChannel]
                outShorts.put((a + (b - a) * fraction).roundToInt().toShort())
            }
        }
        return result.array()
    }

    private fun feedPcm(
        encoder: MediaCodec,
        pcm: ByteArray,
        sampleRate: Int,
        channelCount: Int,
        offsetUs: Long,
        drain: (Boolean) -> Unit,
    ) {
        val frameBytes = channelCount * 2
        var fedBytes = 0
        while (fedBytes < pcm.size) {
            val inputIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
            if (inputIndex < 0) {
                drain(false)
                continue
            }
            val input = encoder.getInputBuffer(inputIndex) ?: error("音频编码输入 buffer 为空")
            input.clear()
            val capacity = (input.capacity() / frameBytes) * frameBytes
            val chunk = min(capacity, pcm.size - fedBytes)
            val framesFed = fedBytes / frameBytes
            val ptsUs = offsetUs + framesFed * 1_000_000L / sampleRate
            input.put(pcm, fedBytes, chunk)
            encoder.queueInputBuffer(inputIndex, 0, chunk, ptsUs, 0)
            fedBytes += chunk
        }
    }

    // ---------------------------------------------------------------------
    // Video
    // ---------------------------------------------------------------------

    private fun transcodeVideo(
        clips: List<ExportClip>,
        output: CompositionOutputSpec,
        audio: EncodedAudio?,
        outputFile: File,
        onProgress: ((Int) -> Unit)?,
    ) {
        val eglCore = EglCore().also { it.makeCurrentOffscreen() }
        var encoder: MediaCodec? = null
        var encoderSurface: android.opengl.EGLSurface? = null
        var muxer: MediaMuxer? = null

        try {
            val encoderFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC,
                output.width,
                output.height,
            ).apply {
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    (output.width * output.height * 4).coerceIn(2_000_000, 20_000_000),
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, output.frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
            }
            val activeEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder = activeEncoder
            activeEncoder.configure(
                encoderFormat,
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            val inputSurface = activeEncoder.createInputSurface()
            activeEncoder.start()
            val eglSurface = eglCore.createWindowSurface(inputSurface)
            encoderSurface = eglSurface
            val activeMuxer = MediaMuxer(
                outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = activeMuxer

            val encoderInfo = MediaCodec.BufferInfo()
            var muxerStarted = false
            var videoTrack = -1
            var audioTrack = -1
            var encoderDone = false
            var audioWritten = false

            fun drainEncoder(endOfStream: Boolean) {
                while (true) {
                    val index = activeEncoder.dequeueOutputBuffer(encoderInfo, TIMEOUT_US)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                videoTrack = activeMuxer.addTrack(activeEncoder.outputFormat)
                                audio?.let {
                                    audioTrack = activeMuxer.addTrack(it.format)
                                }
                                activeMuxer.start()
                                muxerStarted = true
                                if (audio != null && !audioWritten) {
                                    audioWritten = true
                                    val audioInfo = MediaCodec.BufferInfo()
                                    audio.samples.forEach { sample ->
                                        audioInfo.set(
                                            0,
                                            sample.data.size,
                                            sample.ptsUs,
                                            sample.flags,
                                        )
                                        activeMuxer.writeSampleData(
                                            audioTrack,
                                            ByteBuffer.wrap(sample.data),
                                            audioInfo,
                                        )
                                    }
                                }
                            }
                        }

                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) return
                            Thread.sleep(5L)
                        }

                        index >= 0 -> {
                            val buffer = activeEncoder.getOutputBuffer(index)
                            val isConfig = encoderInfo.flags and
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            if (buffer != null &&
                                encoderInfo.size > 0 &&
                                !isConfig &&
                                muxerStarted
                            ) {
                                buffer.position(encoderInfo.offset)
                                buffer.limit(encoderInfo.offset + encoderInfo.size)
                                activeMuxer.writeSampleData(videoTrack, buffer, encoderInfo)
                            }
                            activeEncoder.releaseOutputBuffer(index, false)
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

            var outputOffsetUs = 0L
            val frameUs = 1_000_000L / output.frameRate.coerceAtLeast(1)

            clips.forEachIndexed { index, clip ->
                var clipEndUs = outputOffsetUs
                clipEndUs = max(
                    clipEndUs,
                    transcodeClip(
                        clip = clip,
                        eglCore = eglCore,
                        encoder = activeEncoder,
                        encoderSurface = eglSurface,
                        outputOffsetUs = outputOffsetUs,
                        outputFrameUs = frameUs,
                        drainEncoder = ::drainEncoder,
                    ),
                )
                outputOffsetUs = max(
                    outputOffsetUs + clip.range.durationUs,
                    clipEndUs + frameUs,
                )
                onProgress?.invoke((index + 1) * 100 / clips.size)
            }

            activeEncoder.signalEndOfInputStream()
            while (!encoderDone) {
                drainEncoder(true)
            }

            activeMuxer.stop()
            activeMuxer.release()
            muxer = null
        } finally {
            runCatching { muxer?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            encoderSurface?.let { surface ->
                runCatching { eglCore.releaseSurface(surface) }
            }
            runCatching { eglCore.release() }
        }
    }

    private fun transcodeClip(
        clip: ExportClip,
        eglCore: EglCore,
        encoder: MediaCodec,
        encoderSurface: android.opengl.EGLSurface,
        outputOffsetUs: Long,
        outputFrameUs: Long,
        drainEncoder: (Boolean) -> Unit,
    ): Long {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var renderer: TextureRenderer? = null
        try {
            extractor.setDataSource(context, clip.source.uri, null)
            val track = findTrack(extractor, "video/") ?: error("源视频没有视频轨")
            val format = extractor.getTrackFormat(track)
            val width = format.safeInt(MediaFormat.KEY_WIDTH)
            val height = format.safeInt(MediaFormat.KEY_HEIGHT)
            val rotation = format.safeInt(MediaFormat.KEY_ROTATION)
            if (width <= 0 || height <= 0) error("视频尺寸异常")

            extractor.selectTrack(track)
            extractor.seekTo(clip.range.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            eglCore.makeCurrentOffscreen()
            renderer = TextureRenderer(eglCore).also {
                it.setVideoSize(width, height)
                it.setRotation(rotation)
            }
            val activeDecoder = MediaCodec.createDecoderByType(
                format.getString(MediaFormat.KEY_MIME) ?: "video/avc"
            )
            decoder = activeDecoder
            activeDecoder.configure(format, renderer.inputSurface, null, 0)
            activeDecoder.start()

            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputDone = false
            var lastPtsUs = outputOffsetUs
            var loops = 0

            while (!outputDone) {
                loops++
                if (loops > 2_000_000) error("视频解码超时")

                if (!inputEnded) {
                    val inputIndex = activeDecoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val input = activeDecoder.getInputBuffer(inputIndex)
                        if (input == null) {
                            inputEnded = true
                        } else {
                            input.clear()
                            val size = extractor.readSampleData(input, 0)
                            val sampleTime = extractor.sampleTime
                            if (size < 0 || sampleTime >= clip.range.endUs) {
                                activeDecoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEnded = true
                            } else {
                                activeDecoder.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    size,
                                    sampleTime,
                                    0,
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                val outputIndex = activeDecoder.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outputIndex >= 0) {
                    val hasFrame = info.size > 0
                    val sourcePts = info.presentationTimeUs
                    val inRange = sourcePts >= clip.range.startUs &&
                        sourcePts < clip.range.endUs
                    val render = hasFrame && inRange
                    activeDecoder.releaseOutputBuffer(outputIndex, render)
                    if (render) {
                        val outputPtsUs = outputOffsetUs +
                            (sourcePts - clip.range.startUs)
                        renderer.drawFrame(encoderSurface, outputPtsUs * 1000L)
                        lastPtsUs = max(lastPtsUs, outputPtsUs)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputDone = true
                    }
                }

                drainEncoder(false)
            }

            return lastPtsUs + outputFrameUs
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { renderer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index)
                .getString(MediaFormat.KEY_MIME)
                ?: continue
            if (mime.startsWith(prefix)) return index
        }
        return null
    }

    private fun MediaFormat.safeInt(key: String): Int =
        runCatching { if (containsKey(key)) getInteger(key) else 0 }
            .getOrDefault(0)
}