package com.videopreview

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.videopreview.sdk.core.EditorState
import com.videopreview.sdk.core.ExportState
import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.PreviewHdrState
import com.videopreview.sdk.core.TimeRange
import com.videopreview.sdk.core.TimelineMapper
import com.videopreview.sdk.editor.VideoEditor
import com.videopreview.sdk.exporting.DefaultExportEngine
import com.videopreview.sdk.preview.DefaultPreviewEngine
import com.videopreview.sdk.preview.VideoPreviewView
import com.videopreview.sdk.thumbnail.DefaultThumbnailEngine
import com.videopreview.sdk.thumbnail.ThumbnailRequest
import com.videopreview.ui.SlowMotionBar
import com.videopreview.ui.ThumbnailTrackView
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * SDK 宿主页。
 *
 * 这个 Activity 不再直接持有 PreviewPipeline / VideoDecoder / AudioPlayer：
 * - 所有播放/拖动/静音/导出命令都通过 VideoEditor 的同步命令方法进入
 * - 所有 UI 从 EditorState 派生
 * - VideoEditor 同步更新 EditorState 并直接调用默认引擎
 */
class PreviewActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "PreviewActivity"
        const val EXTRA_VIDEO_URI = "extra_video_uri"
        const val EXTRA_VIDEO_NAME = "extra_video_name"
        /** 自动化自检：加载完成后自动导出一次。 */
        const val EXTRA_AUTO_EXPORT = "extra_auto_export"
    }

    private lateinit var surfaceView: VideoPreviewView
    private lateinit var infoText: TextView
    private lateinit var errorText: TextView
    private lateinit var playPauseButton: Button
    private lateinit var muteButton: Button
    private lateinit var exportButton: Button
    private lateinit var loopButton: Button
    private lateinit var speedButton: Button
    private lateinit var fpsButton: Button
    private lateinit var thumbnailTrack: ThumbnailTrackView
    private lateinit var slowMotionBar: SlowMotionBar

    private var outputDurationUs: Long = 0L
    private var slowStartProgress = 0.35f
    private var slowEndProgress = 0.65f

    private var editor: VideoEditor? = null
    private var displayName: String = ""
    private var currentSource: MediaSource? = null
    private var currentMetadata: MediaMetadata? = null
    private var thumbnailJob: Job? = null
    private var displayedProgress = 0f
    private var exportDialog: AlertDialog? = null
    private var exportProgressBar: ProgressBar? = null
    private var exportProgressText: TextView? = null
    private var previewHdrState = PreviewHdrState()
    private var autoExportTriggered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_preview)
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

        val uri = Uri.parse(uriString)
        val source = MediaSource(uri, displayName)
        currentSource = source

        val editor = VideoEditor(
            previewEngine = DefaultPreviewEngine(this, surfaceView.holder),
            exportEngine = DefaultExportEngine(applicationContext),
            thumbnailEngine = DefaultThumbnailEngine(applicationContext),
        )
        this.editor = editor

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                editor.state.collect { state ->
                    renderState(state)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                editor.messages.collect { message ->
                    Toast.makeText(this@PreviewActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        }

        editor.attach(source)
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.surfaceView)
        infoText = findViewById(R.id.infoText)
        errorText = findViewById(R.id.errorText)
        playPauseButton = findViewById(R.id.playPauseButton)
        muteButton = findViewById(R.id.muteButton)
        exportButton = findViewById(R.id.exportButton)
        loopButton = findViewById(R.id.loopButton)
        speedButton = findViewById(R.id.speedButton)
        fpsButton = findViewById(R.id.fpsButton)
        thumbnailTrack = findViewById(R.id.thumbnailTrack)
        slowMotionBar = findViewById(R.id.slowMotionBar)

        thumbnailTrack.setOnSeekListener { progress, isFinal ->
            dispatchSeek(progress, isFinal)
        }
        thumbnailTrack.setOnTrimChangedListener { start, end, _ ->
            if (outputDurationUs <= 0L) {
                return@setOnTrimChangedListener
            }
            editor?.setTrim(
                TimeRange.fromProgress(start, end, outputDurationUs)
            )
        }
        slowMotionBar.onRangeChanged = { start, end, _ ->
            slowStartProgress = start
            slowEndProgress = end
        }

        errorText.visibility = View.GONE
        infoText.text = getString(R.string.preview_preparing)
    }

    private fun setupButtons() {
        playPauseButton.setOnClickListener {
            editor?.togglePlay()
        }
        muteButton.setOnClickListener {
            editor?.toggleMute()
        }
        loopButton.setOnClickListener {
            editor?.toggleLooping()
        }
        speedButton.setOnClickListener {
            showSlowSpeedMenu()
        }
        speedButton.setOnLongClickListener {
            editor?.clearSpeedSegments()
            true
        }
        fpsButton.setOnClickListener {
            showFpsMenu()
        }
        fpsButton.setOnLongClickListener {
            showBitrateMenu()
            true
        }
        exportButton.setOnClickListener {
            editor?.export()
        }
        playPauseButton.setText(R.string.btn_play)
        muteButton.setText(R.string.btn_mute)
        exportButton.setText(R.string.btn_export)
        loopButton.setText(R.string.btn_loop_on)
        speedButton.setText(R.string.btn_slow_motion)
        muteButton.isEnabled = false
        exportButton.isEnabled = false
    }

    private fun dispatchSeek(progress: Float, isFinal: Boolean) {
        val duration = outputDurationUs
        if (duration <= 0L) {
            return
        }
        val targetUs = (duration * progress.coerceIn(0f, 1f)).toLong()
        editor?.seekTo(targetUs, isFinal)
        if (isFinal) {
            thumbnailTrack.setProgress(progress)
        }
    }

    private fun showSlowSpeedMenu() {
        val state = editor?.state?.value ?: return
        if (state.outputDurationUs <= 0L) {
            return
        }
        val startOut = (state.outputDurationUs * slowStartProgress).toLong()
        val endOut = (state.outputDurationUs * slowEndProgress).toLong()
        val sourceStart = TimelineMapper.outputToSourceUs(startOut, state.timeline.segments)
        val sourceEnd = TimelineMapper.outputToSourceUs(endOut, state.timeline.segments)

        val options = listOf(
            Triple(0.5f, 0.5f, "1/2"),
            Triple(1f / 3f, 1f / 3f, "1/3"),
            Triple(0.25f, 0.25f, "1/4"),
            Triple(0.2f, 0.2f, "1/5"),
            Triple(1f, 1f / 3f, "渐慢 1→1/3"),
        )
        val popup = PopupMenu(this, speedButton)
        options.forEachIndexed { index, (_, _, label) ->
            popup.menu.add(0, index, index, "慢动作 $label")
        }
        popup.setOnMenuItemClickListener { item ->
            val (startSpeed, endSpeed, _) = options[item.itemId]
            editor?.addSpeedSegment(sourceStart, sourceEnd, startSpeed, endSpeed)
            true
        }
        popup.show()
    }

    private fun showFpsMenu() {
        val popup = PopupMenu(this, fpsButton)
        listOf(24, 30, 60).forEachIndexed { index, fps ->
            popup.menu.add(0, index, index, "${fps}fps")
        }
        popup.setOnMenuItemClickListener { item ->
            editor?.setTargetFps(listOf(24, 30, 60)[item.itemId])
            true
        }
        popup.show()
    }

    private fun showBitrateMenu() {
        val values = listOf(8_000_000, 12_000_000, 20_000_000, 40_000_000)
        val popup = PopupMenu(this, fpsButton)
        values.forEachIndexed { index, bitrate ->
            popup.menu.add(0, index, index, "${bitrate / 1_000_000}Mbps")
        }
        popup.setOnMenuItemClickListener { item ->
            editor?.setBitrate(values[item.itemId])
            true
        }
        popup.show()
    }

    private fun renderState(state: EditorState) {
        val metadata = state.metadata
        if (metadata != null && metadata != currentMetadata) {
            currentMetadata = metadata
            displayedProgress = 0f
            outputDurationUs = state.outputDurationUs.takeIf { it > 0L } ?: metadata.durationUs
            thumbnailTrack.setDurationUs(outputDurationUs)
            thumbnailTrack.setSelection(0f, 1f)
            thumbnailTrack.setProgress(0f)
            slowMotionBar.setRange(slowStartProgress, slowEndProgress)
            renderInfoText(metadata)
            errorText.visibility = View.GONE
            thumbnailTrack.post { loadThumbnails(metadata) }
        }
        if (state.outputDurationUs > 0L && state.outputDurationUs != outputDurationUs) {
            outputDurationUs = state.outputDurationUs
            thumbnailTrack.setDurationUs(outputDurationUs)
            metadata?.let { renderInfoText(it) }
        }
        if (metadata != null && state.previewHdr != previewHdrState) {
            previewHdrState = state.previewHdr
            renderInfoText(metadata)
        }
        if (metadata != null &&
            intent.getBooleanExtra(EXTRA_AUTO_EXPORT, false) &&
            !autoExportTriggered
        ) {
            autoExportTriggered = true
            thumbnailTrack.postDelayed({ editor?.export() }, 1500L)
        }

        val duration = outputDurationUs
        val target = if (duration > 0L) {
            state.playback.positionUs.toFloat() / duration.toFloat()
        } else {
            0f
        }
        val delta = target - displayedProgress
        displayedProgress = when {
            !state.playback.isPlaying -> target
            abs(delta) > 0.2f -> target
            else -> displayedProgress + delta * 0.35f
        }
        thumbnailTrack.setProgress(displayedProgress.coerceIn(0f, 1f))

        playPauseButton.setText(
            when {
                state.playback.isEnded -> R.string.btn_replay
                state.playback.isPlaying -> R.string.btn_pause
                else -> R.string.btn_play
            }
        )
        muteButton.setText(
            if (state.playback.isMuted) R.string.btn_unmute else R.string.btn_mute
        )
        muteButton.isEnabled = metadata?.hasAudio == true && !state.isBusyExporting
        loopButton.setText(
            if (state.playback.isLooping) R.string.btn_loop_on else R.string.btn_loop_off
        )
        speedButton.text = getString(
            R.string.btn_slow_motion_segments,
            state.timeline.segments.size
        )
        fpsButton.text = getString(R.string.btn_fps_prefix, state.timeline.targetFps)
        exportButton.isEnabled = metadata != null && !state.isBusyExporting
        exportButton.setText(
            if (state.isBusyExporting) R.string.btn_exporting else R.string.btn_export
        )

        if (state.error != null) {
            errorText.visibility = View.VISIBLE
            errorText.text = getString(R.string.error_prefix, state.error)
        } else {
            errorText.visibility = View.GONE
        }

        renderExportState(state.export)
    }

    private fun renderExportState(export: ExportState) {
        when (export) {
            ExportState.Idle -> dismissExportDialog()
            ExportState.Preparing -> {
                showExportDialog()
                exportProgressBar?.progress = 0
                exportProgressText?.text = getString(R.string.export_progress_preparing)
            }

            is ExportState.Running -> {
                showExportDialog()
                val percent = export.percent.coerceIn(0, 100)
                exportProgressBar?.progress = percent
                exportProgressText?.text =
                    getString(R.string.export_progress_percent, percent)
            }

            is ExportState.Success -> dismissExportDialog()
            is ExportState.Failed -> dismissExportDialog()
        }
    }

    private fun showExportDialog() {
        if (exportDialog != null) {
            return
        }
        val content = LayoutInflater.from(this)
            .inflate(R.layout.dialog_export_progress, null)
        exportProgressBar = content.findViewById(R.id.exportProgressBar)
        exportProgressText = content.findViewById(R.id.exportProgressText)
        exportDialog = AlertDialog.Builder(this)
            .setTitle(R.string.export_progress_title)
            .setView(content)
            .setCancelable(false)
            .show()
    }

    private fun dismissExportDialog() {
        exportDialog?.dismiss()
        exportDialog = null
        exportProgressBar = null
        exportProgressText = null
    }

    private fun loadThumbnails(metadata: MediaMetadata) {
        val source = currentSource ?: return
        val editor = editor ?: return
        val trackWidth = thumbnailTrack.width
        val trackHeight = thumbnailTrack.height
        if (metadata.durationUs <= 0L) {
            return
        }
        if (trackWidth <= 0 || trackHeight <= 0) {
            thumbnailTrack.post { loadThumbnails(metadata) }
            return
        }
        thumbnailJob?.cancel()
        editor.cancelThumbnails()
        thumbnailJob = lifecycleScope.launch {
            val frames = runCatching {
                editor.loadThumbnails(
                    ThumbnailRequest(
                        source = source,
                        durationUs = metadata.durationUs,
                        contentWidth = metadata.displayWidth,
                        contentHeight = metadata.displayHeight,
                        trackWidthPx = trackWidth,
                        trackHeightPx = trackHeight,
                    )
                )
            }.getOrDefault(emptyList())
            val bitmaps = frames.map { it.bitmap }
            if (isFinishing || isDestroyed) {
                bitmaps.forEach { if (!it.isRecycled) it.recycle() }
            } else {
                thumbnailTrack.setThumbnails(bitmaps)
            }
        }
    }

    private fun renderInfoText(metadata: MediaMetadata) {
        val sizeText = getString(
            R.string.info_size,
            metadata.width,
            metadata.height
        )
        val rotationText = getString(
            R.string.info_rotation_degrees,
            metadata.rotationDegrees
        )
        val durationText = formatDuration(metadata.durationUs)
        val body = getString(
            R.string.info_format,
            metadata.videoMime,
            sizeText,
            rotationText,
            durationText,
            metadata.videoDecoderName,
        )
        val audioBody = if (metadata.hasAudio) {
            "\n" + getString(
                R.string.info_audio_format,
                metadata.audioMime,
                metadata.sampleRate,
                metadata.channelCount,
            )
        } else {
            "\n" + getString(R.string.info_audio_none)
        }
        infoText.text = if (displayName.isEmpty()) body + audioBody
        else getString(R.string.info_name_prefix, displayName) + body + audioBody

        val hdrLine = "\n" + getString(
            R.string.info_hdr,
            metadata.hdr.label,
            metadata.hdr.bitDepth,
        )
        val previewLine = "\n" + when {
            previewHdrState.reason.isEmpty() -> getString(R.string.info_preview_detecting)
            previewHdrState.enabled -> getString(R.string.info_preview_hdr, previewHdrState.reason)
            else -> getString(R.string.info_preview_sdr, previewHdrState.reason)
        }
        val timeline = editor?.state?.value?.timeline
        val timelineLine = if (timeline != null && timeline.sourceDurationUs > 0L) {
            "\n" + getString(
                R.string.info_timeline,
                timeline.segments.size,
                formatDuration(timeline.outputDurationUs),
                timeline.targetFps,
            )
        } else {
            ""
        }
        infoText.text = infoText.text.toString() + hdrLine + previewLine + timelineLine
    }

    private fun formatDuration(durationUs: Long): String {
        if (durationUs <= 0L) {
            return getString(R.string.info_duration_unknown)
        }
        val totalMs = durationUs / 1000L
        val seconds = totalMs / 1000L
        val millis = totalMs % 1000L
        return String.format(
            Locale.US,
            "%02d:%02d.%03d",
            seconds / 60,
            seconds % 60,
            millis,
        )
    }

    override fun onStart() {
        super.onStart()
        Log.i(TAG, "onStart")
        val state = editor?.state?.value
        if (state?.playback?.isPlaying == true) {
            editor?.resumePreview()
        }
    }

    override fun onStop() {
        Log.i(TAG, "onStop")
        editor?.pausePreview()
        super.onStop()
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy")
        dismissExportDialog()
        thumbnailJob?.cancel()
        thumbnailJob = null
        editor?.cancelThumbnails()
        if (this::thumbnailTrack.isInitialized) {
            thumbnailTrack.release()
        }
        editor?.release()
        editor = null
        super.onDestroy()
    }
}