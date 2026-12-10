package com.videopreview.sdk.preview

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.videopreview.sdk.preview.EglCore
import com.videopreview.sdk.preview.TextureRenderer
import com.videopreview.sdk.core.AudioInfo
import com.videopreview.sdk.preview.AudioPlayer
import com.videopreview.sdk.preview.VideoDecoder
import com.videopreview.sdk.core.VideoInfo

/**
 * 把 EGL、渲染器、音视频解码器和 SurfaceView 生命周期串成一条预览管线。
 *
 * 线程：
 * - 主线程：UI、按钮、SurfaceHolder 回调（只记录状态 + post）；
 * - 渲染线程：所有 EGL/GL 调用、SurfaceTexture 消费、资源释放；
 * - 视频解码线程：MediaExtractor/MediaCodec 的 dequeue/queue 循环；
 * - 音频解码线程：音频 dequeue/queue + AudioTrack.write；
 * - 缩略图线程：由 ThumbnailLoader 管理，只负责取帧，不参与播放。
 *
 * 显示策略：
 * 视频始终按原始宽高比完整、居中显示，不裁剪、不拉伸。
 */
class PreviewPipeline(
    context: Context,
    private val holder: SurfaceHolder,
) : SurfaceHolder.Callback, SurfaceTexture.OnFrameAvailableListener {

    interface Listener {
        fun onVideoInfo(info: VideoInfo)
        fun onAudioInfo(info: AudioInfo)
        fun onFirstFrameShown()
        fun onPlaybackEnded()
        fun onPipelineError(message: String)
    }

    companion object {
        private const val TAG = "PreviewPipeline"
    }

    var listener: Listener? = null

    private val appContext: Context = context.applicationContext

    private val renderThread = HandlerThread("VideoPreviewRender").also { thread ->
        thread.start()
    }
    private val renderHandler = Handler(renderThread.looper)

    private var eglCore: EglCore? = null
    private var textureRenderer: TextureRenderer? = null
    private var windowEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    @Volatile
    private var windowSurface: Surface? = null

    @Volatile
    private var videoDecoder: VideoDecoder? = null

    @Volatile
    private var audioPlayer: AudioPlayer? = null

    @Volatile
    private var isReleased = false

    @Volatile
    private var isLooping = true
    private var transformMatrix: FloatArray? = null
    private var postTransformMatrix: FloatArray? = null
    private val applyPostTransform = Runnable {
        textureRenderer?.setPostTransform(postTransformMatrix)
        val surface = windowEglSurface
        if (surface != null && surface != EGL14.EGL_NO_SURFACE) {
            runCatching { textureRenderer?.redrawLastFrame(surface) }
        }
    }
    private val applyTransform = Runnable {
        textureRenderer?.setTransform(transformMatrix)
        // 暂停时没有新解码帧，必须主动重绘，否则旋转/镜像/裁剪不会立即生效。
        val surface = windowEglSurface
        if (surface != null && surface != android.opengl.EGL14.EGL_NO_SURFACE) {
            runCatching { textureRenderer?.redrawLastFrame(surface) }
        }
    }

    private var firstFrameNotified = false

    init {
        holder.addCallback(this)
    }

    // ------------------------------------------------------------ 对外 API

    /**
     * 启动管线。
     *
     * @param autoPlay false 时音频不播放、视频只解第一帧，用于导入后默认暂停。
     */
    fun start(uri: Uri, autoPlay: Boolean = true) {
        renderHandler.post { startInternal(uri, autoPlay) }
    }

    fun pause() {
        audioPlayer?.pause()
        videoDecoder?.pause()
    }

    fun resume() {
        audioPlayer?.resume()
        videoDecoder?.resume()
    }

    fun setMuted(muted: Boolean) {
        audioPlayer?.setMuted(muted)
    }

    fun setRotation(degrees: Int, scale: Float = 1f) {
        renderHandler.post {
            textureRenderer?.setRotation(degrees, scale)
            val surface = windowEglSurface
            if (surface != EGL14.EGL_NO_SURFACE) {
                runCatching { textureRenderer?.redrawLastFrame(surface) }
            }
        }
    }

    fun setTransform(matrix: FloatArray?) {
        // 手势高频回调只保留最新一帧，避免 RenderHandler 队列堆积。
        transformMatrix = matrix?.copyOf()
        renderHandler.removeCallbacks(applyTransform)
        renderHandler.post(applyTransform)
    }

    /** 预览后置 NDC 变换（镜像透视）；同样只保留最新一帧。 */
    fun setPostTransform(matrix: FloatArray?) {
        postTransformMatrix = matrix?.copyOf()
        renderHandler.removeCallbacks(applyPostTransform)
        renderHandler.post(applyPostTransform)
    }

    fun seekTo(positionUs: Long) {
        val audio = audioPlayer
        if (audio != null) {
            // 音频是主时钟：先让音频 seek，视频在解码线程跟随 generation 到同一目标
            audio.seekTo(positionUs)
        } else {
            videoDecoder?.seekTo(positionUs)
        }
    }

    /** 拖动中的实时预览：只让视频连续解码，不 seek 音频。 */
    fun scrubTo(positionUs: Long) {
        videoDecoder?.scrubTo(positionUs)
    }

    /** 当前播放位置，微秒；缩略图轨道游标使用。 */
    fun currentPositionUs(): Long {
        val audio = audioPlayer
        if (audio != null) {
            return audio.positionUs()
        }
        return videoDecoder?.currentPositionUs ?: 0L
    }

    /** 非循环模式播放结束后，从 0 秒重新开始。 */
    fun restart() {
        audioPlayer?.restart()
        videoDecoder?.restart()
    }

    fun setLooping(enabled: Boolean) {
        isLooping = enabled
        audioPlayer?.isLooping = enabled
        videoDecoder?.isLooping = enabled
        Log.i(TAG, "循环播放：$enabled")
    }

    /**
     * 释放顺序：
     * 停解码器（生产者）→ 切回 pbuffer → 释放渲染器/SurfaceTexture
     * → 销毁窗口面 → 销毁 EGL → 退出渲染线程。
     */
    fun release() {
        if (isReleased) {
            return
        }
        isReleased = true
        holder.removeCallback(this)

        renderHandler.post {
            audioPlayer?.release()
            audioPlayer = null

            videoDecoder?.release()
            videoDecoder = null

            val core = eglCore
            runCatching { core?.makeCurrentOffscreen() }

            textureRenderer?.release()
            textureRenderer = null

            core?.releaseSurface(windowEglSurface)
            windowEglSurface = EGL14.EGL_NO_SURFACE
            windowSurface = null

            core?.release()
            eglCore = null

            Log.i(TAG, "预览管线已释放")
            renderHandler.removeCallbacksAndMessages(null)
            renderThread.quitSafely()
        }
    }

    // ------------------------------------------------------------ 启动

    private fun startInternal(uri: Uri, autoPlay: Boolean) {
        if (isReleased) {
            return
        }

        try {
            val core = EglCore()
            core.makeCurrentOffscreen()
            eglCore = core

            val renderer = TextureRenderer(core, fillViewport = true, rotateGeometry = true)
            renderer.setTransform(transformMatrix)
            renderer.setPostTransform(postTransformMatrix)
            renderer.surfaceTexture?.setOnFrameAvailableListener(this, renderHandler)
            textureRenderer = renderer

            // 音频先启动：视频后面以 AudioTrack 播放头为主时钟
            var playbackClock: AudioPlayer? = null
            val audio = AudioPlayer(appContext, uri, audioListener)
            try {
                val audioInfo = audio.prepare()
                if (audioInfo != null) {
                    audio.isLooping = isLooping
                    audio.start(startPaused = !autoPlay)
                    audioPlayer = audio
                    playbackClock = audio
                } else {
                    audio.release()
                }
            } catch (exception: Throwable) {
                Log.e(TAG, "音频初始化失败，回退静音预览", exception)
                audio.release()
                listener?.onPipelineError("音频初始化失败：${exception.message}")
            }

            val decoder = VideoDecoder(
                appContext,
                uri,
                renderer.inputSurface ?: error("Surface ① 未创建"),
                decoderListener,
                playbackClock
            )
            videoDecoder = decoder

            val info = decoder.prepare()
            renderer.setVideoSize(info.width, info.height)
            renderer.setRotation(info.rotationDegrees)
            decoder.isLooping = isLooping
            decoder.start(startPaused = !autoPlay)

            // Surface ② 可能比 start 先到，这里补建窗口面
            attachWindowSurface()

            Log.i(TAG, "预览启动完成")
        } catch (exception: Throwable) {
            Log.e(TAG, "启动预览失败", exception)
            audioPlayer?.release()
            audioPlayer = null
            videoDecoder?.release()
            videoDecoder = null

            runCatching { eglCore?.makeCurrentOffscreen() }
            textureRenderer?.release()
            textureRenderer = null
            eglCore?.release()
            eglCore = null

            listener?.onPipelineError("启动预览失败：${exception.message}")
        }
    }

    private val audioListener = object : AudioPlayer.Listener {
        override fun onAudioInfo(info: AudioInfo) {
            listener?.onAudioInfo(info)
        }

        override fun onAudioError(message: String, cause: Throwable?) {
            Log.e(TAG, message, cause)
            listener?.onPipelineError(message)
        }

        override fun onAudioEnded() {
            Log.i(TAG, "音频播放结束")
        }
    }

    private val decoderListener = object : VideoDecoder.Listener {
        override fun onVideoInfo(info: VideoInfo) {
            listener?.onVideoInfo(info)
        }

        override fun onOutputFormatChanged(
            width: Int,
            height: Int,
            stride: Int,
            sliceHeight: Int,
        ) {
            renderHandler.post {
                if (isReleased) {
                    return@post
                }
                textureRenderer?.setVideoSize(width, height)
            }
        }

        override fun onFirstFrameShown() {
            if (firstFrameNotified) {
                return
            }
            firstFrameNotified = true
            listener?.onFirstFrameShown()
        }

        override fun onPlaybackEnded() {
            audioPlayer?.pause()
            listener?.onPlaybackEnded()
        }

        override fun onDecodeError(message: String, cause: Throwable?) {
            Log.e(TAG, message, cause)
            listener?.onPipelineError(message)
        }
    }

    // ------------------------------------------------------------ SurfaceView 生命周期

    /** App 回到前台后重画最后一帧，恢复 SurfaceView 被系统清空的画面。 */
    fun redrawPreview() {
        renderHandler.post {
            if (isReleased) {
                return@post
            }
            val surface = windowSurface
            val eglSurface = windowEglSurface
            if (surface == null ||
                !surface.isValid ||
                eglSurface == EGL14.EGL_NO_SURFACE
            ) {
                return@post
            }
            runCatching {
                textureRenderer?.redrawLastFrame(eglSurface)
            }.onFailure {
                Log.w(TAG, "重画最后一帧失败", it)
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        windowSurface = holder.surface
        renderHandler.post {
            if (!isReleased) {
                attachWindowSurface()
            }
        }
    }

    override fun surfaceChanged(
        holder: SurfaceHolder,
        format: Int,
        width: Int,
        height: Int,
    ) {
        renderHandler.post {
            if (isReleased) {
                return@post
            }
            if (windowEglSurface == EGL14.EGL_NO_SURFACE) {
                attachWindowSurface()
                return@post
            }
            // 真正的视口在 drawFrame 里按当前 Surface 尺寸和视频比例计算
            Log.i(TAG, "surfaceChanged：${width}x$height")
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // 先摘引用，避免后续 onFrameAvailable 往已死的窗口面画
        windowSurface = null
        renderHandler.post {
            val core = eglCore ?: return@post
            runCatching { core.makeCurrentOffscreen() }
            core.releaseSurface(windowEglSurface)
            windowEglSurface = EGL14.EGL_NO_SURFACE
            Log.i(TAG, "窗口面已销毁，切回 pbuffer")
        }
    }

    private fun attachWindowSurface() {
        val core = eglCore ?: return
        val surface = windowSurface ?: return
        if (!surface.isValid) {
            return
        }
        if (windowEglSurface != EGL14.EGL_NO_SURFACE) {
            return
        }

        try {
            val eglSurface = core.createWindowSurface(surface)
            windowEglSurface = eglSurface
            core.makeCurrent(eglSurface)

            val width = core.querySurfaceWidth(eglSurface)
            val height = core.querySurfaceHeight(eglSurface)
            Log.i(TAG, "窗口 EGLSurface 就绪：${width}x$height")

            // Surface 重建后先重画最后一帧，避免后台回来时 SurfaceView 缓冲为空
            textureRenderer?.redrawLastFrame(eglSurface)
        } catch (exception: Throwable) {
            Log.e(TAG, "创建窗口 EGLSurface 失败", exception)
            listener?.onPipelineError("创建窗口 EGLSurface 失败：${exception.message}")
        }
    }

    // ------------------------------------------------------------ 每帧

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture?) {
        if (isReleased) {
            return
        }
        val renderer = textureRenderer ?: return
        val surface = windowSurface

        try {
            val eglSurface = windowEglSurface
            if (eglSurface != EGL14.EGL_NO_SURFACE &&
                surface != null &&
                surface.isValid
            ) {
                renderer.drawFrame(eglSurface)
            } else {
                renderer.consumeFrameOffscreen()
            }
        } catch (exception: Throwable) {
            // 窗口销毁瞬间的 EGL_BAD_SURFACE 属于正常竞态，下一帧会恢复
            Log.w(TAG, "渲染帧失败", exception)
        }
    }
}