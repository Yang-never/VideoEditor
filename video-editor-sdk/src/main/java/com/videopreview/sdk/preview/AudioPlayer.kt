package com.videopreview.sdk.preview

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.videopreview.sdk.core.AudioInfo
import com.videopreview.sdk.core.PlaybackClock
import kotlin.math.max

/**
 * 音频播放器：MediaExtractor 选音轨 → MediaCodec 解 PCM → AudioTrack 播放。
 *
 * 它同时实现 [PlaybackClock]：
 * - 位置来自 AudioTrack 的 playbackHeadPosition；
 * - 视频解码器按这个位置等待，实现“音频为主时钟”的音画同步；
 * - 循环/seek 时 generation +1，并记录 seekTargetUs，视频据此到同一目标；
 * - 支持 startPaused，用于导入后默认暂停。
 *
 * 线程：
 * - prepare()/start()/pause()/resume()/seekTo()/release() 由外部线程调用；
 * - audioLoop() 在独立的 AudioDecoder 线程里跑，AudioTrack.write 会自然限速；
 * - seek/循环实际在音频线程执行，避免跨线程操作 AudioTrack/codec。
 */
class AudioPlayer(
    private val context: Context,
    private val uri: Uri,
    private val listener: Listener,
) : PlaybackClock {

    interface Listener {
        fun onAudioInfo(info: AudioInfo)
        fun onAudioError(message: String, cause: Throwable?)
        fun onAudioEnded()
    }

    companion object {
        private const val TAG = "AudioPlayer"
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }

    private var mediaExtractor: MediaExtractor? = null
    private var mediaCodec: MediaCodec? = null
    private var audioTrack: AudioTrack? = null
    private var assetFileDescriptor: AssetFileDescriptor? = null
    private var audioThread: Thread? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var isPaused = false

    @Volatile
    private var isReady = false

    @Volatile
    private var isEnded = false

    /** 静音只影响 AudioTrack 输出，不影响播放头和音画同步 */
    @Volatile
    private var isMuted = false

    /** 外部请求的 seek 位置；-1 表示没有请求 */
    @Volatile
    private var pendingSeekUs = -1L

    /** 最近一次 seek/循环的目标位置，视频用它对时钟 */
    @Volatile
    private var clockSeekTargetUs = 0L

    @Volatile
    var isLooping: Boolean = true

    /** 每次循环/seek/重置 +1，视频据此判断是否要跟随到 seekTargetUs */
    @Volatile
    private var clockGeneration = 0

    private var sampleRate = 0
    private var channelCount = 0
    private var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

    @Volatile
    private var basePtsUs = 0L
    private var hasBasePts = false
    private var discardAudioUntilUs = -1L

    /**
     * 打开音轨、选解码器、configure、创建 AudioTrack。
     * 返回 null 表示文件没有音频轨（不是错误）。
     */
    fun prepare(): AudioInfo? {
        val extractor = MediaExtractor()
        this.mediaExtractor = extractor

        var descriptor: AssetFileDescriptor? = null
        var fileDescriptorOpened = false
        try {
            descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
            if (descriptor != null) {
                assetFileDescriptor = descriptor
                val declaredLength = descriptor.declaredLength
                if (declaredLength >= 0L) {
                    extractor.setDataSource(
                        descriptor.fileDescriptor,
                        descriptor.startOffset,
                        declaredLength
                    )
                } else {
                    extractor.setDataSource(descriptor.fileDescriptor)
                }
                fileDescriptorOpened = true
            }
        } catch (exception: Throwable) {
            Log.w(TAG, "通过 fd 打开音频失败，回退 ContentResolver", exception)
        }

        if (!fileDescriptorOpened) {
            extractor.setDataSource(context, uri, null)
        }

        var audioTrackIndex = -1
        var audioFormat: MediaFormat? = null
        for (trackIndex in 0 until extractor.trackCount) {
            val trackFormat = extractor.getTrackFormat(trackIndex)
            val mimeType = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
            if (mimeType.startsWith("audio/")) {
                audioTrackIndex = trackIndex
                audioFormat = trackFormat
                break
            }
        }

        val format = audioFormat
        if (format == null || audioTrackIndex < 0) {
            Log.i(TAG, "文件没有音频轨，静音预览")
            runCatching { extractor.release() }
            runCatching { descriptor?.close() }
            this.mediaExtractor = null
            this.assetFileDescriptor = null
            return null
        }

        extractor.selectTrack(audioTrackIndex)

        sampleRate = format.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE)
        channelCount = format.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT)
        val formatPcmEncoding = format.getIntOrZero(MediaFormat.KEY_PCM_ENCODING)
        pcmEncoding = if (formatPcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            AudioFormat.ENCODING_PCM_FLOAT
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }

        if (sampleRate <= 0 || channelCount <= 0) {
            throw IllegalStateException("音频轨参数异常：sampleRate=$sampleRate, channels=$channelCount")
        }

        val decoderName = findAudioDecoder(format)
        val codec = MediaCodec.createByCodecName(decoderName)
        codec.configure(format, null, null, 0)
        mediaCodec = codec

        audioTrack = createAudioTrack(sampleRate, channelCount, pcmEncoding)
        applyMuted()
        val info = AudioInfo(
            mime = format.getString(MediaFormat.KEY_MIME) ?: "audio/unknown",
            sampleRate = sampleRate,
            channelCount = channelCount,
            decoderName = decoderName,
        )
        Log.i(TAG, "音频准备完成：$info")
        listener.onAudioInfo(info)
        return info
    }

    /** 启动 AudioTrack 和音频解码线程；startPaused=true 时先不出声。 */
    fun start(startPaused: Boolean = false) {
        val codec = mediaCodec ?: error("请先调用 prepare()")
        val track = audioTrack ?: error("AudioTrack 未创建")
        if (isRunning) {
            return
        }

        codec.start()
        isRunning = true
        isPaused = startPaused
        isEnded = false
        isReady = true
        basePtsUs = 0L
        hasBasePts = false
        discardAudioUntilUs = -1L
        clockSeekTargetUs = 0L
        if (!startPaused) {
            track.play()
        }
        audioThread = Thread({ audioLoop() }, "AudioDecoder").also { thread ->
            thread.start()
        }
        Log.i(TAG, "音频线程已启动：${sampleRate}Hz, ${channelCount}ch, paused=$startPaused")
    }

    /** 循环/重播时重置音频到 0。 */
    fun restart() {
        val codec = mediaCodec ?: return
        val extractor = mediaExtractor ?: return
        val track = audioTrack ?: return
        if (isRunning) {
            return
        }

        resetToStart(codec, extractor, track)
        isRunning = true
        isPaused = false
        isEnded = false
        isReady = true
        audioThread = Thread({ audioLoop() }, "AudioDecoder").also { thread ->
            thread.start()
        }
        Log.i(TAG, "音频重新播放")
    }

    // ------------------------------------------------------------ 控制

    fun pause() {
        isPaused = true
        runCatching {
            if (audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                audioTrack?.pause()
            }
        }
        Log.i(TAG, "音频暂停")
    }

    fun resume() {
        isPaused = false
        runCatching {
            if (!isEnded && audioTrack?.playState != AudioTrack.PLAYSTATE_PLAYING) {
                audioTrack?.play()
            }
        }
        Log.i(TAG, "音频恢复")
    }

    /** 静音：只把 AudioTrack 音量设为 0，播放头继续推进，音画同步不受影响。 */
    fun setMuted(muted: Boolean) {
        isMuted = muted
        applyMuted()
        Log.i(TAG, "音频静音：$muted")
    }

    private fun applyMuted() {
        audioTrack?.let { track ->
            runCatching { track.setVolume(if (isMuted) 0f else 1f) }
        }
    }

    /** 请求 seek；实际执行在音频线程，保证 AudioTrack/codec 不跨线程操作。 */
    fun seekTo(positionUs: Long) {
        pendingSeekUs = positionUs.coerceAtLeast(0L)
        Log.i(TAG, "音频请求 seek 到 ${positionUs}us")
    }

    // ------------------------------------------------------------ 音频循环

    private fun audioLoop() {
        val codec = mediaCodec
        val extractor = mediaExtractor
        val track = audioTrack
        if (codec == null || extractor == null || track == null) {
            listener.onAudioError("音频循环启动失败：codec/extractor/track 为空", null)
            return
        }

        val bufferInfo = MediaCodec.BufferInfo()
        var inputEnded = false

        try {
            while (isRunning) {
                val seekTarget = pendingSeekUs
                if (seekTarget >= 0L) {
                    pendingSeekUs = -1L
                    seekToInternal(codec, extractor, track, seekTarget)
                    inputEnded = false
                    continue
                }

                if (isPaused) {
                    Thread.sleep(10L)
                    continue
                }

                if (track.playState != AudioTrack.PLAYSTATE_PLAYING && !isEnded) {
                    track.play()
                }

                if (!inputEnded) {
                    val inputBufferIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputBufferIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputBufferIndex)
                        if (inputBuffer == null) {
                            Log.w(TAG, "getInputBuffer($inputBufferIndex) 返回 null")
                        } else {
                            inputBuffer.clear()
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputEnded = true
                                Log.i(TAG, "音频输入结束，已送入 EOS")
                            } else {
                                codec.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    sampleSize,
                                    extractor.sampleTime,
                                    0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                when (val outputBufferIndex =
                    codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        handleOutputFormatChanged(codec)
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit

                    else -> {
                        if (outputBufferIndex >= 0) {
                            val presentationTimeUs =
                                bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                            val isEndOfStream =
                                bufferInfo.flags and
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            val shouldDiscard = discardAudioUntilUs >= 0L &&
                                presentationTimeUs < discardAudioUntilUs &&
                                !isEndOfStream

                            val outputBuffer = codec.getOutputBuffer(outputBufferIndex)
                            if (!shouldDiscard &&
                                outputBuffer != null &&
                                bufferInfo.size > 0
                            ) {
                                discardAudioUntilUs = -1L
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                                if (!hasBasePts) {
                                    basePtsUs = presentationTimeUs
                                    hasBasePts = true
                                }

                                val written = track.write(
                                    outputBuffer,
                                    bufferInfo.size,
                                    AudioTrack.WRITE_BLOCKING
                                )
                                if (written < 0) {
                                    Log.e(TAG, "AudioTrack.write 失败：$written")
                                }
                            }
                            codec.releaseOutputBuffer(outputBufferIndex, false)

                            if (isEndOfStream) {
                                if (isLooping) {
                                    resetToStart(codec, extractor, track)
                                    inputEnded = false
                                    Log.i(TAG, "音频 EOS → 回到 0 秒循环")
                                } else {
                                    isEnded = true
                                    isRunning = false
                                    listener.onAudioEnded()
                                    Log.i(TAG, "音频 EOS → 停止")
                                    break
                                }
                            }
                        }
                    }
                }
            }
        } catch (exception: Throwable) {
            if (isRunning) {
                Log.e(TAG, "音频线程异常", exception)
                listener.onAudioError("音频线程异常：${exception.message}", exception)
            }
        } finally {
            Log.i(TAG, "音频线程退出")
        }
    }

    private fun handleOutputFormatChanged(codec: MediaCodec) {
        val outputFormat = codec.outputFormat
        val outputSampleRate = outputFormat.getIntOrZero(MediaFormat.KEY_SAMPLE_RATE)
        val outputChannelCount = outputFormat.getIntOrZero(MediaFormat.KEY_CHANNEL_COUNT)
        Log.i(
            TAG,
            "音频输出格式：${outputSampleRate}Hz, ${outputChannelCount}ch"
        )
        if (outputSampleRate > 0 && outputSampleRate != sampleRate) {
            Log.w(TAG, "输出采样率与配置不一致，继续按配置播放")
        }
        if (outputChannelCount > 0 && outputChannelCount != channelCount) {
            Log.w(TAG, "输出声道数与配置不一致，继续按配置播放")
        }
    }

    private fun seekToInternal(
        codec: MediaCodec,
        extractor: MediaExtractor,
        track: AudioTrack,
        positionUs: Long,
    ) {
        val targetUs = positionUs.coerceAtLeast(0L)
        runCatching { track.pause() }
        runCatching { track.flush() }

        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()

        basePtsUs = targetUs
        hasBasePts = false
        discardAudioUntilUs = targetUs
        clockSeekTargetUs = targetUs
        clockGeneration += 1
        isEnded = false
        isReady = true

        if (!isPaused) {
            track.play()
        }
        Log.i(TAG, "音频 seek 完成：${targetUs}us")
    }

    private fun resetToStart(
        codec: MediaCodec,
        extractor: MediaExtractor,
        track: AudioTrack,
    ) {
        runCatching { track.pause() }
        runCatching { track.flush() }
        extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        basePtsUs = 0L
        hasBasePts = false
        discardAudioUntilUs = -1L
        clockSeekTargetUs = 0L
        clockGeneration += 1
        isEnded = false
        isReady = true
        track.play()
    }

    // ------------------------------------------------------------ PlaybackClock

    override fun positionUs(): Long {
        val track = audioTrack ?: return 0L
        return runCatching {
            val framesPlayed = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            basePtsUs + framesPlayed * 1_000_000L / sampleRate.coerceAtLeast(1)
        }.getOrDefault(0L)
    }

    override fun generation(): Int {
        return clockGeneration
    }

    override fun isClockReady(): Boolean {
        return isReady && audioTrack?.playState == AudioTrack.PLAYSTATE_PLAYING
    }

    override fun seekTargetUs(): Long {
        return clockSeekTargetUs
    }

    // ------------------------------------------------------------ 创建 AudioTrack

    private fun createAudioTrack(
        sampleRate: Int,
        channelCount: Int,
        pcmEncoding: Int,
    ): AudioTrack {
        val channelMask = when (channelCount) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            else -> throw IllegalArgumentException("暂不支持 $channelCount 声道音频")
        }
        val bytesPerSample = if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
        val minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, pcmEncoding)
        val targetBufferSize = sampleRate * channelCount * bytesPerSample / 5
        val bufferSize = max(minBufferSize, targetBufferSize)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val audioFormat = AudioFormat.Builder()
            .setEncoding(pcmEncoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        return AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun findAudioDecoder(format: MediaFormat): String {
        val decoderName = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            .findDecoderForFormat(format)
        if (decoderName.isNullOrEmpty()) {
            throw IllegalStateException(
                "没有音频解码器：${format.getString(MediaFormat.KEY_MIME)}"
            )
        }
        return decoderName
    }

    // ------------------------------------------------------------ 释放

    fun release() {
        isRunning = false
        isPaused = false
        isReady = false

        val thread = audioThread
        audioThread = null
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(800L)
                if (thread.isAlive) {
                    Log.w(TAG, "音频线程未在 800ms 内退出")
                }
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        audioTrack?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }
        audioTrack = null

        mediaCodec?.let { codec ->
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        mediaCodec = null

        mediaExtractor?.let { extractor ->
            runCatching { extractor.release() }
        }
        mediaExtractor = null

        assetFileDescriptor?.let { descriptor ->
            runCatching { descriptor.close() }
        }
        assetFileDescriptor = null

        Log.i(TAG, "音频播放器已释放")
    }

    private fun MediaFormat.getIntOrZero(key: String): Int {
        if (!containsKey(key)) {
            return 0
        }
        return runCatching { getInteger(key) }.getOrDefault(0)
    }
}