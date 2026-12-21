package com.videopreview.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import com.videopreview.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 视频缩略图轨道。
 *
 * 只负责：
 * - 画一排正方形缩略图（centerCrop）；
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
    private var selectionStart: Float = 0f
    private var selectionEnd: Float = 1f
    private var clipSelected = false
    private var interactive = true
    private var onSeekListener: ((progress: Float, isFinal: Boolean) -> Unit)? = null
    private var onTrimChangedListener: ((start: Float, end: Float, isFinal: Boolean) -> Unit)? = null
    private var downX: Float = 0f
    private var isDragging: Boolean = false
    private var dragMode: DragMode = DragMode.NONE
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private enum class DragMode {
        NONE,
        CURSOR,
        TRIM_LEFT,
        TRIM_RIGHT,
    }

    private val gapPx = resources.getDimensionPixelSize(R.dimen.thumbnail_gap)
    private val cursorWidthPx = resources.getDimensionPixelSize(R.dimen.thumbnail_cursor_width)
    private val cursorRadiusPx = resources.getDimensionPixelSize(R.dimen.thumbnail_cursor_radius)

    private val density = resources.displayMetrics.density
    private val trimTouchRadiusPx = 20f * density
    private val trimStrokeWidthPx = 3f * density
    private val trimHandleWidthPx = 8f * density
    private val trimHandleHeightPx = 30f * density
    private val trimMinGap = 0.02f

    private val trimBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        style = Paint.Style.STROKE
        strokeWidth = trimStrokeWidthPx
    }
    private val trimHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW
        style = Paint.Style.FILL
    }
    private val trimMaskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66000000
        style = Paint.Style.FILL
    }

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_cursor)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.track_text)
        textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            12f,
            resources.displayMetrics
        )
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

    fun setOnTrimChangedListener(listener: ((Float, Float, Boolean) -> Unit)?) {
        onTrimChangedListener = listener
    }

    /** 设置黄色导出区间，start/end 为 0..1。 */
    fun progress(): Float = progress

    /** 只读缩略图模式下关闭触摸，让外层 HorizontalScrollView 处理滚动。 */
    fun setInteractive(enabled: Boolean) {
        interactive = enabled
        isClickable = enabled
        isFocusable = enabled
    }

    fun setClipSelected(selected: Boolean) {
        if (clipSelected == selected) return
        clipSelected = selected
        invalidate()
    }

    fun setSelection(start: Float, end: Float) {
        val safeStart = start.coerceIn(0f, 1f)
        val safeEnd = end.coerceIn(0f, 1f)
        selectionStart = min(safeStart, safeEnd - trimMinGap).coerceAtLeast(0f)
        selectionEnd = max(safeEnd, selectionStart + trimMinGap).coerceAtMost(1f)
        progress = progress.coerceIn(selectionStart, selectionEnd)
        invalidate()
    }

    fun selectionStart(): Float = selectionStart

    fun selectionEnd(): Float = selectionEnd

    fun setDurationUs(durationUs: Long) {
        this.durationUs = durationUs.coerceAtLeast(0L)
        rebuildStripCache()
    }

    fun setProgress(value: Float) {
        progress = value.coerceIn(0f, 1f)
        invalidate()
    }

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
        onTrimChangedListener = null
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
        if (clipSelected) {
            drawTrimSelection(canvas)
            drawCursor(canvas)
        }
    }

    private fun drawTrimSelection(canvas: Canvas) {
        if (width <= 0 || height <= 0) {
            return
        }
        val startX = selectionStart * width
        val endX = selectionEnd * width
        val top = trimStrokeWidthPx / 2f
        val bottom = height - trimStrokeWidthPx / 2f

        // 区间外压暗，突出黄色导出区间
        canvas.drawRect(0f, 0f, startX, height.toFloat(), trimMaskPaint)
        canvas.drawRect(endX, 0f, width.toFloat(), height.toFloat(), trimMaskPaint)

        // 黄色边框：上下横线 + 左右竖线
        canvas.drawLine(startX, top, endX, top, trimBorderPaint)
        canvas.drawLine(startX, bottom, endX, bottom, trimBorderPaint)
        canvas.drawLine(startX, top, startX, bottom, trimBorderPaint)
        canvas.drawLine(endX, top, endX, bottom, trimBorderPaint)

        // 左右拖动把手
        drawTrimHandle(canvas, startX)
        drawTrimHandle(canvas, endX)
    }

    private fun drawTrimHandle(canvas: Canvas, centerX: Float) {
        val halfWidth = trimHandleWidthPx / 2f
        val halfHeight = min(trimHandleHeightPx, height.toFloat()) / 2f
        val centerY = height / 2f
        val rect = RectF(
            centerX - halfWidth,
            centerY - halfHeight,
            centerX + halfWidth,
            centerY + halfHeight
        )
        canvas.drawRoundRect(rect, halfWidth, halfWidth, trimHandlePaint)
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
        if (!isEnabled || !interactive) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                isDragging = false
                dragMode = hitTrimHandle(event.x)
                if (dragMode == DragMode.CURSOR) {
                    updateProgressFromX(event.x)
                    onSeekListener?.invoke(progress, false)
                } else {
                    updateTrimFromX(event.x, dragMode == DragMode.TRIM_LEFT)
                    onTrimChangedListener?.invoke(selectionStart, selectionEnd, false)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                if (abs(event.x - downX) > touchSlop) {
                    isDragging = true
                }
                if (dragMode == DragMode.TRIM_LEFT || dragMode == DragMode.TRIM_RIGHT) {
                    updateTrimFromX(event.x, dragMode == DragMode.TRIM_LEFT)
                    onTrimChangedListener?.invoke(selectionStart, selectionEnd, false)
                } else {
                    updateProgressFromX(event.x)
                    onSeekListener?.invoke(progress, false)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (dragMode == DragMode.TRIM_LEFT || dragMode == DragMode.TRIM_RIGHT) {
                    updateTrimFromX(event.x, dragMode == DragMode.TRIM_LEFT)
                    onTrimChangedListener?.invoke(selectionStart, selectionEnd, true)
                    performClick()
                    return true
                }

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
                if (dragMode == DragMode.TRIM_LEFT || dragMode == DragMode.TRIM_RIGHT) {
                    onTrimChangedListener?.invoke(selectionStart, selectionEnd, true)
                } else {
                    onSeekListener?.invoke(progress, true)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTrimHandle(x: Float): DragMode {
        if (width <= 0 || !clipSelected) {
            return DragMode.CURSOR
        }
        val leftX = selectionStart * width
        val rightX = selectionEnd * width
        return when {
            abs(x - leftX) <= trimTouchRadiusPx -> DragMode.TRIM_LEFT
            abs(x - rightX) <= trimTouchRadiusPx -> DragMode.TRIM_RIGHT
            else -> DragMode.CURSOR
        }
    }

    private fun updateTrimFromX(x: Float, movingLeft: Boolean) {
        if (width <= 0) {
            return
        }
        val position = (x / width).coerceIn(0f, 1f)
        if (movingLeft) {
            selectionStart = position.coerceIn(0f, selectionEnd - trimMinGap)
        } else {
            selectionEnd = position.coerceIn(selectionStart + trimMinGap, 1f)
        }
        progress = progress.coerceIn(selectionStart, selectionEnd)
        invalidate()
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