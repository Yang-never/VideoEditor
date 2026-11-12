package com.transsion.videopreview

import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.transsion.videopreview.media.AudioInfo
import com.transsion.videopreview.media.VideoInfo
import java.util.Locale

/**
 * 预览页。
 *
 * 只负责 UI 和生命周期转发：
 * - 播放 / 暂停；
 * - 循环开 / 关；
 * - 把 URI 交给 PreviewPipeline；
 * - 显示视频信息和错误。
 *
 * 画面策略固定为“原始宽高比、完整居中、不裁剪、不拉伸”，
 * 所以界面上不再提供画幅切换。
 */
class PreviewActivity : AppCompatActivity(), PreviewPipeline.Listener {

    companion object {
        private const val TAG = "PreviewActivity"
        const val EXTRA_VIDEO_URI = "extra_video_uri"
        const val EXTRA_VIDEO_NAME = "extra_video_name"
    }

    private lateinit var surfaceView: SurfaceView
    private lateinit var infoText: TextView
    private lateinit var errorText: TextView
    private lateinit var playPauseButton: Button
    private lateinit var loopButton: Button

    private var previewPipeline: PreviewPipeline? = null
    private var videoInfo: VideoInfo? = null
    private var audioInfo: AudioInfo? = null
    private var displayName: String = ""

    /** 用户希望播放还是暂停；退后台时不会改变它 */
    private var isPlaying = true
    private var isLooping = true
    private var hasEnded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_preview)

        // 预览时保持屏幕常亮
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val uriString = intent.getStringExtra(EXTRA_VIDEO_URI)
        displayName = intent.getStringExtra(EXTRA_VIDEO_NAME).orEmpty()
        if (uriString.isNullOrEmpty()) {
            Toast.makeText(this, R.string.toast_no_uri, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        bindViews()
        setupButtons()

        val pipeline = PreviewPipeline(this, surfaceView.holder)
        pipeline.listener = this
        previewPipeline = pipeline
        pipeline.start(Uri.parse(uriString))
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.surfaceView)
        infoText = findViewById(R.id.infoText)
        errorText = findViewById(R.id.errorText)
        playPauseButton = findViewById(R.id.playPauseButton)
        loopButton = findViewById(R.id.loopButton)

        errorText.visibility = android.view.View.GONE
        infoText.text = getString(R.string.preview_preparing)
    }

    private fun setupButtons() {
        playPauseButton.setOnClickListener {
            val pipeline = previewPipeline ?: return@setOnClickListener

            if (hasEnded) {
                // 非循环模式播放结束后，播放键变成“重播”
                pipeline.restart()
                hasEnded = false
                isPlaying = true
                updatePlayPauseButton()
                return@setOnClickListener
            }

            isPlaying = !isPlaying
            if (isPlaying) {
                pipeline.resume()
            } else {
                pipeline.pause()
            }
            updatePlayPauseButton()
        }

        loopButton.setOnClickListener {
            val pipeline = previewPipeline ?: return@setOnClickListener
            isLooping = !isLooping
            pipeline.setLooping(isLooping)
            updateLoopButton()
        }

        updatePlayPauseButton()
        updateLoopButton()
    }

    private fun updatePlayPauseButton() {
        playPauseButton.setText(
            when {
                hasEnded -> R.string.btn_replay
                isPlaying -> R.string.btn_pause
                else -> R.string.btn_play
            }
        )
    }

    private fun updateLoopButton() {
        loopButton.setText(if (isLooping) R.string.btn_loop_on else R.string.btn_loop_off)
    }

    // ------------------------------------------------------------ 生命周期

    override fun onStart() {
        super.onStart()
        Log.i(TAG, "onStart")
        if (isPlaying) {
            previewPipeline?.resume()
        }
    }

    override fun onStop() {
        // 退后台停止喂帧，避免后台耗电和占用解码器；资源全部保留
        Log.i(TAG, "onStop")
        previewPipeline?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        previewPipeline?.release()
        previewPipeline = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ Pipeline 回调

    override fun onVideoInfo(info: VideoInfo) {
        runOnUiThread {
            videoInfo = info
            renderInfoText()
        }
    }

    override fun onAudioInfo(info: AudioInfo) {
        runOnUiThread {
            audioInfo = info
            renderInfoText()
        }
    }

    override fun onFirstFrameShown() {
        runOnUiThread {
            Log.i(TAG, "首帧已投递给 Surface ①")
            errorText.visibility = android.view.View.GONE
        }
    }

    override fun onPlaybackEnded() {
        runOnUiThread {
            Log.i(TAG, "播放结束")
            hasEnded = true
            isPlaying = false
            updatePlayPauseButton()
        }
    }

    override fun onPipelineError(message: String) {
        runOnUiThread {
            errorText.visibility = android.view.View.VISIBLE
            errorText.text = getString(R.string.error_prefix, message)
        }
    }

    // ------------------------------------------------------------ 信息条

    private fun renderInfoText() {
        val info = videoInfo ?: return

        val sizeText = getString(R.string.info_size, info.width, info.height)
        val rotationText = getString(R.string.info_rotation_degrees, info.rotationDegrees)
        val durationText = formatDuration(info.durationUs)
        val body = getString(
            R.string.info_format,
            info.mime,
            sizeText,
            rotationText,
            durationText,
            info.decoderName
        )

        val audioBody = audioInfo?.let { audio ->
            "\n" + getString(
                R.string.info_audio_format,
                audio.mime,
                audio.sampleRate,
                audio.channelCount
            )
        } ?: ("\n" + getString(R.string.info_audio_none))

        infoText.text = if (displayName.isEmpty()) {
            body + audioBody
        } else {
            getString(R.string.info_name_prefix, displayName) + body + audioBody
        }
    }

    private fun formatDuration(durationUs: Long): String {
        if (durationUs <= 0L) {
            return getString(R.string.info_duration_unknown)
        }
        val totalMs = durationUs / 1000L
        val seconds = totalMs / 1000L
        val millis = totalMs % 1000L
        return String.format(Locale.US, "%02d:%02d.%03d", seconds / 60, seconds % 60, millis)
    }
}