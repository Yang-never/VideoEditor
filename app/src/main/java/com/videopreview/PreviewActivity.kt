package com.videopreview

import android.app.AlertDialog
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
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
import com.videopreview.sdk.editor.VideoEditor
import com.videopreview.sdk.exporting.DefaultExportEngine
import com.videopreview.sdk.livephoto.LivePhotoParser
import com.videopreview.sdk.livephoto.LiveImporter
import com.videopreview.sdk.preview.DefaultPreviewEngine
import com.videopreview.sdk.preview.VideoPreviewView
import com.videopreview.sdk.thumbnail.DefaultThumbnailEngine
import com.videopreview.sdk.thumbnail.ThumbnailRequest
import com.videopreview.ui.ThumbnailTrackView
import com.videopreview.ui.LivePhotoCoverView
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
        const val EXTRA_LIVE_PHOTO = "extra_live_photo"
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
    private lateinit var thumbnailTrack: ThumbnailTrackView
    private lateinit var livePhotoPanel: View
    private lateinit var livePhotoCoverView: LivePhotoCoverView
    private lateinit var setCoverButton: Button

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
    private var liveImporter: LiveImporter? = null
    private var livePhotoInfo: LivePhotoParser.Parsed? = null
    private var livePhotoExporting = false
    private var coverFrameJob: Job? = null
    private var livePhotoSeekInitialized = false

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

        if (intent.getBooleanExtra(EXTRA_LIVE_PHOTO, false)) {
            prepareLivePhoto(uri)
        } else {
            val source = MediaSource(uri, displayName)
            currentSource = source
            editor.attach(source)
        }
    }

    private fun prepareLivePhoto(uri: Uri) {
        livePhotoPanel.visibility = View.VISIBLE
        errorText.visibility = View.GONE
        infoText.text = getString(R.string.preview_preparing)
        val importer = LiveImporter(applicationContext, uri)
        liveImporter = importer
        lifecycleScope.launch {
            val parsed = importer.load()
            if (parsed == null) {
                Toast.makeText(
                    this@PreviewActivity,
                    R.string.livephoto_not_found,
                    Toast.LENGTH_LONG,
                ).show()
                finish()
                return@launch
            }
            livePhotoInfo = parsed
            val source = MediaSource(
                uri = Uri.fromFile(parsed.videoFile),
                displayName = displayName,
                kind = com.videopreview.sdk.core.MediaKind.LIVE_PHOTO,
            )
            currentSource = source
            editor?.attach(source)
            loadCoverFrame(parsed.coverPtsUs)
        }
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
        livePhotoPanel = findViewById(R.id.livePhotoPanel)
        livePhotoCoverView = findViewById(R.id.livePhotoCoverView)
        setCoverButton = findViewById(R.id.setCoverButton)

        thumbnailTrack.setOnSeekListener { progress, isFinal ->
            dispatchSeek(progress, isFinal)
        }
        thumbnailTrack.setOnTrimChangedListener { start, end, isFinal ->
            val duration = currentMetadata?.durationUs ?: return@setOnTrimChangedListener
            val range = TimeRange.fromProgress(start, end, duration)
            editor?.setTrim(range)
            val positionUs = editor?.state?.value?.playback?.positionUs
            if (isFinal && positionUs != null &&
                (positionUs < range.startUs || positionUs >= range.endUs)
            ) {
                editor?.seekTo(
                    range.startUs,
                    true,
                    keepPlaying = editor?.state?.value?.playback?.isPlaying == true,
                )
                if (livePhotoInfo != null) {
                    loadCoverFrame(range.startUs)
                }
            }
        }
        livePhotoCoverView.onLongPress = {
            setCoverButton.visibility = View.VISIBLE
        }
        setCoverButton.setOnClickListener {
            val state = editor?.state?.value
            val positionUs = state?.playback?.positionUs
                ?.coerceIn(state.trim.startUs, state.trim.endUs)
                ?: return@setOnClickListener
            liveImporter?.setCover(positionUs)
            livePhotoCoverView.setCoverProgress(progressFor(positionUs), true)
            loadCoverFrame(positionUs)
            setCoverButton.visibility = View.GONE
            currentMetadata?.let { renderInfoText(it) }
            Toast.makeText(
                this@PreviewActivity,
                R.string.livephoto_cover_set,
                Toast.LENGTH_SHORT,
            ).show()
        }

        errorText.visibility = View.GONE
        infoText.text = getString(R.string.preview_preparing)
    }

    private fun setupButtons() {
        playPauseButton.setOnClickListener {
            val state = editor?.state?.value
            if (state != null && !state.playback.isPlaying) {
                val trim = state.trim
                if (state.playback.isEnded ||
                    state.playback.positionUs < trim.startUs ||
                    state.playback.positionUs >= trim.endUs
                ) {
                    editor?.seekTo(trim.startUs, true)
                }
            }
            editor?.togglePlay()
        }
        muteButton.setOnClickListener {
            editor?.toggleMute()
        }
        loopButton.setOnClickListener {
            editor?.toggleLooping()
        }
        exportButton.setOnClickListener {
            if (livePhotoInfo != null) {
                exportLivePhoto()
            } else {
                editor?.export()
            }
        }
        playPauseButton.setText(R.string.btn_play)
        muteButton.setText(R.string.btn_mute)
        exportButton.setText(R.string.btn_export)
        loopButton.setText(R.string.btn_loop_on)
        muteButton.isEnabled = false
        exportButton.isEnabled = false
    }

    private fun dispatchSeek(progress: Float, isFinal: Boolean) {
        val duration = currentMetadata?.durationUs ?: return
        val trim = editor?.state?.value?.trim
        val targetUs = (duration * progress.coerceIn(0f, 1f)).toLong()
            .coerceIn(trim?.startUs ?: 0L, trim?.endUs ?: duration)
        editor?.seekTo(targetUs, isFinal)
        if (isFinal) {
            thumbnailTrack.setProgress(progress)
            if (livePhotoInfo != null) {
                loadCoverFrame(targetUs)
            }
        }
    }

    private fun progressFor(positionUs: Long): Float {
        val duration = currentMetadata?.durationUs ?: return 0f
        if (duration <= 0L) {
            return 0f
        }
        return (positionUs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
    }

    private fun loadCoverFrame(positionUs: Long) {
        val info = livePhotoInfo ?: return
        coverFrameJob?.cancel()
        coverFrameJob = lifecycleScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(this@PreviewActivity, Uri.fromFile(info.videoFile))
                    retriever.getFrameAtTime(
                        positionUs.coerceAtLeast(0L),
                        MediaMetadataRetriever.OPTION_CLOSEST,
                    )
                } catch (error: Throwable) {
                    Log.w(TAG, "加载 LivePhoto 封面帧失败", error)
                    null
                } finally {
                    runCatching { retriever.release() }
                }
            }
            if (isFinishing || isDestroyed) {
                bitmap?.recycle()
                return@launch
            }
            val importerState = liveImporter?.state?.value
            livePhotoCoverView.setFrame(
                bitmap = bitmap,
                progress = progressFor(positionUs),
                coverProgress = progressFor(importerState?.coverPositionUs ?: info.coverPtsUs),
                coverChanged = importerState?.coverChanged == true,
            )
        }
    }

    private fun exportLivePhoto() {
        val importer = liveImporter ?: return
        if (livePhotoExporting) {
            return
        }
        val state = editor?.state?.value ?: return
        if (state.metadata == null) {
            return
        }
        livePhotoExporting = true
        exportButton.isEnabled = false
        showExportDialog()
        exportProgressBar?.progress = 0
        exportProgressText?.text = getString(R.string.export_progress_preparing)
        lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    importer.export(
                        trimStartUs = state.trim.startUs,
                        trimEndUs = state.trim.endUs,
                        muteAudio = state.playback.isMuted,
                        onProgress = { percent ->
                            runOnUiThread {
                                exportProgressBar?.progress = percent.coerceIn(0, 100)
                                exportProgressText?.text = getString(
                                    R.string.export_progress_percent,
                                    percent.coerceIn(0, 100),
                                )
                            }
                        },
                    )
                }
                dismissExportDialog()
                Toast.makeText(
                    this@PreviewActivity,
                    getString(
                        R.string.toast_export_success,
                        result.displayPath,
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            } catch (error: Throwable) {
                dismissExportDialog()
                errorText.visibility = View.VISIBLE
                errorText.text = getString(
                    R.string.error_prefix,
                    error.message ?: error.javaClass.simpleName,
                )
            } finally {
                livePhotoExporting = false
                exportButton.isEnabled = editor?.state?.value?.metadata != null
            }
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
            val liveInfo = livePhotoInfo
            if (liveInfo != null && !livePhotoSeekInitialized) {
                livePhotoSeekInitialized = true
                editor?.seekTo(liveInfo.coverPtsUs, true)
                loadCoverFrame(liveInfo.coverPtsUs)
            }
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

        // 播放只在黄色 trim 区间内循环；trim 变小后不会从 0 重新播整段。
        if (state.playback.isPlaying &&
            (state.playback.positionUs < state.trim.startUs ||
                state.playback.positionUs >= state.trim.endUs)
        ) {
            editor?.seekTo(state.trim.startUs, true, keepPlaying = true)
            thumbnailTrack.setProgress(progressFor(state.trim.startUs))
            if (livePhotoInfo != null) {
                loadCoverFrame(state.trim.startUs)
            }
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
        exportButton.isEnabled = metadata != null &&
            !state.isBusyExporting &&
            !livePhotoExporting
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
        infoText.text = infoText.text.toString() + hdrLine + previewLine
        livePhotoInfo?.let { live ->
            val coverUs = liveImporter?.state?.value?.coverPositionUs
                ?: live.coverPtsUs
            infoText.text = infoText.text.toString() +
                "\n" + getString(R.string.info_livephoto, formatDuration(coverUs))
        }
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
        coverFrameJob?.cancel()
        coverFrameJob = null
        editor?.cancelThumbnails()
        if (this::thumbnailTrack.isInitialized) {
            thumbnailTrack.release()
        }
        editor?.release()
        editor = null
        liveImporter?.release()
        liveImporter = null
        super.onDestroy()
    }
}
