package com.videopreview

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.videopreview.sdk.core.EditorClip
import com.videopreview.sdk.core.EditorState
import com.videopreview.sdk.core.ExportState
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.TimeRange
import com.videopreview.sdk.editor.VideoEditor
import com.videopreview.sdk.exporting.DefaultCompositionExportEngine
import com.videopreview.sdk.importing.DefaultMediaImporter
import com.videopreview.sdk.preview.DefaultPreviewEngine
import com.videopreview.sdk.preview.VideoPreviewView
import com.videopreview.sdk.thumbnail.DefaultThumbnailEngine
import com.videopreview.sdk.thumbnail.ThumbnailRequest
import com.videopreview.ui.ThumbnailTrackView
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 两段视频合成宿主页。
 *
 * UI 只负责：
 * - 两条缩略图轨道和各自的黄色裁剪区间
 * - 选择 active clip
 * - 播放 / 静音 / 合成导出
 *
 * SDK 负责：
 * - EditorClip / CompositionState
 * - CompositionExportEngine
 * - 合成 PTS 与 Muxer
 */
class CompositionActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "CompositionActivity"
        const val EXTRA_VIDEO_URIS = "extra_video_uris"
        const val EXTRA_VIDEO_NAMES = "extra_video_names"
    }

    private lateinit var surfaceView: VideoPreviewView
    private lateinit var infoText: TextView
    private lateinit var errorText: TextView
    private lateinit var playPauseButton: Button
    private lateinit var muteButton: Button
    private lateinit var composeButton: Button
    private lateinit var loopButton: Button
    private lateinit var track1: ThumbnailTrackView
    private lateinit var track2: ThumbnailTrackView
    private lateinit var trackGap: View
    private lateinit var timelineScroll: HorizontalScrollView
    private lateinit var timelineContent: LinearLayout

    private var editor: VideoEditor? = null
    private var renderedSignature: String? = null
    private var loadedThumbnailSignature: String? = null
    private val thumbnailJobs = mutableMapOf<String, Job>()

    private var exportDialog: AlertDialog? = null
    private var exportProgressBar: ProgressBar? = null
    private var exportProgressText: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_composition)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val uris = intent.getStringArrayListExtra(EXTRA_VIDEO_URIS)
            ?: intent.getStringArrayExtra(EXTRA_VIDEO_URIS)?.toList().orEmpty()
        val names = intent.getStringArrayListExtra(EXTRA_VIDEO_NAMES)
            ?: intent.getStringArrayExtra(EXTRA_VIDEO_NAMES)?.toList().orEmpty()
        if (uris.isEmpty()) {
            Toast.makeText(this, R.string.toast_no_uri, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        bindViews()
        setupButtons()

        val editor = VideoEditor(
            previewEngine = DefaultPreviewEngine(this, surfaceView.holder),
            thumbnailEngine = DefaultThumbnailEngine(applicationContext),
            compositionExportEngine = DefaultCompositionExportEngine(applicationContext),
        )
        this.editor = editor

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                editor.state.collect { state -> renderState(state) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                editor.messages.collect { message ->
                    Toast.makeText(this@CompositionActivity, message, Toast.LENGTH_LONG).show()
                }
            }
        }

        loadClips(uris, names)
    }

    private fun bindViews() {
        surfaceView = findViewById(R.id.surfaceView)
        infoText = findViewById(R.id.infoText)
        errorText = findViewById(R.id.errorText)
        playPauseButton = findViewById(R.id.playPauseButton)
        muteButton = findViewById(R.id.muteButton)
        composeButton = findViewById(R.id.composeButton)
        loopButton = findViewById(R.id.loopButton)
        track1 = findViewById(R.id.clipTrack1)
        track2 = findViewById(R.id.clipTrack2)
        trackGap = findViewById(R.id.trackGap)
        timelineScroll = findViewById(R.id.timelineScroll)
        timelineContent = findViewById(R.id.timelineContent)

        errorText.visibility = View.GONE
        infoText.text = getString(R.string.composition_preparing)

        // 合成页只展示缩略图，不提供游标/裁剪/缩放交互。
        track1.setInteractive(false)
        track2.setInteractive(false)
        track1.setClipSelected(false)
        track2.setClipSelected(false)
    }

    private fun setupButtons() {
        playPauseButton.setOnClickListener { editor?.togglePlay() }
        muteButton.setOnClickListener { editor?.toggleMute() }
        loopButton.setOnClickListener { editor?.toggleLooping() }
        composeButton.setOnClickListener { editor?.compose() }
    }

    private fun loadClips(uris: List<String>, names: List<String>) {
        lifecycleScope.launch {
            val importer = DefaultMediaImporter(applicationContext)
            val clips = mutableListOf<EditorClip>()

            uris.take(2).forEachIndexed { index, uriString ->
                val source = MediaSource(
                    uri = Uri.parse(uriString),
                    displayName = names.getOrNull(index).orEmpty(),
                )
                val imported = runCatching { importer.load(source) }.getOrNull()
                if (imported != null) {
                    clips += EditorClip(
                        id = "clip_$index",
                        source = imported.source,
                        metadata = imported.metadata,
                        trim = TimeRange.Full.clampTo(imported.metadata.durationUs),
                    )
                }
            }

            if (clips.isEmpty()) {
                errorText.visibility = View.VISIBLE
                errorText.text = "无法读取视频"
                return@launch
            }

            editor?.loadComposition(clips)
        }
    }

    private fun renderState(state: EditorState) {
        val clips = state.composition.clips
        val signature = clips.joinToString("|") {
            "${it.id}:${it.metadata.durationUs}"
        }

        if (signature != renderedSignature) {
            renderedSignature = signature
            configureTracks(clips)
        }

        val active = state.activeClip
        if (active != null) {
            infoText.text = buildInfoText(active)
        }

        track1.setClipSelected(false)
        track2.setClipSelected(false)
        track1.translationZ = 0f
        track2.translationZ = 0f

        trackGap.visibility = if (clips.size >= 2) View.VISIBLE else View.GONE
        track2.visibility = if (clips.size >= 2) View.VISIBLE else View.GONE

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
        muteButton.isEnabled = active?.metadata?.hasAudio == true && !state.isBusyExporting
        loopButton.setText(
            if (state.playback.isLooping) R.string.btn_loop_on else R.string.btn_loop_off
        )
        composeButton.isEnabled = clips.isNotEmpty() && !state.isBusyExporting
        composeButton.setText(
            if (state.isBusyExporting) R.string.btn_exporting else R.string.btn_compose
        )

        if (state.error != null) {
            errorText.visibility = View.VISIBLE
            errorText.text = getString(R.string.error_prefix, state.error)
        } else {
            errorText.visibility = View.GONE
        }

        renderExportState(state.export)
    }

    private fun configureTracks(clips: List<EditorClip>) {
        trackGap.visibility = if (clips.size >= 2) View.VISIBLE else View.GONE
        track2.visibility = if (clips.size >= 2) View.VISIBLE else View.GONE

        val density = resources.displayMetrics.density
        val fixedPxPerSecond = 120f * density
        val widths = clips.map { clip ->
            (clip.metadata.durationUs / 1_000_000.0 * fixedPxPerSecond)
                .roundToInt()
                .coerceAtLeast(1)
        }

        configureTrack(track1, clips.getOrNull(0))
        configureTrack(track2, clips.getOrNull(1))

        if (widths.isNotEmpty()) {
            track1.layoutParams = track1.layoutParams.apply { width = widths[0] }
        }
        if (widths.size >= 2) {
            track2.layoutParams = track2.layoutParams.apply { width = widths[1] }
        }
        track2.translationX = 0f
        timelineContent.requestLayout()
        loadThumbnailsOnce(clips, widths)
    }

    private fun configureTrack(track: ThumbnailTrackView, clip: EditorClip?) {
        track.setClipSelected(false)
        track.setInteractive(false)
        if (clip == null || clip.metadata.durationUs <= 0L) {
            track.setThumbnails(emptyList())
            return
        }
        track.setDurationUs(clip.metadata.durationUs)
        track.setProgress(0f)
    }

    private fun loadThumbnailsOnce(
        clips: List<EditorClip>,
        widths: List<Int>,
    ) {
        val signature = clips.joinToString("|") {
            "${it.id}:${it.metadata.durationUs}"
        }
        if (signature == loadedThumbnailSignature) return
        loadedThumbnailSignature = signature

        clips.getOrNull(0)?.let { clip ->
            val width = widths.getOrElse(0) { clip.metadata.displayWidth }
            track1.post { loadThumbnails(clip, track1, width) }
        }
        clips.getOrNull(1)?.let { clip ->
            val width = widths.getOrElse(1) { clip.metadata.displayWidth }
            track2.post { loadThumbnails(clip, track2, width) }
        }
    }

    private fun loadThumbnails(
        clip: EditorClip,
        track: ThumbnailTrackView,
        requestedWidth: Int = 0,
    ) {
        val width = requestedWidth.takeIf { it > 0 } ?: track.width
        val height = track.height
        if (width <= 0 || height <= 0 || clip.metadata.durationUs <= 0L) {
            track.post { loadThumbnails(clip, track, requestedWidth) }
            return
        }

        thumbnailJobs[clip.id]?.cancel()
        thumbnailJobs[clip.id] = lifecycleScope.launch {
            val frames = runCatching {
                editor?.loadThumbnails(
                    ThumbnailRequest(
                        source = clip.source,
                        durationUs = clip.metadata.durationUs,
                        contentWidth = clip.metadata.displayWidth,
                        contentHeight = clip.metadata.displayHeight,
                        trackWidthPx = width,
                        trackHeightPx = height,
                    )
                ).orEmpty()
            }.getOrDefault(emptyList())
            val bitmaps = frames.map { it.bitmap }
            if (isFinishing || isDestroyed) {
                bitmaps.forEach { if (!it.isRecycled) it.recycle() }
            } else {
                track.setThumbnails(bitmaps)
            }
        }
    }

    private fun buildInfoText(clip: EditorClip): String {
        val meta = clip.metadata
        val duration = formatDuration(meta.durationUs)
        return "${clip.source.displayName}  ${meta.width}×${meta.height}  " +
            "旋转 ${meta.rotationDegrees}°  时长 $duration"
    }

    private fun formatDuration(durationUs: Long): String {
        val totalMs = durationUs / 1000L
        val seconds = totalMs / 1000L
        val millis = totalMs % 1000L
        return String.format(Locale.US, "%02d:%02d.%03d", seconds / 60, seconds % 60, millis)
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
                exportProgressText?.text = getString(R.string.export_progress_percent, percent)
            }

            is ExportState.Success -> dismissExportDialog()
            is ExportState.Failed -> dismissExportDialog()
        }
    }

    private fun showExportDialog() {
        if (exportDialog != null) return
        val content = LayoutInflater.from(this).inflate(R.layout.dialog_export_progress, null)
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

    override fun onStart() {
        super.onStart()
        if (editor?.state?.value?.playback?.isPlaying == true) {
            editor?.resumePreview()
        }
    }

    override fun onStop() {
        editor?.pausePreview()
        super.onStop()
    }

    override fun onDestroy() {
        thumbnailJobs.values.forEach { it.cancel() }
        thumbnailJobs.clear()
        dismissExportDialog()
        if (this::track1.isInitialized) {
            track1.release()
        }
        if (this::track2.isInitialized) {
            track2.release()
        }
        editor?.release()
        editor = null
        super.onDestroy()
    }
}