package com.videopreview.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.videopreview.R
import kotlin.math.max
import kotlin.math.min

/**
 * LivePhoto 封面选择框。
 *
 * 选区随 seek 移动，框内显示当前帧；封面位置有独立标记。
 * 长按选框回调，宿主显示“设置封面”按钮。
 */
class LivePhotoCoverView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onLongPress: (() -> Unit)? = null

    private var frame: Bitmap? = null
    private var progress = 0f
    private var coverProgress = 0f
    private var coverChanged = false
    private var downX = 0f
    private var downY = 0f
    private var longPressTriggered = false

    private val handler = Handler(Looper.getMainLooper())
    private val longPressRunnable = Runnable {
        longPressTriggered = true
        onLongPress?.invoke()
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val frameSize = 62f * density
    private val corner = 8f * density
    private val padding = 12f * density

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC111111.toInt()
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFC107.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val coverPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF5252.toInt()
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11f * resources.displayMetrics.scaledDensity
    }

    init {
        isClickable = true
        isLongClickable = true
    }

    fun setFrame(bitmap: Bitmap?, progress: Float, coverProgress: Float, coverChanged: Boolean) {
        val old = frame
        frame = bitmap
        this.progress = progress.coerceIn(0f, 1f)
        this.coverProgress = coverProgress.coerceIn(0f, 1f)
        this.coverChanged = coverChanged
        if (old != null && old !== bitmap && !old.isRecycled) {
            old.recycle()
        }
        invalidate()
    }

    fun setCoverProgress(progress: Float, changed: Boolean) {
        coverProgress = progress.coerceIn(0f, 1f)
        coverChanged = changed
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = padding
        val right = width - padding
        val centerY = height / 2f
        val half = frameSize / 2f
        val frameLeft = (left + (right - left) * progress - half)
            .coerceIn(left, (right - frameSize).coerceAtLeast(left))
        val frameTop = centerY - half
        val frameRect = RectF(frameLeft, frameTop, frameLeft + frameSize, frameTop + frameSize)
        canvas.drawRoundRect(frameRect, corner, corner, bgPaint)
        frame?.let { bitmap ->
            if (!bitmap.isRecycled) {
                val source = Rect()
                val side = min(bitmap.width, bitmap.height)
                source.set(
                    (bitmap.width - side) / 2,
                    (bitmap.height - side) / 2,
                    (bitmap.width + side) / 2,
                    (bitmap.height + side) / 2,
                )
                val save = canvas.save()
                canvas.clipRect(frameRect)
                canvas.drawBitmap(bitmap, source, frameRect, framePaint)
                canvas.restoreToCount(save)
            }
        }
        canvas.drawRoundRect(frameRect, corner, corner, borderPaint)

        val coverX = left + (right - left) * coverProgress
        val markerY = frameTop - 6f * density
        canvas.drawCircle(coverX, markerY, 4f * density, coverPaint)
        canvas.drawText(
            if (coverChanged) "新封面" else "封面",
            (coverX + 6f * density).coerceAtMost(width - 52f * density),
            markerY + 4f * density,
            textPaint,
        )
        canvas.drawText(
            "长按选框设置封面",
            left,
            height - 4f * density,
            textPaint.apply { color = 0x99FFFFFF.toInt() },
        )
        textPaint.color = Color.WHITE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                longPressTriggered = false
                handler.postDelayed(longPressRunnable, 480L)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.abs(event.x - downX) > touchSlop ||
                    kotlin.math.abs(event.y - downY) > touchSlop
                ) {
                    handler.removeCallbacks(longPressRunnable)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                if (!longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                    performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        frame?.let { if (!it.isRecycled) it.recycle() }
        frame = null
        super.onDetachedFromWindow()
    }
}
