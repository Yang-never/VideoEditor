package com.videopreview

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.videopreview.sdk.core.EditorState
import com.videopreview.sdk.core.ExportState
import com.videopreview.sdk.core.FilterId
import com.videopreview.sdk.core.FilterState
import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.core.PreviewHdrState
import com.videopreview.sdk.core.TimeRange
import com.videopreview.sdk.editor.VideoEditor
import com.videopreview.sdk.exporting.DefaultExportEngine
import com.videopreview.sdk.filter.DefaultFilterThumbnailEngine
import com.videopreview.sdk.filter.FilterThumbnail
import com.videopreview.sdk.preview.DefaultPreviewEngine
import com.videopreview.sdk.preview.VideoPreviewView
import com.videopreview.sdk.thumbnail.DefaultThumbnailEngine
import com.videopreview.sdk.thumbnail.ThumbnailRequest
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

        /** 自动化自检：逗号分隔的滤镜 assetName，加载后自动应用。 */
        const val EXTRA_AUTO_FILTERS = "extra_auto_filters"
    }

    private lateinit var surfaceView: VideoPreviewView
    private lateinit var infoText: TextView
    private lateinit var errorText: TextView
    private lateinit var playPauseButton: Button
    private lateinit var muteButton: Button
    private lateinit var exportButton: Button
    private lateinit var loopButton: Button
    private lateinit var thumbnailTrack: ThumbnailTrackView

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

    private lateinit var filterStrip: LinearLayout
    private lateinit var filterResetButton: Button
    private var filterThumbnails: Map<FilterId, Bitmap> = emptyMap()
    private var filterThumbJob: Job? = null
    private var filterSourceUri: Uri? = null
    private var autoFiltersApplied = false
    private var lastFilterSummary = ""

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
            filterThumbnailEngine = DefaultFilterThumbnailEngine(applicationContext),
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
        thumbnailTrack = findViewById(R.id.thumbnailTrack)
        filterStrip = findViewById(R.id.filterStrip)
        filterResetButton = findViewById(R.id.filterResetButton)

        filterResetButton.setOnClickListener {
            editor?.resetFilters()
        }
        buildFilterStrip()

        thumbnailTrack.setOnSeekListener { progress, isFinal ->
            dispatchSeek(progress, isFinal)
        }
        thumbnailTrack.setOnTrimChangedListener { start, end, _ ->
            val duration = currentMetadata?.durationUs ?: return@setOnTrimChangedListener
            editor?.setTrim(
                TimeRange.fromProgress(start, end, duration)
            )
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
        exportButton.setOnClickListener {
            editor?.export()
        }
        playPauseButton.setText(R.string.btn_play)
        muteButton.setText(R.string.btn_mute)
        exportButton.setText(R.string.btn_export)
        loopButton.setText(R.string.btn_loop_on)
        muteButton.isEnabled = false
        exportButton.isEnabled = false
        filterResetButton.isEnabled = false
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun buildFilterStrip() {
        filterStrip.removeAllViews()
        FilterState.All.forEach { id ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(74), dp(96)).apply {
                    marginEnd = dp(6)
                }
                setPadding(dp(2), dp(2), dp(2), dp(2))
            }

            val frame = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(66), dp(66))
            }
            val image = ImageView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(Color.rgb(40, 40, 40))
                filterThumbnails[id]?.let { setImageBitmap(it) }
            }
            val badge = TextView(this).apply {
                layoutParams = FrameLayout.LayoutParams(dp(18), dp(18)).apply {
                    gravity = Gravity.TOP or Gravity.END
                    topMargin = dp(2)
                    marginEnd = dp(2)
                }
                gravity = Gravity.CENTER
                textSize = 9f
                setTextColor(Color.BLACK)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(255, 193, 7))
                }
                visibility = View.GONE
            }
            frame.addView(image)
            frame.addView(badge)

            val label = TextView(this).apply {
                text = id.label
                textSize = 10f
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(Color.WHITE)
                setPadding(0, dp(3), 0, 0)
            }
            item.addView(frame)
            item.addView(label)
            item.tag = id
            item.setOnClickListener {
                val filters = editor?.state?.value?.filters ?: FilterState.Empty
                if (!filters.contains(id) && filters.layers.size >= FilterState.MAX_LAYERS) {
                    Toast.makeText(
                        this@PreviewActivity,
                        R.string.filter_limit,
                        Toast.LENGTH_SHORT,
                    ).show()
                    return@setOnClickListener
                }
                editor?.toggleFilter(id)
            }
            filterStrip.addView(item)
        }
        updateFilterSelection(editor?.state?.value?.filters ?: FilterState.Empty)
    }

    private fun updateFilterSelection(filters: FilterState) {
        for (index in 0 until filterStrip.childCount) {
            val item = filterStrip.getChildAt(index)
            val id = item.tag as? FilterId ?: continue
            val frame = item as? android.view.ViewGroup
            val frameView = frame?.getChildAt(0) as? FrameLayout ?: continue
            val badge = frameView.getChildAt(1) as? TextView ?: continue
            val layerIndex = filters.layers.indexOfFirst { it.id == id }
            val selected = layerIndex >= 0
            badge.visibility = if (selected) View.VISIBLE else View.GONE
            badge.text = if (selected) (layerIndex + 1).toString() else ""
            frameView.background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Color.TRANSPARENT)
                setStroke(
                    dp(2),
                    if (selected) Color.rgb(255, 193, 7) else Color.rgb(80, 80, 80),
                )
            }
        }
    }

    private fun loadFilterThumbnails(source: MediaSource) {
        filterThumbJob?.cancel()
        filterThumbJob = lifecycleScope.launch {
            val thumbnails = runCatching {
                editor?.loadFilterThumbnails(source, FilterState.All) ?: emptyList()
            }.getOrDefault(emptyList())
            if (isFinishing || isDestroyed) {
                thumbnails.forEach { it.bitmap.recycle() }
                return@launch
            }
            filterThumbnails.values.forEach { if (!it.isRecycled) it.recycle() }
            filterThumbnails = thumbnails.associate { it.id to it.bitmap }
            buildFilterStrip()
        }
    }

    private fun applyAutoFilters() {
        val raw = intent.getStringExtra(EXTRA_AUTO_FILTERS) ?: return
        raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { token ->
                val id = FilterState.All.firstOrNull {
                    it.assetName.equals(token, ignoreCase = true) ||
                        it.name.equals(token, ignoreCase = true)
                } ?: return@forEach
                if (editor?.state?.value?.filters?.contains(id) != true) {
                    editor?.toggleFilter(id)
                }
            }
    }

    private fun dispatchSeek(progress: Float, isFinal: Boolean) {
        val duration = currentMetadata?.durationUs ?: return
        val targetUs = (duration * progress.coerceIn(0f, 1f)).toLong()
        editor?.seekTo(targetUs, isFinal)
        if (isFinal) {
            thumbnailTrack.setProgress(progress)
        }
    }

    private fun renderState(state: EditorState) {
        val metadata = state.metadata
        if (metadata != null && metadata != currentMetadata) {
            currentMetadata = metadata
            displayedProgress = 0f
            thumbnailTrack.setDurationUs(metadata.durationUs)
            thumbnailTrack.setSelection(0f, 1f)
            thumbnailTrack.setProgress(0f)
            renderInfoText(metadata)
            errorText.visibility = View.GONE
            thumbnailTrack.post { loadThumbnails(metadata) }
        }
        if (metadata != null && state.previewHdr != previewHdrState) {
            previewHdrState = state.previewHdr
            renderInfoText(metadata)
        }
        if (metadata != null && filterSourceUri != currentSource?.uri) {
            filterSourceUri = currentSource?.uri
            currentSource?.let { loadFilterThumbnails(it) }
        }
        updateFilterSelection(state.filters)
        filterResetButton.isEnabled = state.filters.isActive
        if (metadata != null &&
            !autoFiltersApplied &&
            !intent.getStringExtra(EXTRA_AUTO_FILTERS).isNullOrEmpty()
        ) {
            autoFiltersApplied = true
            applyAutoFilters()
        }
        if (metadata != null && state.filters.summary != lastFilterSummary) {
            lastFilterSummary = state.filters.summary
            renderInfoText(metadata)
        }
        if (metadata != null &&
            intent.getBooleanExtra(EXTRA_AUTO_EXPORT, false) &&
            !autoExportTriggered
        ) {
            autoExportTriggered = true
            thumbnailTrack.postDelayed({ editor?.export() }, 1500L)
        }

        val duration = metadata?.durationUs ?: 0L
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
        val filters = editor?.state?.value?.filters ?: FilterState.Empty
        val filterLine = "\n" + if (filters.isActive) {
            getString(R.string.filter_prefix, filters.summary)
        } else {
            getString(R.string.filter_none)
        }
        infoText.text = infoText.text.toString() + hdrLine + previewLine + filterLine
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
        filterThumbJob?.cancel()
        filterThumbJob = null
        filterThumbnails.values.forEach { if (!it.isRecycled) it.recycle() }
        filterThumbnails = emptyMap()
        editor?.cancelThumbnails()
        if (this::thumbnailTrack.isInitialized) {
            thumbnailTrack.release()
        }
        editor?.release()
        editor = null
        super.onDestroy()
    }
}