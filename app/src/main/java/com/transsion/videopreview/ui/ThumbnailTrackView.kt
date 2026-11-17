package com.transsion.videopreview.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import com.transsion.videopreview.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 视频缩略图轨道。
 *
 * 只负责：
 * - 画一排等宽缩略图；
 * - 画一个游标；
 * - 把触摸位置换算成 0..1 的进度，回调给 Activity。
 *
 * 不负责解码、不负责 seek，保持 View 纯粹。
 */
class ThumbnailTrackView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var thumbnails: List<Bitmap> = emptyList()
    private var durationUs: Long = 0L
    private var progress: Float = 0f
    private var onSeekListener: ((progress: Float, isFinal: Boolean) -> Unit)? = null
    private var downX: Float = 0f
    private var isDragging: Boolean = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val gapPx = resources.getDimensionPixelSize(R.dimen.thumbnail_gap)
    private val cursorWidthPx = resources.getDimensionPixelSize(R.dimen.thumbnail_cursor_width)
    private val cursorRadiusPx = resources.getDimensionPixelSize(R.dimen.thumbnail_cursor_radius)

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_cursor)
        style = Paint.Style.FILL
    }
    private val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_placeholder)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_text)
        textSize = 12f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }
    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_background)
        style = Paint.Style.FILL
    }
    private val thumbnailRect = RectF()
    private val sourceRect = Rect()
    private var stripCache: Bitmap? = null

    init {
        isClickable = true
        isFocusable = true
    }

    fun setOnSeekListener(listener: ((Float, Boolean) -> Unit)?) {
        onSeekListener = listener
    }

    fun setDurationUs(durationUs: Long) {
        this.durationUs = durationUs.coerceAtLeast(0L)
        rebuildStripCache()
    }

    fun setProgress(value: Float) {
        progress = value.coerceIn(0f, 1f)
        invalidate()
    }

    fun getProgress(): Float = progress

    fun setThumbnails(newThumbnails: List<Bitmap>) {
        val oldThumbnails = thumbnails
        thumbnails = newThumbnails
        oldThumbnails.forEach { old ->
            if (old !in newThumbnails && !old.isRecycled) {
                old.recycle()
            }
        }
        rebuildStripCache()
    }

    /** 页面销毁时回收缩略图，避免 Bitmap 泄漏。 */
    fun release() {
        thumbnails.forEach { bitmap ->
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
        thumbnails = emptyList()
        stripCache?.recycle()
        stripCache = null
        onSeekListener = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildStripCache()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) {
            return
        }
        if (stripCache == null) {
            rebuildStripCache()
        }
        // 缩略图轨道是静态的，只在尺寸/图片变化时重建缓存；
        // 播放时每帧只画缓存 + 游标，避免反复 draw 10 张 Bitmap。
        stripCache?.let { cache ->
            if (!cache.isRecycled) {
                canvas.drawBitmap(cache, 0f, 0f, null)
            }
        }
        drawCursor(canvas)
    }

    private fun rebuildStripCache() {
        if (width <= 0 || height <= 0) {
            return
        }
        val oldCache = stripCache
        val cache = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val cacheCanvas = Canvas(cache)
        cacheCanvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backgroundPaint)
        drawThumbnails(cacheCanvas)
        stripCache = cache
        oldCache?.recycle()
        invalidate()
    }

    private fun drawThumbnails(canvas: Canvas) {
        if (thumbnails.isEmpty()) {
            if (durationUs > 0L) {
                canvas.drawText(
                    context.getString(R.string.thumbnail_loading),
                    width / 2f,
                    height / 2f - (textPaint.ascent() + textPaint.descent()) / 2f,
                    textPaint
                )
            }
            return
        }

        val count = thumbnails.size
        val totalGap = gapPx * (count - 1)
        val slotWidth = (width - totalGap).toFloat() / count
        if (slotWidth <= 0f) {
            return
        }

        // 每个格子是正方形：边长取槽宽和轨道高度的较小值。
        val cellSize = min(slotWidth, height.toFloat())
        val cellTop = (height - cellSize) / 2f
        var left = 0f
        for (bitmap in thumbnails) {
            if (bitmap.isRecycled) {
                left += slotWidth + gapPx
                continue
            }

            // centerCrop：从源图中心取正方形，再画到正方形格子里。
            val sourceSize = min(bitmap.width, bitmap.height)
            val sourceLeft = (bitmap.width - sourceSize) / 2
            val sourceTop = (bitmap.height - sourceSize) / 2
            sourceRect.set(
                sourceLeft,
                sourceTop,
                sourceLeft + sourceSize,
                sourceTop + sourceSize
            )

            val cellLeft = left + (slotWidth - cellSize) / 2f
            thumbnailRect.set(cellLeft, cellTop, cellLeft + cellSize, cellTop + cellSize)
            canvas.drawBitmap(bitmap, sourceRect, thumbnailRect, bitmapPaint)
            left += slotWidth + gapPx
        }
    }

    private fun drawCursor(canvas: Canvas) {
        val x = progress * width
        val halfWidth = max(cursorWidthPx / 2f, 1f)
        canvas.drawRect(x - halfWidth, 0f, x + halfWidth, height.toFloat(), cursorPaint)
        canvas.drawCircle(x, cursorRadiusPx.toFloat(), cursorRadiusPx.toFloat(), cursorPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                isDragging = false
                updateProgressFromX(event.x)
                onSeekListener?.invoke(progress, false)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (abs(event.x - downX) > touchSlop) {
                    isDragging = true
                }
                updateProgressFromX(event.x)
                onSeekListener?.invoke(progress, false)
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (isDragging || thumbnails.isEmpty()) {
                    updateProgressFromX(event.x)
                } else {
                    // 轻点缩略图：吸附到该缩略图的中心时间，
                    // 这样预览帧和缩略图代表的时间点严格一致。
                    snapToNearestThumbnail(event.x)
                }
                onSeekListener?.invoke(progress, true)
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                onSeekListener?.invoke(progress, true)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun snapToNearestThumbnail(x: Float) {
        if (thumbnails.isEmpty() || width <= 0) {
            updateProgressFromX(x)
            return
        }
        val count = thumbnails.size
        val totalGap = gapPx * (count - 1)
        val slotWidth = (width - totalGap).toFloat() / count
        if (slotWidth <= 0f) {
            updateProgressFromX(x)
            return
        }
        val index = (x / (slotWidth + gapPx)).toInt().coerceIn(0, count - 1)
        progress = (index + 0.5f) / count
        invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun updateProgressFromX(x: Float) {
        progress = (x / width.coerceAtLeast(1)).coerceIn(0f, 1f)
        invalidate()
    }
}