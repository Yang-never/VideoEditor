package com.videopreview

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.videopreview.sdk.core.AudioInfo
import com.videopreview.sdk.thumbnail.ThumbnailLoader
import com.videopreview.sdk.exporting.VideoExporter
import com.videopreview.sdk.core.VideoInfo
import com.videopreview.sdk.preview.PreviewPipeline
import com.videopreview.sdk.thumbnail.ThumbnailTrackView
import java.util.Locale

/**
 * 预览页。
 *
 * 负责：
 * - 80/5/15 布局：视频预览 / 留白 / 正方形缩略图轨道；
 * - 缩略图后台加载与轨道刷新；
 * - 播放 / 暂停、循环、重播；
 * - 拖动游标：先暂停，再按音频主时钟精确 seek；
 * - 播放时游标跟随 vsync，暂停时停在当前位置。
 *
 * 视频画面固定“原始宽高比、完整居中、不裁剪、不拉伸”。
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
    private lateinit var muteButton: Button
    private lateinit var exportButton: Button
    private lateinit var loopButton: Button
    private lateinit var thumbnailTrack: ThumbnailTrackView
    private var thumbnailLoader: ThumbnailLoader? = null

    private var previewPipeline: PreviewPipeline? = null
    private var videoInfo: VideoInfo? = null
    private var audioInfo: AudioInfo? = null
    private var videoUri: Uri? = null
    private var displayName: String = ""
    private var isMuted = false
    private var isExporting = false
    private var trimStartProgress = 0f
    private var trimEndProgress = 1f
    private var exportDialog: AlertDialog? = null
    private var exportProgressBar: ProgressBar? = null
    private var exportProgressText: TextView? = null
    private var lastSeekAtMs = 0L
    private var displayedProgress = 0f
    private var progressUpdatesActive = false

    private val progressUpdater = object : Runnable {
        override fun run() {
            if (!progressUpdatesActive ||
                !isPlaying ||
                !this@PreviewActivity::thumbnailTrack.isInitialized
            ) {
                return
            }
            updateProgressFromPipeline()
            // 跟随屏幕刷新率，而不是固定 100ms 轮询
            thumbnailTrack.postOnAnimation(this)
        }
    }

    /** 用户希望播放还是暂停；导入后默认暂停 */
    private var isPlaying = false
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

        val videoUri = Uri.parse(uriString)
        this.videoUri = videoUri
        thumbnailLoader = ThumbnailLoader(this, videoUri)

        val pipeline = PreviewPipeline(this, surfaceView.holder)
        pipeline.listener = this
        previewPipeline = pipeline
        pipeline.start(videoUri, autoPlay = false)
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.surfaceView)
        infoText = findViewById(R.id.infoText)
        errorText = findViewById(R.id.errorText)
        playPauseButton = findViewById(R.id.playPauseButton)
        muteButton = findViewById(R.id.muteButton)
        exportButton = findViewById(R.id.exportButton)
        loopButton = findViewById(R.id.loopButton)
        thumbnailTrack = findViewById(R.id.thumbnailTrack)
        thumbnailTrack.setOnSeekListener { progress, isFinal ->
            onSeekRequested(progress, isFinal)
        }
        thumbnailTrack.setOnTrimChangedListener { start, end, _ ->
            trimStartProgress = start
            trimEndProgress = end
        }

        errorText.visibility = View.GONE
        infoText.text = getString(R.string.preview_preparing)
    }

    private fun setupButtons() {
        playPauseButton.setOnClickListener {
            val pipeline = previewPipeline ?: return@setOnClickListener

            if (hasEnded) {
                // 非循环模式播放结束后，播放键变成“重播”
                thumbnailTrack.setProgress(0f)
                displayedProgress = 0f
                pipeline.restart()
                hasEnded = false
                isPlaying = true
                updatePlayPauseButton()
                startProgressUpdates()
                return@setOnClickListener
            }

            isPlaying = !isPlaying
            if (isPlaying) {
                pipeline.resume()
                startProgressUpdates()
            } else {
                pipeline.pause()
                updateProgressFromPipeline(snap = true)
                stopProgressUpdates()
            }
            updatePlayPauseButton()
        }

        muteButton.setOnClickListener {
            if (audioInfo == null || isExporting) {
                return@setOnClickListener
            }
            isMuted = !isMuted
            previewPipeline?.setMuted(isMuted)
            updateMuteButton()
        }

        exportButton.setOnClickListener {
            exportVideo()
        }

        loopButton.setOnClickListener {
            val pipeline = previewPipeline ?: return@setOnClickListener
            isLooping = !isLooping
            pipeline.setLooping(isLooping)
            updateLoopButton()
        }

        updatePlayPauseButton()
        updateMuteButton()
        updateExportButton()
        updateLoopButton()
    }

    private fun updateMuteButton() {
        muteButton.setText(if (isMuted) R.string.btn_unmute else R.string.btn_mute)
        muteButton.isEnabled = audioInfo != null && !isExporting
    }

    private fun updateExportButton() {
        exportButton.setText(if (isExporting) R.string.btn_exporting else R.string.btn_export)
        exportButton.isEnabled = videoInfo != null && !isExporting
    }

    private fun exportVideo() {
        if (isExporting) {
            return
        }
        val uri = videoUri ?: return
        if (isPlaying) {
            isPlaying = false
            previewPipeline?.pause()
            stopProgressUpdates()
            updatePlayPauseButton()
        }

        isExporting = true
        updateExportButton()
        updateMuteButton()
        showExportDialog()

        Thread({
            val result = runCatching {
                val durationUs = videoInfo?.durationUs ?: 0L
                val trimStartUs = (durationUs * trimStartProgress).toLong()
                val trimEndUs = (durationUs * trimEndProgress).toLong()
                VideoExporter(applicationContext).export(
                    sourceUri = uri,
                    muteAudio = isMuted,
                    trimStartUs = trimStartUs,
                    trimEndUs = trimEndUs,
                    onProgress = { percent ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                updateExportProgress(percent)
                            }
                        }
                    }
                )
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                dismissExportDialog()
                isExporting = false
                updateExportButton()
                updateMuteButton()
                result.onSuccess { exportResult ->
                    Toast.makeText(
                        this,
                        getString(R.string.toast_export_success, exportResult.displayPath),
                        Toast.LENGTH_LONG
                    ).show()
                }.onFailure { throwable ->
                    Toast.makeText(
                        this,
                        getString(
                            R.string.toast_export_failed,
                            throwable.message ?: throwable.javaClass.simpleName
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }, "VideoExport").start()
    }

    private fun showExportDialog() {
        if (exportDialog != null) {
            return
        }
        val content = LayoutInflater.from(this)
            .inflate(R.layout.dialog_export_progress, null)
        exportProgressBar = content.findViewById(R.id.exportProgressBar)
        exportProgressText = content.findViewById(R.id.exportProgressText)
        exportProgressBar?.progress = 0
        exportProgressText?.text = getString(R.string.export_progress_preparing)
        exportDialog = AlertDialog.Builder(this)
            .setTitle(R.string.export_progress_title)
            .setView(content)
            .setCancelable(false)
            .show()
    }

    private fun updateExportProgress(percent: Int) {
        val safePercent = percent.coerceIn(0, 100)
        exportProgressBar?.progress = safePercent
        exportProgressText?.text =
            getString(R.string.export_progress_percent, safePercent)
    }

    private fun dismissExportDialog() {
        exportDialog?.dismiss()
        exportDialog = null
        exportProgressBar = null
        exportProgressText = null
    }

    /**
     * 拖动/轻点游标：
     * 1. 正在播放就先暂停；
     * 2. 再按音频主时钟 seek；
     * 3. 拖动中按约 60fps 节流，持续刷新预览；松手一定执行最后一次 seek。
     */
    private fun onSeekRequested(progress: Float, isFinal: Boolean) {
        val info = videoInfo ?: return
        val pipeline = previewPipeline ?: return
        val safeProgress = progress.coerceIn(0f, 1f)
        val targetUs = (info.durationUs * safeProgress).toLong()

        if (hasEnded) {
            // 已经停在结尾时，先重新拉起管线，再暂停到目标帧
            pipeline.restart()
            pipeline.pause()
            hasEnded = false
            isPlaying = false
            updatePlayPauseButton()
        }

        if (isPlaying) {
            isPlaying = false
            pipeline.pause()
            stopProgressUpdates()
            updatePlayPauseButton()
        }

        val now = SystemClock.elapsedRealtime()
        if (isFinal) {
            lastSeekAtMs = now
            pipeline.seekTo(targetUs)
            displayedProgress = safeProgress
        } else if (now - lastSeekAtMs >= 16L) {
            // 拖动中只刷视频，不 seek 音频；避免每次 flush 造成跳帧
            lastSeekAtMs = now
            pipeline.scrubTo(targetUs)
        }
        if (isFinal) {
            thumbnailTrack.setProgress(safeProgress)
        }
    }

    private fun updateProgressFromPipeline(snap: Boolean = false) {
        if (!this::thumbnailTrack.isInitialized) {
            return
        }
        val info = videoInfo ?: return
        val pipeline = previewPipeline ?: return
        if (info.durationUs <= 0L) {
            return
        }
        val positionUs = pipeline.currentPositionUs().coerceIn(0L, info.durationUs)
        val target = positionUs.toFloat() / info.durationUs.toFloat()
        if (snap) {
            displayedProgress = target
        } else {
            val delta = target - displayedProgress
            displayedProgress = if (delta < -0.05f || delta > 0.2f) {
                target
            } else {
                displayedProgress + delta * 0.35f
            }
        }
        thumbnailTrack.setProgress(displayedProgress.coerceIn(0f, 1f))
    }

    private fun startProgressUpdates() {
        if (!this::thumbnailTrack.isInitialized) {
            return
        }
        progressUpdatesActive = true
        thumbnailTrack.removeCallbacks(progressUpdater)
        thumbnailTrack.postOnAnimation(progressUpdater)
    }

    private fun stopProgressUpdates() {
        progressUpdatesActive = false
        if (this::thumbnailTrack.isInitialized) {
            thumbnailTrack.removeCallbacks(progressUpdater)
        }
    }

    private fun loadThumbnails() {
        val info = videoInfo ?: return
        val loader = thumbnailLoader ?: return
        if (info.durationUs <= 0L) {
            return
        }

        val trackWidth = thumbnailTrack.width
        val trackHeight = thumbnailTrack.height
        if (trackWidth <= 0 || trackHeight <= 0) {
            thumbnailTrack.post { loadThumbnails() }
            return
        }

        loader.load(
            durationUs = info.durationUs,
            contentWidth = info.displayWidth,
            contentHeight = info.displayHeight,
            trackWidth = trackWidth,
            trackHeight = trackHeight,
        ) { bitmaps ->
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    bitmaps.forEach { bitmap ->
                        if (!bitmap.isRecycled) {
                            bitmap.recycle()
                        }
                    }
                } else {
                    thumbnailTrack.setThumbnails(bitmaps)
                }
            }
        }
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
            startProgressUpdates()
        }
        previewPipeline?.redrawPreview()
    }

    override fun onStop() {
        // 退后台停止喂帧，避免后台耗电和占用解码器；资源全部保留
        Log.i(TAG, "onStop")
        stopProgressUpdates()
        previewPipeline?.pause()
        super.onStop()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        stopProgressUpdates()
        dismissExportDialog()
        thumbnailLoader?.release()
        thumbnailLoader = null
        if (this::thumbnailTrack.isInitialized) {
            thumbnailTrack.release()
        }
        previewPipeline?.release()
        previewPipeline = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ Pipeline 回调

    override fun onVideoInfo(info: VideoInfo) {
        runOnUiThread {
            videoInfo = info
            thumbnailTrack.setDurationUs(info.durationUs)
            thumbnailTrack.setThumbnails(emptyList())
            thumbnailTrack.setProgress(0f)
            thumbnailTrack.setSelection(0f, 1f)
            trimStartProgress = 0f
            trimEndProgress = 1f
            displayedProgress = 0f
            updateExportButton()
            renderInfoText()
            thumbnailTrack.post { loadThumbnails() }
        }
    }

    override fun onAudioInfo(info: AudioInfo) {
        runOnUiThread {
            audioInfo = info
            previewPipeline?.setMuted(isMuted)
            updateMuteButton()
            renderInfoText()
        }
    }

    override fun onFirstFrameShown() {
        runOnUiThread {
            Log.i(TAG, "首帧已投递给 Surface ①")
            errorText.visibility = View.GONE
        }
    }

    override fun onPlaybackEnded() {
        runOnUiThread {
            Log.i(TAG, "播放结束")
            hasEnded = true
            isPlaying = false
            stopProgressUpdates()
            thumbnailTrack.setProgress(1f)
            displayedProgress = 1f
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