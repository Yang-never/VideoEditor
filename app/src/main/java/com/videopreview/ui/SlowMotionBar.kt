package com.videopreview.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.videopreview.R

/**
 * 慢动作区间选择条：两个手柄选输出时间轴上的 [start, end]。
 * 只负责 UI，时间映射由调用方做。
 */
class SlowMotionBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var onRangeChanged: ((startProgress: Float, endProgress: Float, isFinal: Boolean) -> Unit)? = null

    private var startProgress = 0.35f
    private var endProgress = 0.65f
    private var dragging: DragTarget = DragTarget.NONE
    private var lastX = 0f

    private val density = resources.displayMetrics.density
    private val barHeight = 10f * density
    private val handleRadius = 11f * density
    private val touchSlop = 24f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.slow_bar_track)
        style = Paint.Style.FILL
    }
    private val selectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.slow_bar_selected)
        style = Paint.Style.FILL
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.slow_bar_handle)
        style = Paint.Style.FILL
    }

    private enum class DragTarget { NONE, START, END }

    init {
        isClickable = true
    }

    fun setRange(start: Float, end: Float) {
        startProgress = start.coerceIn(0f, 1f)
        endProgress = end.coerceIn(startProgress, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft + handleRadius
        val right = width - paddingRight - handleRadius
        val centerY = height / 2f
        val barLeft = left
        val barRight = right
        val radius = barHeight / 2f

        canvas.drawRoundRect(
            barLeft, centerY - radius, barRight, centerY + radius, radius, radius, trackPaint
        )

        val sx = barLeft + (barRight - barLeft) * startProgress
        val ex = barLeft + (barRight - barLeft) * endProgress
        canvas.drawRoundRect(
            sx, centerY - radius, ex, centerY + radius, radius, radius, selectedPaint
        )

        canvas.drawCircle(sx, centerY, handleRadius, handlePaint)
        canvas.drawCircle(ex, centerY, handleRadius, handlePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                val sx = xFor(startProgress)
                val ex = xFor(endProgress)
                dragging = when {
                    kotlin.math.abs(event.x - sx) <= touchSlop -> DragTarget.START
                    kotlin.math.abs(event.x - ex) <= touchSlop -> DragTarget.END
                    else -> DragTarget.NONE
                }
                return dragging != DragTarget.NONE
            }

            MotionEvent.ACTION_MOVE -> {
                if (dragging == DragTarget.NONE) {
                    return false
                }
                val minGap = 0.02f
                val progress = progressFor(event.x)
                if (dragging == DragTarget.START) {
                    startProgress = progress.coerceIn(0f, endProgress - minGap)
                } else {
                    endProgress = progress.coerceIn(startProgress + minGap, 1f)
                }
                invalidate()
                onRangeChanged?.invoke(startProgress, endProgress, false)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging != DragTarget.NONE) {
                    onRangeChanged?.invoke(startProgress, endProgress, true)
                    dragging = DragTarget.NONE
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun xFor(progress: Float): Float {
        val left = paddingLeft + handleRadius
        val right = width - paddingRight - handleRadius
        return left + (right - left) * progress
    }

    private fun progressFor(x: Float): Float {
        val left = paddingLeft + handleRadius
        val right = width - paddingRight - handleRadius
        if (right <= left) {
            return 0f
        }
        return ((x - left) / (right - left)).coerceIn(0f, 1f)
    }
}
