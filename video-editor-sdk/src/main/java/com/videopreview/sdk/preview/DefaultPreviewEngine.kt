package com.videopreview.sdk.preview

import android.content.Context
import android.view.SurfaceHolder
import com.videopreview.sdk.core.AudioInfo
import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimelineState
import com.videopreview.sdk.core.VideoInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 默认预览引擎：把现有 PreviewPipeline 适配成 SDK 的 PreviewEngine。
 *
 * PreviewPipeline 仍负责 Surface/EGL/解码时序；
 * 适配器只做三件事：
 * 1. 把 VideoInfo/AudioInfo 合并成 MediaMetadata
 * 2. 把回调事件转成 PreviewEvent
 * 3. 把 SDK 命令转成 PreviewPipeline 调用
 */
class DefaultPreviewEngine(
    private val context: Context,
    private val holder: SurfaceHolder,
) : PreviewEngine {

    val id: String = "default-preview"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableEvents = MutableSharedFlow<PreviewEvent>(
        replay = 1,
        extraBufferCapacity = 32,
    )
    override val events: SharedFlow<PreviewEvent> = mutableEvents.asSharedFlow()

    private val pipeline = PreviewPipeline(context, holder)
    private var currentSource: MediaSource? = null
    private var videoInfo: VideoInfo? = null
    private var audioInfo: AudioInfo? = null
    private var positionJob: Job? = null

    init {
        pipeline.listener = object : PreviewPipeline.Listener {
            override fun onVideoInfo(info: VideoInfo) {
                videoInfo = info
                emitMetadata()
            }

            override fun onAudioInfo(info: AudioInfo) {
                audioInfo = info
                emitMetadata()
            }

            override fun onFirstFrameShown() {
                currentSource?.let { mutableEvents.tryEmit(PreviewEvent.FirstFrame(it)) }
            }

            override fun onPlaybackEnded() {
                currentSource?.let { mutableEvents.tryEmit(PreviewEvent.Ended(it)) }
            }

            override fun onPipelineError(message: String) {
                mutableEvents.tryEmit(PreviewEvent.Error(message))
            }

            override fun onHdrPreviewMode(enabled: Boolean, reason: String) {
                mutableEvents.tryEmit(PreviewEvent.HdrPreviewMode(enabled, reason))
            }
        }
    }

    override fun attach(source: MediaSource) {
        currentSource = source
        pipeline.start(source.uri, autoPlay = false)
        positionJob?.cancel()
        positionJob = scope.launch {
            while (isActive) {
                mutableEvents.tryEmit(PreviewEvent.Position(pipeline.currentPositionUs()))
                delay(16L)
            }
        }
    }

    override fun play() {
        pipeline.resume()
    }

    override fun pause() {
        pipeline.pause()
    }

    override fun seekTo(positionUs: Long) {
        pipeline.seekTo(positionUs)
    }

    override fun scrubTo(positionUs: Long) {
        pipeline.scrubTo(positionUs)
    }

    override fun setMuted(muted: Boolean) {
        pipeline.setMuted(muted)
    }

    override fun setLooping(enabled: Boolean) {
        pipeline.setLooping(enabled)
    }

    override fun setTimeline(timeline: TimelineState) {
        pipeline.setTimeline(timeline)
    }

    override fun release() {
        positionJob?.cancel()
        positionJob = null
        pipeline.release()
        scope.cancel()
    }

    private fun emitMetadata() {
        val video = videoInfo ?: return
        val audio = audioInfo
        mutableEvents.tryEmit(
            PreviewEvent.MetadataReady(
                MediaMetadata(
                    durationUs = video.durationUs,
                    width = video.width,
                    height = video.height,
                    rotationDegrees = video.rotationDegrees,
                    videoMime = video.mime,
                    videoDecoderName = video.decoderName,
                    hasAudio = audio != null,
                    audioMime = audio?.mime.orEmpty(),
                    sampleRate = audio?.sampleRate ?: 0,
                    channelCount = audio?.channelCount ?: 0,
                    audioDecoderName = audio?.decoderName.orEmpty(),
                    hdr = video.hdr,
                )
            )
        )
    }
}