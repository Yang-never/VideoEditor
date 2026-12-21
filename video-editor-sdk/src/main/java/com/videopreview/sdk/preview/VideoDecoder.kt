package com.videopreview.sdk.preview

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.Surface
import com.videopreview.sdk.core.HdrInfo
import com.videopreview.sdk.core.PlaybackClock
import com.videopreview.sdk.core.VideoInfo
import kotlin.math.abs

/**
 * 视频解码器。
 *
 * 负责：
 * 1. 用 MediaExtractor 打开文件、选视频轨；
 * 2. 按“硬解优先、软解兜底”选 MediaCodec；
 * 3. configure 到 GL 侧 Surface ①，解码结果零拷贝写入；
 * 4. 在独立线程里跑 decodeLoop，按 PTS 控制播放节奏；
 * 5. 支持暂停、恢复、精确 seek、循环、释放；
 * 6. seek 时先到前一个同步帧，再丢弃目标 PTS 之前的输出，只显示第一帧 >= target；
 * 7. startPaused=true 时只解首帧，用于导入后默认暂停。
 *
 * 线程模型：
 * - prepare()/start()/pause()/resume()/seekTo()/release() 由外部线程调用；
 * - decodeLoop() 在自己的线程里跑，只通过 @Volatile 标志和 listener 通信。
 */
class VideoDecoder(
    private val context: Context,
    private val uri: Uri,
    private val outputSurface: Surface,
    private val listener: Listener,
    private val playbackClock: PlaybackClock? = null,
) {

    interface Listener {
        /** prepare() 成功后同步回调，携带静态视频信息 */
        fun onVideoInfo(info: VideoInfo)

        /** 解码器真实输出尺寸变化，解码线程回调 */
        fun onOutputFormatChanged(width: Int, height: Int, stride: Int, sliceHeight: Int)

        /** 首帧已经投递给 Surface ① */
        fun onFirstFrameShown()

        /** 非循环模式播放到结尾，解码线程已退出 */
        fun onPlaybackEnded()

        /** 任何解码异常都从这里抛给上层 */
        fun onDecodeError(message: String, cause: Throwable?)
    }

    companion object {
        private const val TAG = "VideoDecoder"
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val MAX_PACE_SLEEP_MS = 200L
    }

    private var mediaExtractor: MediaExtractor? = null
    private var mediaCodec: MediaCodec? = null
    private var assetFileDescriptor: AssetFileDescriptor? = null
    private var decodeThread: Thread? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var isPaused = false

    @Volatile
    private var pendingSeekUs = -1L

    /** 拖动游标时的实时预览目标；-1 表示没有拖动 */
    @Volatile
    private var scrubTargetUs = -1L

    /** 向左拖时已经退到同步帧，等真正解出一帧再继续判断 */
    @Volatile
    private var scrubReloadPending = false

    @Volatile
    var isLooping: Boolean = true

    /** 按源 PTS 返回播放倍率：0.25 = 4 倍慢，1 = 正常。 */
    @Volatile
    private var speedProvider: ((Long) -> Float)? = null

    fun setSpeedProvider(provider: ((Long) -> Float)?) {
        speedProvider = provider
        paceAnchorPtsUs = -1L
        paceAnchorWallNanos = 0L
    }

    private var isFirstFrameReported = false
    @Volatile
    private var paceAnchorPtsUs = -1L
    @Volatile
    private var paceAnchorWallNanos = 0L
    private var lastClockGeneration = -1
    private var needsFrameAfterSeek = false
    private var discardUntilUs = -1L
    private var videoTrackIndex = -1
    private var mimeType = ""

    /** 最近一次投递给 Surface 的视频帧 PTS，供缩略图轨道游标使用 */
    @Volatile
    var currentPositionUs: Long = 0L
        private set

    var videoInfo: VideoInfo? = null
        private set

    @Volatile
    var isEnded: Boolean = false
        private set

    // ------------------------------------------------------------ 准备

    /**
     * 打开数据源、选视频轨、选解码器、configure。
     * 会做 IO 和 codec configure，不要在主线程直接调用。
     */
    fun prepare(): VideoInfo {
        val mediaExtractor = MediaExtractor()

        var fileDescriptorOpened = false
        try {
            val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
            if (descriptor != null) {
                assetFileDescriptor = descriptor
                val declaredLength = descriptor.declaredLength
                if (declaredLength >= 0L) {
                    mediaExtractor.setDataSource(
                        descriptor.fileDescriptor,
                        descriptor.startOffset,
                        declaredLength
                    )
                } else {
                    mediaExtractor.setDataSource(descriptor.fileDescriptor)
                }
                fileDescriptorOpened = true
            }
        } catch (exception: Throwable) {
            Log.w(TAG, "通过 fd 打开失败，回退 ContentResolver", exception)
        }

        if (!fileDescriptorOpened) {
            mediaExtractor.setDataSource(context, uri, null)
        }
        this.mediaExtractor = mediaExtractor

        var selectedFormat: MediaFormat? = null
        for (trackIndex in 0 until mediaExtractor.trackCount) {
            val trackFormat = mediaExtractor.getTrackFormat(trackIndex)
            val trackMimeType = trackFormat.getString(MediaFormat.KEY_MIME) ?: continue
            if (trackMimeType.startsWith("video/")) {
                videoTrackIndex = trackIndex
                mimeType = trackMimeType
                selectedFormat = trackFormat
                break
            }
        }

        val format = selectedFormat
            ?: throw IllegalStateException("该文件不包含视频轨")
        mediaExtractor.selectTrack(videoTrackIndex)

        val videoWidth = format.getIntOrZero(MediaFormat.KEY_WIDTH)
        val videoHeight = format.getIntOrZero(MediaFormat.KEY_HEIGHT)
        val durationUs = format.getLongOrZero(MediaFormat.KEY_DURATION)
        val rotationDegrees = readRotation(format)
        val hdrInfo = HdrInfo.fromFormat(format, mimeType, videoWidth, videoHeight)
        Log.i(
            TAG,
            "视频轨：index=$videoTrackIndex, mime=$mimeType, " +
                "尺寸=${videoWidth}x$videoHeight, rotation=$rotationDegrees, durationUs=$durationUs, " +
                "hdr=${hdrInfo.label}, bitDepth=${hdrInfo.bitDepth}"
        )

        val candidateNames = findDecoderCandidates(format, mimeType)
        if (candidateNames.isEmpty()) {
            throw IllegalStateException("该格式没有可用解码器：$mimeType")
        }

        var createdCodec: MediaCodec? = null
        var usedDecoderName: String? = null
        var lastError: Throwable? = null

        for (candidateName in candidateNames) {
            val configureResult = runCatching {
                val codec = MediaCodec.createByCodecName(candidateName)
                codec.configure(format, outputSurface, null, 0)
                codec
            }
            configureResult.onSuccess { codec ->
                createdCodec = codec
                usedDecoderName = candidateName
                Log.i(TAG, "使用解码器：$candidateName")
            }
            configureResult.onFailure { exception ->
                lastError = exception
                Log.w(TAG, "解码器 $candidateName 不可用：${exception.message}")
            }
            if (createdCodec != null) {
                break
            }
        }

        val codec = createdCodec ?: throw IllegalStateException(
            "配置解码器失败：$mimeType，已尝试 $candidateNames",
            lastError
        )
        mediaCodec = codec

        val info = VideoInfo(
            mime = mimeType,
            width = videoWidth,
            height = videoHeight,
            rotationDegrees = rotationDegrees,
            durationUs = durationUs,
            decoderName = usedDecoderName ?: "unknown",
            trackIndex = videoTrackIndex,
            hdr = hdrInfo,
        )
        videoInfo = info
        Log.i(TAG, "prepare 完成：$info")
        listener.onVideoInfo(info)
        return info
    }

    /** 启动解码线程；startPaused=true 时只解第一帧，不继续播放。 */
    fun start(startPaused: Boolean = false) {
        val codec = mediaCodec ?: error("请先调用 prepare()")
        if (isRunning) {
            return
        }
        codec.start()
        isRunning = true
        isPaused = startPaused
        scrubTargetUs = -1L
        scrubReloadPending = false
        isEnded = false
        isFirstFrameReported = false
        // 暂停启动时也要允许解出第一帧，否则预览区是黑的
        needsFrameAfterSeek = startPaused
        discardUntilUs = -1L
        lastClockGeneration = playbackClock?.generation() ?: -1
        decodeThread = Thread({ decodeLoop() }, "VideoDecoder").also { thread ->
            thread.start()
        }
        Log.i(TAG, "解码线程已启动，paused=$startPaused")
    }

    /** 非循环模式播放结束后，从 0 秒重新开始。 */
    fun restart() {
        val codec = mediaCodec ?: return
        val extractor = mediaExtractor ?: return
        if (isRunning) {
            return
        }

        seekToInternal(codec, extractor, 0L)
        isRunning = true
        isPaused = false
        scrubTargetUs = -1L
        scrubReloadPending = false
        isEnded = false
        isFirstFrameReported = false
        lastClockGeneration = playbackClock?.generation() ?: -1
        decodeThread = Thread({ decodeLoop() }, "VideoDecoder").also { thread ->
            thread.start()
        }
        Log.i(TAG, "重新播放")
    }

    // ------------------------------------------------------------ 控制

    fun pause() {
        isPaused = true
        Log.i(TAG, "暂停")
    }

    fun resume() {
        isPaused = false
        Log.i(TAG, "恢复")
    }

    /** 请求跳转（微秒）。实际执行在解码线程，内部会 flush codec。 */
    fun seekTo(positionUs: Long) {
        val targetUs = positionUs.coerceAtLeast(0L)
        scrubTargetUs = -1L
        scrubReloadPending = false
        // 拖动预览已经显示到目标附近时，不再 flush 一次
        if (abs(targetUs - currentPositionUs) < 20_000L) {
            discardUntilUs = -1L
            needsFrameAfterSeek = false
            return
        }
        pendingSeekUs = targetUs
        Log.i(TAG, "请求 seek 到 ${positionUs}us")
    }

    /**
     * 拖动游标时的实时预览：
     * - 目标在当前帧之后：不 flush，继续向前解码并逐帧显示；
     * - 目标在当前帧之前较远：退回正常 seek。
     */
    fun scrubTo(positionUs: Long) {
        scrubTargetUs = positionUs.coerceAtLeast(0L)
    }

    // ------------------------------------------------------------ 解码循环

    private fun decodeLoop() {
        val codec = mediaCodec
        val extractor = mediaExtractor
        if (codec == null || extractor == null) {
            listener.onDecodeError("解码循环启动失败：codec/extractor 为空", null)
            return
        }

        val bufferInfo = MediaCodec.BufferInfo()
        var inputEnded = false

        try {
            while (isRunning) {
                val seekTargetUs = pendingSeekUs
                if (seekTargetUs >= 0L) {
                    pendingSeekUs = -1L
                    seekToInternal(codec, extractor, seekTargetUs)
                    inputEnded = false
                    isFirstFrameReported = false
                    isEnded = false
                }

                // 拖动预览：目标在当前帧之后时不 flush，继续向前解码
                if (scrubTargetUs >= 0L) {
                    val target = scrubTargetUs
                    val delta = target - currentPositionUs
                    if (scrubReloadPending) {
                        // 已经退到同步帧，等真正解出一帧后再继续判断
                        discardUntilUs = -1L
                        needsFrameAfterSeek = true
                    } else if (delta < -100_000L) {
                        // 向左拖：退到同步帧后逐帧解码，而不是只跳到目标帧
                        scrubReloadPending = true
                        extractor.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        codec.flush()
                        discardUntilUs = -1L
                        needsFrameAfterSeek = true
                        paceAnchorPtsUs = -1L
                        paceAnchorWallNanos = 0L
                        inputEnded = false
                        isFirstFrameReported = false
                        isEnded = false
                    } else if (delta <= 0L) {
                        // 已经追上目标：停止解码，等下一次手指移动
                        scrubTargetUs = -1L
                        discardUntilUs = -1L
                        needsFrameAfterSeek = false
                    } else {
                        discardUntilUs = -1L
                        needsFrameAfterSeek = true
                    }
                }

                // 音频已经循环/seek：视频跟着到同一个目标位置
                if (playbackClock != null &&
                    playbackClock.generation() != lastClockGeneration
                ) {
                    lastClockGeneration = playbackClock.generation()
                    val clockTargetUs = playbackClock.seekTargetUs()
                    scrubTargetUs = -1L
                    scrubReloadPending = false
                    if (abs(clockTargetUs - currentPositionUs) <= 50_000L) {
                        // 拖动预览已经到目标附近，最终 seek 不再 flush 一次
                        needsFrameAfterSeek = false
                        discardUntilUs = -1L
                        Log.i(TAG, "音频目标与当前帧接近，跳过视频 seek")
                    } else {
                        seekToInternal(codec, extractor, clockTargetUs)
                        inputEnded = false
                        isFirstFrameReported = false
                        isEnded = false
                        Log.i(TAG, "音频时钟重置，视频 seek 到 ${clockTargetUs}us")
                    }
                }

                if (isPaused && !needsFrameAfterSeek && scrubTargetUs < 0L) {
                    // 暂停期间墙钟还在走，恢复时重新锚定，避免瞬间快进
                    paceAnchorPtsUs = -1L
                    Thread.sleep(10L)
                    continue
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
                                Log.i(TAG, "输入结束，已送入 EOS")
                            } else {
                                val presentationTimeUs = extractor.sampleTime
                                codec.queueInputBuffer(
                                    inputBufferIndex,
                                    0,
                                    sampleSize,
                                    presentationTimeUs,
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

                            // 拖动预览：不丢弃中间帧，逐帧显示，手指移动时画面连续
                            if (scrubTargetUs >= 0L && !isEndOfStream) {
                                waitForPresentationTime(presentationTimeUs)
                                codec.releaseOutputBuffer(outputBufferIndex, true)
                                currentPositionUs = presentationTimeUs
                                needsFrameAfterSeek = false
                                scrubReloadPending = false
                                if (!isFirstFrameReported) {
                                    isFirstFrameReported = true
                                    listener.onFirstFrameShown()
                                }
                                if (presentationTimeUs >= scrubTargetUs) {
                                    scrubTargetUs = -1L
                                }
                            } else if (discardUntilUs >= 0L &&
                                presentationTimeUs < discardUntilUs &&
                                !isEndOfStream
                            ) {
                                codec.releaseOutputBuffer(outputBufferIndex, false)
                            } else {
                                scrubTargetUs = -1L
                                scrubReloadPending = false
                                discardUntilUs = -1L
                                waitForPresentationTime(presentationTimeUs)
                                codec.releaseOutputBuffer(outputBufferIndex, true)
                                currentPositionUs = presentationTimeUs
                                needsFrameAfterSeek = false

                                if (!isFirstFrameReported) {
                                    isFirstFrameReported = true
                                    listener.onFirstFrameShown()
                                }

                                if (isEndOfStream) {
                                    if (isLooping) {
                                        if (playbackClock != null) {
                                            // 音频是主时钟：如果音频还没回 0，等它先循环；
                                            // 如果音频已经循环过（generation 已变），直接 seek，避免多等一轮
                                            val currentGeneration = playbackClock.generation()
                                            if (currentGeneration == lastClockGeneration) {
                                                val deadlineNanos =
                                                    System.nanoTime() + 2_000_000_000L
                                                while (isRunning &&
                                                    playbackClock.generation() == currentGeneration &&
                                                    System.nanoTime() < deadlineNanos
                                                ) {
                                                    Thread.sleep(10L)
                                                }
                                            }
                                            lastClockGeneration = playbackClock.generation()
                                        }
                                        val clockTargetUs = playbackClock?.seekTargetUs() ?: 0L
                                        seekToInternal(codec, extractor, clockTargetUs)
                                        inputEnded = false
                                        isFirstFrameReported = false
                                        Log.i(TAG, "EOS → 回到 ${clockTargetUs}us")
                                    } else {
                                        isEnded = true
                                        isRunning = false
                                        listener.onPlaybackEnded()
                                        Log.i(TAG, "EOS → 停止")
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (exception: Throwable) {
            if (isRunning) {
                Log.e(TAG, "解码线程异常", exception)
                listener.onDecodeError("解码线程异常：${exception.message}", exception)
            }
        } finally {
            Log.i(TAG, "解码线程退出")
        }
    }

    private fun handleOutputFormatChanged(codec: MediaCodec) {
        val outputFormat = codec.outputFormat
        val codedWidth = outputFormat.getIntOrZero(MediaFormat.KEY_WIDTH)
        val codedHeight = outputFormat.getIntOrZero(MediaFormat.KEY_HEIGHT)
        val hasCrop = outputFormat.containsKey("crop-right") &&
            outputFormat.containsKey("crop-bottom")

        val displayWidth = if (hasCrop) {
            outputFormat.getIntOrZero("crop-right") -
                outputFormat.getIntOrZero("crop-left") + 1
        } else {
            codedWidth
        }
        val displayHeight = if (hasCrop) {
            outputFormat.getIntOrZero("crop-bottom") -
                outputFormat.getIntOrZero("crop-top") + 1
        } else {
            codedHeight
        }
        val stride = outputFormat.getIntOrZero("stride")
        val sliceHeight = outputFormat.getIntOrZero("slice-height")

        Log.i(
            TAG,
            "输出格式变化：显示=${displayWidth}x$displayHeight, " +
                "coded=${codedWidth}x$codedHeight, stride=$stride, sliceHeight=$sliceHeight"
        )
        listener.onOutputFormatChanged(displayWidth, displayHeight, stride, sliceHeight)
    }

    /**
     * 按 PTS 把“解码速度”压回“播放速度”。
     * 第一帧只记锚点；之后每帧等 (pts - anchorPts) - (now - anchorWall)。
     */
    private fun waitForPresentationTime(presentationTimeUs: Long) {
        if (presentationTimeUs < 0L) {
            return
        }
        // 暂停拖动时按解码速度尽快刷新，不按 PTS 墙钟节流
        if (isPaused) {
            return
        }

        // 有音频且当前段为正常速度时，音频播放头就是主时钟；变速段静音，改用墙钟
        val rate = (speedProvider?.invoke(presentationTimeUs) ?: 1f).coerceIn(0.1f, 8f)
        if (rate == 1f &&
            playbackClock != null &&
            playbackClock.isClockReady()
        ) {
            waitForAudioClock(presentationTimeUs)
            return
        }

        if (paceAnchorPtsUs < 0L) {
            paceAnchorPtsUs = presentationTimeUs
            paceAnchorWallNanos = System.nanoTime()
            return
        }

        val targetElapsedUs =
            ((presentationTimeUs - paceAnchorPtsUs) / rate).toLong()
        val actualElapsedUs = (System.nanoTime() - paceAnchorWallNanos) / 1000L
        val waitMs = (targetElapsedUs - actualElapsedUs) / 1000L
        if (waitMs > 1L) {
            sleepWhileRunning(waitMs)
        }
    }

    /**
     * 音频主时钟等待：音频播到 targetUs 才放行视频帧。
     * generation 变化说明音频已经循环/seek，立即返回，
     * 外层会在下一轮 seek 到 playbackClock.seekTargetUs()。
     */
    private fun waitForAudioClock(targetUs: Long) {
        val clock = playbackClock ?: return
        val startGeneration = clock.generation()
        val deadlineNanos = System.nanoTime() + 3_000_000_000L

        while (isRunning && !isPaused &&
            (speedProvider?.invoke(targetUs) ?: 1f) == 1f
        ) {
            if (clock.generation() != startGeneration) {
                return
            }
            val currentUs = clock.positionUs()
            if (currentUs >= targetUs) {
                return
            }
            if (System.nanoTime() >= deadlineNanos) {
                Log.w(TAG, "等待音频时钟超时，视频继续")
                return
            }
            val waitMs = ((targetUs - currentUs) / 1000L).coerceIn(1L, 10L)
            try {
                Thread.sleep(waitMs)
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun sleepWhileRunning(totalMs: Long) {
        var remainingMs = totalMs.coerceIn(0L, MAX_PACE_SLEEP_MS)
        while (remainingMs > 0L && isRunning) {
            val sliceMs = remainingMs.coerceAtMost(5L)
            try {
                Thread.sleep(sliceMs)
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            remainingMs -= sliceMs
        }
    }

    private fun seekToInternal(
        codec: MediaCodec,
        extractor: MediaExtractor,
        positionUs: Long,
    ) {
        extractor.seekTo(positionUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        scrubTargetUs = -1L
        scrubReloadPending = false
        paceAnchorPtsUs = -1L
        paceAnchorWallNanos = 0L
        needsFrameAfterSeek = true
        discardUntilUs = positionUs.coerceAtLeast(0L)
        Log.i(TAG, "seek 完成：${positionUs}us")
    }

    // ------------------------------------------------------------ 解码器选择

    /**
     * 硬解优先、软解兜底。
     * 4K AVC 在某些设备上 findDecoderForFormat 会返回软解，所以这里自己枚举。
     */
    private fun findDecoderCandidates(format: MediaFormat, mimeType: String): List<String> {
        val hardwareDecoders = mutableListOf<String>()
        val softwareDecoders = mutableListOf<String>()

        runCatching {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (codecInfo in codecList.codecInfos) {
                if (codecInfo.isEncoder) {
                    continue
                }
                val supportsMimeType = codecInfo.supportedTypes.any { supportedType ->
                    supportedType.equals(mimeType, ignoreCase = true)
                }
                if (!supportsMimeType) {
                    continue
                }
                val supportsFormat = runCatching {
                    codecInfo.getCapabilitiesForType(mimeType).isFormatSupported(format)
                }.getOrDefault(false)
                if (!supportsFormat) {
                    continue
                }

                val isHardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    codecInfo.isHardwareAccelerated
                } else {
                    !codecInfo.name.startsWith("c2.android.") &&
                        !codecInfo.name.startsWith("OMX.google.")
                }

                if (isHardware) {
                    hardwareDecoders.add(codecInfo.name)
                } else {
                    softwareDecoders.add(codecInfo.name)
                }
            }
        }

        runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findDecoderForFormat(format)
                ?.let { decoderName ->
                    if (decoderName !in hardwareDecoders && decoderName !in softwareDecoders) {
                        softwareDecoders.add(decoderName)
                    }
                }
        }

        Log.i(TAG, "候选解码器：硬解=$hardwareDecoders, 软解=$softwareDecoders")
        return (hardwareDecoders + softwareDecoders).distinct()
    }

    // ------------------------------------------------------------ 释放

    /**
     * 先让解码线程退出，再 stop/release codec，最后 extractor/afd。
     * 顺序反了会在 native 层 crash。
     */
    fun release() {
        isRunning = false
        isPaused = false

        val thread = decodeThread
        decodeThread = null
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(800L)
                if (thread.isAlive) {
                    Log.w(TAG, "解码线程未在 800ms 内退出")
                }
            } catch (exception: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        mediaCodec?.let { codec ->
            runCatching { codec.stop() }.onFailure { exception ->
                Log.w(TAG, "codec.stop 失败", exception)
            }
            runCatching { codec.release() }.onFailure { exception ->
                Log.w(TAG, "codec.release 失败", exception)
            }
        }
        mediaCodec = null

        mediaExtractor?.let { extractor ->
            runCatching { extractor.release() }.onFailure { exception ->
                Log.w(TAG, "extractor.release 失败", exception)
            }
        }
        mediaExtractor = null

        assetFileDescriptor?.let { descriptor ->
            runCatching { descriptor.close() }.onFailure { exception ->
                Log.w(TAG, "afd.close 失败", exception)
            }
        }
        assetFileDescriptor = null

        Log.i(TAG, "解码器已释放")
    }

    // ------------------------------------------------------------ 工具

    private fun readRotation(format: MediaFormat): Int {
        val formatRotation = format.getIntOrZero(MediaFormat.KEY_ROTATION)
        if (formatRotation != 0) {
            return normalizeRotation(formatRotation)
        }

        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val metadataRotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            normalizeRotation(metadataRotation)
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
}