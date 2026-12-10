package com.videopreview.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import com.videopreview.crop.CropTransformSdk
import android.util.Log
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 鎺ュ叆宸ョ▼鎸佹湁鐨勯瑙堝彉鎹笌瑁佸壀妗嗐€?
 *
 * SDK 涓嶇煡閬撹繖閲岀殑 crop rect / scale / rotation锛?
 * 杩欓噷鎶婂畠浠悎鎴愪竴涓?content-relative 4x4 NDC 鐭╅樀锛岄€氳繃 VideoEditor.setTransform() 浜ょ粰 SDK銆?
 * 棰勮鍜屽鍑洪兘娑堣垂鍚屼竴涓煩闃碉紝SDK 鍙礋璐ｆ寜瑙嗛瀹介珮姣?letterbox銆?
 *
 * 鎵嬪娍瑙勫垯锛?
 * - 鍗曟寚锛氭嫋鍔ㄧ敾闈?
 * - 鍙屾寚锛氬彧缂╂斁锛屼笉鏃嬭浆
 * - 鏉炬墜锛氳嫢鐢婚潰鏈鐩?cropRect锛屾寜鏈€杩戣竟鍥炲脊骞剁缉鏀捐ˉ榻?
 */
class TransformCropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    companion object {
        private const val HANDLE_RADIUS = 64f
        private const val MIN_CROP_SIZE = 120f
    }

    var onMatrixChanged: ((FloatArray) -> Unit)? = null
    var onPreviewMatrixChanged: ((FloatArray) -> Unit)? = null
    var onPreviewPostTransformChanged: ((FloatArray?) -> Unit)? = null
    var onExportSizeChanged: ((Int, Int) -> Unit)? = null
    var onOrientationChanged: ((Boolean) -> Unit)? = null

    private val screenMatrix = Matrix()
    private val ndcMatrix = FloatArray(16)
    private val matrixValues = FloatArray(9)
    private val animationBase = Matrix()
    private val cropRect = RectF()
    private val cropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.WHITE
    }
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66000000
    }
    private val maskPath = Path()
    private val cropPath = Path()
    private val cropCornerPoints = FloatArray(8)
    private var lastMaskLog = ""
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private var viewWidth = 0
    private var viewHeight = 0
    private var videoWidth = 0
    private var videoHeight = 0
    private var contentWidth = 0f
    private var contentHeight = 0f
    private var contentLeft = 0f
    private var contentTop = 0f
    private var contentInset = 0f
    private var initialized = false

    private var mode = Mode.NONE
    private var activeHandle = -1
    private var lastX = 0f
    private var lastY = 0f
    private var lastScreenX = 0f
    private var lastScreenY = 0f
    private var lastDistance = 0f
    private var velocityTracker: VelocityTracker? = null
    private var settleAnimator: ValueAnimator? = null
    private var motionAnimator: ValueAnimator? = null
    private var gestureStartScale = 1f
    private var pinchGestureActive = false
    private var orientationQuarterTurns = 0
    private var cropDrawRotation = 0f
    private var displayRotation = 0f
    private var displayScale = 1f
    private var displayAnimator: ValueAnimator? = null
    private var textureRotation = 0f
    private var textureRotationScale = 1f
    private var cropFrameVisible = true
    private var mirrorFlipped = false
    private val initialStateMatrix = FloatArray(9)
    private val initialStateCrop = RectF()
    private var initialStateContentLeft = 0f
    private var initialStateContentTop = 0f
    private var initialStateContentWidth = 0f
    private var initialStateContentHeight = 0f
    private val preRotationMatrix = Matrix()
    private val preRotationCropRect = RectF()
    private val cropPreviewBase = Matrix()
    private val cropPreviewStartRect = RectF()
    private val gestureStartMatrix = Matrix()
    private val baseMatrix = Matrix()
    private var baseScale = 1f
    private val cropBoundsAtDragStart = RectF()
    private val cornerPoints = FloatArray(8)
    private val startValues = FloatArray(9)
    private val targetValues = FloatArray(9)

    private enum class Mode {
        NONE,
        TRANSFORM,
        CROP,
    }

    override fun onDetachedFromWindow() {
        settleAnimator?.cancel()
        settleAnimator = null
        motionAnimator?.cancel()
        motionAnimator = null
        velocityTracker?.recycle()
        velocityTracker = null
        super.onDetachedFromWindow()
    }

    fun setVideoSize(
        width: Int,
        height: Int,
        surfaceWidth: Int,
        surfaceHeight: Int,
        viewportInset: Float = 0f,
    ) {
        if (width <= 0 || height <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0) {
            return
        }
        val changed = videoWidth != width ||
            videoHeight != height ||
            viewWidth != surfaceWidth ||
            viewHeight != surfaceHeight
        videoWidth = width
        videoHeight = height
        viewWidth = surfaceWidth
        viewHeight = surfaceHeight
        contentInset = viewportInset
        if (changed || !initialized) {
            settleAnimator?.cancel()
            settleAnimator = null
            resetInternal()
            initialized = true
            emitMatrix()
            invalidate()
        }
    }

    fun rotate90() {
        if (!initialized) return
        cancelMotion()
        val cx = contentLeft + contentWidth / 2f
        val cy = contentTop + contentHeight / 2f
        // 鏃嬭浆鎸夐挳鏄?0掳 <-> 90掳 鍒囨崲锛屼繚璇佸啀鐐逛竴娆″洖鍒扮珫灞忓師澶у皬銆?
        val targetTurns = if (orientationQuarterTurns == 0) 1 else 0
        val deltaAngle = if (targetTurns == 1) 90f else -90f
        if (targetTurns == 1) {
            preRotationMatrix.set(screenMatrix)
            preRotationCropRect.set(cropRect)
        }
        animationBase.set(screenMatrix)
        motionAnimator = ValueAnimator.ofFloat(0f, deltaAngle).apply {
            duration = 320L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val angle = animator.animatedValue as Float
                screenMatrix.set(animationBase)
                screenMatrix.postRotate(angle, cx, cy)
                cropDrawRotation = angle
                emitMatrix()
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (targetTurns == 0) {
                        screenMatrix.set(preRotationMatrix)
                        cropRect.set(preRotationCropRect)
                    } else {
                        screenMatrix.set(animationBase)
                        screenMatrix.postRotate(deltaAngle, cx, cy)
                        fitRotatedContentToPreview()
                        fitCropToVisibleContent()
                    }
                    cropDrawRotation = 0f
                    orientationQuarterTurns = targetTurns
                    emitMatrix()
                    invalidate()
                }
            })
            start()
        }
    }

    /**
     * 棰勮瀹瑰櫒瀹介珮姣斿垏鎹㈠悗閲嶆柊搴旂敤鏂瑰悜锛岄伩鍏?resize 鏃?reset 鎺夋棆杞€?
     */
    fun applyOrientation(rotated: Boolean) {
        if (!initialized) return
        orientationQuarterTurns = if (rotated) 1 else 0
        if (rotated) {
            screenMatrix.postRotate(
                90f,
                contentLeft + contentWidth / 2f,
                contentTop + contentHeight / 2f,
            )
        }
        // 灏哄宸蹭笌 SurfaceView 瀵归綈锛岃鍓鐩存帴瑕嗙洊鏁翠釜棰勮鐢婚潰銆?
        fitCropToVisibleContent()
        emitMatrix()
        invalidate()
    }

    /**
     * 水平镜像翻转。
     *
     * 裁剪框保持不动；纹理在裁剪框内做 Camera.rotateY 透视翻转，
     * 近端放大、远端缩小。镜像矩阵作为预览后置变换，不写进 screenMatrix，
     * 因此旋转、拖动裁剪框、导出尺寸都与镜像解耦。
     */
    fun mirrorHorizontal() {
        if (!initialized) return
        cancelMotion()
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f
        val currentMirror = if (mirrorFlipped) mirrorScreenMatrix() else Matrix()
        val camera = Camera()
        var cancelled = false
        Log.i(
            "MirrorFlip",
            "start mirrored=$mirrorFlipped view=(${viewWidth}x$viewHeight) " +
                "crop=(${cropRect.left},${cropRect.top},${cropRect.right},${cropRect.bottom})",
        )
        motionAnimator = ValueAnimator.ofFloat(0f, 180f).apply {
            duration = 420L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { animator ->
                val angle = animator.animatedValue as Float
                camera.save()
                camera.rotateY(angle)
                val cameraMatrix = Matrix()
                camera.getMatrix(cameraMatrix)
                camera.restore()
                cameraMatrix.preTranslate(-cx, -cy)
                cameraMatrix.postTranslate(cx, cy)

                // 先应用本次翻转，再叠加当前已经存在的镜像，保证连续点击不跳变。
                val post = Matrix()
                post.setConcat(cameraMatrix, currentMirror)
                emitPreviewPost(post)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    mirrorFlipped = !mirrorFlipped
                    emitPreviewPost(if (mirrorFlipped) mirrorScreenMatrix() else null)
                    // 导出只翻转最终 NDC 的 x，不改变裁剪框、宽高比和分辨率。
                    emitMatrix()
                    invalidate()
                    Log.i(
                        "MirrorFlip",
                        "end mirrored=$mirrorFlipped crop=(${cropRect.left},${cropRect.top}," +
                            "${cropRect.right},${cropRect.bottom})",
                    )
                }
            })
            start()
        }
    }

    private fun mirrorScreenMatrix(): Matrix = Matrix().apply {
        setScale(-1f, 1f, viewWidth / 2f, viewHeight / 2f)
    }

    /**
     * 裁剪框显示在屏幕上是未镜像的；纹理经过镜像后，框内实际对应的
     * 基础纹理区域是 D^-1 * M * D * cropRect。
     *
     * 提交裁剪和导出都必须用这个区域，否则镜像后拖动裁剪框会选中
     * 相反方向的内容，居中也会反方向。
     */
    private fun selectionCropRect(): RectF {
        val result = RectF(cropRect)
        if (!mirrorFlipped) return result
        val display = displayMatrix()
        val inverse = Matrix()
        if (!display.invert(inverse)) return result
        val temp = Matrix()
        temp.setConcat(inverse, mirrorScreenMatrix())
        val toBase = Matrix()
        toBase.setConcat(temp, display)
        toBase.mapRect(result)
        Log.d(
            "CropMirrorMap",
            "crop=(${cropRect.left},${cropRect.top},${cropRect.right},${cropRect.bottom}) " +
                "selection=(${result.left},${result.top},${result.right},${result.bottom}) " +
                "rot=$textureRotation mirror=$mirrorFlipped",
        )
        return result
    }

    /**
     * 把屏幕像素空间的 3x3 后置矩阵转换成 NDC 4x4。
     * NDC: x = 2x/W - 1, y = 1 - 2y/H。
     */
    private fun emitPreviewPost(screen: Matrix?) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val ndc = if (screen == null) {
            null
        } else {
            val toNdc = Matrix().apply {
                setValues(
                    floatArrayOf(
                        2f / viewWidth, 0f, -1f,
                        0f, -2f / viewHeight, 1f,
                        0f, 0f, 1f,
                    )
                )
            }
            val fromNdc = Matrix()
            if (!toNdc.invert(fromNdc)) return
            val temp = Matrix()
            temp.setConcat(toNdc, screen)
            val combined = Matrix()
            combined.setConcat(temp, fromNdc)
            val v = FloatArray(9)
            combined.getValues(v)
            FloatArray(16).apply {
                this[0] = v[0]
                this[1] = v[3]
                this[3] = v[6]
                this[4] = v[1]
                this[5] = v[4]
                this[7] = v[7]
                this[10] = 1f
                this[12] = v[2]
                this[13] = v[5]
                this[15] = v[8]
            }
        }
        Log.d(
            "MirrorFlip",
            "post=${ndc?.joinToString() ?: "null"} mirrored=$mirrorFlipped",
        )
        onPreviewPostTransformChanged?.invoke(ndc)
    }

    private fun cancelMotion() {
        motionAnimator?.cancel()
        motionAnimator = null
        // 取消翻转动画时回到已经提交的镜像状态，避免停在透视中间帧。
        emitPreviewPost(if (mirrorFlipped) mirrorScreenMatrix() else null)
    }

    private fun fitRotatedContentToPreview() {
        val b = contentBounds(screenMatrix)
        val width = (b[2] - b[0]).coerceAtLeast(1f)
        val height = (b[3] - b[1]).coerceAtLeast(1f)
        val centerX = (b[0] + b[2]) / 2f
        val centerY = (b[1] + b[3]) / 2f
        val inset = 10f * resources.displayMetrics.density
        val maxWidth = (viewWidth - 2f * inset).coerceAtLeast(1f)
        val maxHeight = (viewHeight - 2f * inset).coerceAtLeast(1f)
        val factor = min(maxWidth / width, maxHeight / height).coerceAtMost(1f)
        if (factor < 0.999f) {
            screenMatrix.postScale(factor, factor, centerX, centerY)
        }
        centerContentInView()
    }

    private fun centerContentInView() {
        val b = contentBounds(screenMatrix)
        val centerX = (b[0] + b[2]) / 2f
        val centerY = (b[1] + b[3]) / 2f
        screenMatrix.postTranslate(
            viewWidth / 2f - centerX,
            viewHeight / 2f - centerY,
        )
    }

    private fun fitCropToVisibleContent() {
        val b = contentBounds(screenMatrix)
        val edge = 0f
        val left = (b[0] + edge).coerceAtLeast(0f)
        val top = (b[1] + edge).coerceAtLeast(0f)
        val right = (b[2] - edge).coerceAtMost(viewWidth.toFloat())
        val bottom = (b[3] - edge).coerceAtMost(viewHeight.toFloat())
        if (right - left > 2f && bottom - top > 2f) {
            cropRect.set(left, top, right, bottom)
        }
    }

    private fun currentScale(): Float {
        screenMatrix.getValues(matrixValues)
        return hypot(matrixValues[0], matrixValues[3]).coerceAtLeast(0.0001f)
    }

    fun cropAspect(): Float {
        if (cropRect.width() <= 0f || cropRect.height() <= 0f) return 1f
        val w = cropRect.width()
        val h = cropRect.height()
        val deg = (displayRotation % 360f).toInt()
        return if (deg == 90 || deg == 270) h / w else w / h
    }

    fun hideCropFrame() {
        cropFrameVisible = false
        invalidate()
    }

    private fun toTextureDelta(dx: Float, dy: Float): FloatArray {
        if (textureRotation == 0f) return floatArrayOf(dx, dy)
        val rad = Math.toRadians(textureRotation.toDouble())
        val c = kotlin.math.cos(rad).toFloat()
        val sn = kotlin.math.sin(rad).toFloat()
        return floatArrayOf(
            (dx * c - dy * sn) / textureRotationScale,
            (dx * sn + dy * c) / textureRotationScale,
        )
    }

    fun setTextureRotation(degrees: Int, scale: Float = 1f) {
        textureRotation = ((degrees % 360) + 360) % 360f
        textureRotationScale = scale.coerceIn(0.01f, 10f)
        displayRotation = textureRotation
        // 裁剪框必须跟随纹理自己的渲染缩放，而不是按裁剪框尺寸重新适配预览。
        // 裁剪框只是纹理上的一个选区：先裁剪后旋转时 cropRect 已小于完整内容，
        // 如果再按 cropRect 的旋转包围盒算一次 fit，裁剪框会被放大到预览尺寸，
        // 和按完整视频缩放的纹理对不上，框内就会露出黑边。
        displayScale = textureRotationScale
        cropFrameVisible = true
        Log.i(
            "RotFrame",
            "rot=$textureRotation textureScale=$textureRotationScale displayScale=$displayScale " +
                "crop=(${cropRect.left},${cropRect.top},${cropRect.right},${cropRect.bottom}) " +
                "view=(${viewWidth}x${viewHeight}) content=($contentWidth x $contentHeight)",
        )
        // 旋转同时改变了导出宽高比和导出矩阵，必须立即重新发射；
        // 只 invalidate 只会重画裁剪框，导出仍会停留在旋转前的状态。
        emitMatrix()
        invalidate()
    }

    fun animateRotation90() {
        if (!initialized) return
        displayAnimator?.cancel()
        cropFrameVisible = false
        val bounds = contentBounds(screenMatrix)
        val cx = viewWidth / 2f
        val cy = viewHeight / 2f
        val rotated = CropTransformSdk.rotatedBounds(
            bounds[0], bounds[1], bounds[2], bounds[3], cx, cy, -90f,
        )
        val targetScale = min(
            viewWidth / (rotated[2] - rotated[0]).coerceAtLeast(1f),
            viewHeight / (rotated[3] - rotated[1]).coerceAtLeast(1f),
        ).coerceAtMost(1f)
        val fromRotation = displayRotation
        val fromScale = displayScale
        displayAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedValue as Float
                displayRotation = fromRotation - 90f * t
                displayScale = fromScale + (targetScale - fromScale) * t
                emitMatrix()
                invalidate()
            }
            start()
        }
    }

    private fun displayMatrix(scale: Float = displayScale): Matrix {
        // buildRotationMatrix 的 +degrees 对应屏幕逆时针旋转，和 TextureRenderer
        // 的旋转方向一致。这里必须传 +displayRotation：传 -displayRotation 会让
        // 裁剪框与纹理反向旋转，拖动裁剪框上边实际裁掉的是纹理下边。
        val values = CropTransformSdk.buildRotationMatrix(
            centerX = viewWidth / 2f,
            centerY = viewHeight / 2f,
            degrees = displayRotation,
            scale = scale,
        )
        return Matrix().apply { setValues(values) }
    }

    private fun toBase(x: Float, y: Float): FloatArray {
        val inv = Matrix()
        if (!displayMatrix().invert(inv)) return floatArrayOf(x, y)
        val p = floatArrayOf(x, y)
        inv.mapPoints(p)
        return p
    }

    fun reset() {
        if (!initialized) return
        cancelMotion()
        settleAnimator?.cancel()
        displayAnimator?.cancel()
        screenMatrix.setValues(initialStateMatrix)
        cropRect.set(initialStateCrop)
        contentLeft = initialStateContentLeft
        contentTop = initialStateContentTop
        contentWidth = initialStateContentWidth
        contentHeight = initialStateContentHeight
        displayRotation = 0f
        displayScale = 1f
        gestureStartScale = 1f
        mirrorFlipped = false
        onPreviewPostTransformChanged?.invoke(null)
        baseMatrix.set(screenMatrix)
        baseScale = currentScale()
        emitMatrix()
        invalidate()
    }

    private fun resetInternal() {
        val videoAspect = videoWidth.toFloat() / videoHeight
        val viewAspect = viewWidth.toFloat() / viewHeight
        if (videoAspect > viewAspect) {
            contentWidth = viewWidth.toFloat()
            contentHeight = viewWidth / videoAspect
        } else {
            contentHeight = viewHeight.toFloat()
            contentWidth = viewHeight * videoAspect
        }
        contentLeft = (viewWidth - contentWidth) / 2f
        contentTop = (viewHeight - contentHeight) / 2f

        screenMatrix.reset()
        // content NDC -> 灞忓箷鍍忕礌锛泍 杞寸炕杞垚 Android 鐨勫悜涓嬪潗鏍囥€?
        screenMatrix.setScale(contentWidth / 2f, -contentHeight / 2f)
        screenMatrix.postTranslate(contentLeft + contentWidth / 2f, contentTop + contentHeight / 2f)

        cropRect.set(
            contentLeft,
            contentTop,
            contentLeft + contentWidth,
            contentTop + contentHeight,
        )
        cropDrawRotation = 0f
        displayAnimator?.cancel()
        displayRotation = 0f
        displayScale = 1f
        cropFrameVisible = true
        screenMatrix.getValues(initialStateMatrix)
        initialStateCrop.set(cropRect)
        initialStateContentLeft = contentLeft
        initialStateContentTop = contentTop
        initialStateContentWidth = contentWidth
        initialStateContentHeight = contentHeight
        gestureStartScale = 1f
        baseMatrix.set(screenMatrix)
        baseScale = currentScale()
        orientationQuarterTurns = 0
        motionAnimator?.cancel()
        motionAnimator = null
        mirrorFlipped = false
        onPreviewPostTransformChanged?.invoke(null)
    }

    /**
 * 遮罩 = 整个预览区 - 裁剪框旋转后的精确四边形。
 *
 * 不能用 mapRect 的轴对齐包围盒当洞：裁剪框旋转后包围盒会比框大，
 * 框外四个角就会漏出纹理。这里直接映射四个角，再用 EVEN_ODD 填充，
 * 旋转、镜像、裁剪框贴边时都能覆盖整个预览区。
 */
    private fun drawCropMask(canvas: Canvas) {
        cropCornerPoints[0] = cropRect.left
        cropCornerPoints[1] = cropRect.top
        cropCornerPoints[2] = cropRect.right
        cropCornerPoints[3] = cropRect.top
        cropCornerPoints[4] = cropRect.right
        cropCornerPoints[5] = cropRect.bottom
        cropCornerPoints[6] = cropRect.left
        cropCornerPoints[7] = cropRect.bottom
        displayMatrix().mapPoints(cropCornerPoints)

        cropPath.reset()
        cropPath.moveTo(cropCornerPoints[0], cropCornerPoints[1])
        cropPath.lineTo(cropCornerPoints[2], cropCornerPoints[3])
        cropPath.lineTo(cropCornerPoints[4], cropCornerPoints[5])
        cropPath.lineTo(cropCornerPoints[6], cropCornerPoints[7])
        cropPath.close()

        maskPath.reset()
        maskPath.fillType = Path.FillType.EVEN_ODD
        maskPath.addRect(
            0f,
            0f,
            viewWidth.toFloat(),
            viewHeight.toFloat(),
            Path.Direction.CW,
        )
        maskPath.addPath(cropPath)
        canvas.drawPath(maskPath, maskPaint)

        val signature = cropCornerPoints.joinToString()
        if (signature != lastMaskLog) {
            lastMaskLog = signature
            Log.d(
                "CropMask",
                "view=(${viewWidth}x$viewHeight) crop=(${cropRect.left},${cropRect.top}," +
                    "${cropRect.right},${cropRect.bottom}) display=$signature " +
                    "rot=$textureRotation mirror=$mirrorFlipped",
            )
        }
    }

    private fun emitMatrix() {
        if (!initialized) return
        Log.i(
            "CropExport",
            "crop=${cropRect.left},${cropRect.top},${cropRect.right},${cropRect.bottom} " +
                "content=${contentLeft},${contentTop},${contentWidth},${contentHeight} " +
                "aspect=${cropAspect()}",
        )
        screenMatrix.getValues(matrixValues)
        // 导出只使用旋转，不使用预览裁剪框的 displayScale。
        // displayScale 是为了把完整视频缩进预览；导出时 cropRect 已经被
        // buildCropScreenMatrix 拉伸到完整输出，再乘一次缩放会在四周留下黑边。
        val exportRotationValues = FloatArray(9)
        displayMatrix(1f).getValues(exportRotationValues)
        val exportCrop = selectionCropRect()
        val exportValues = if (
            exportCrop.width() > 1f &&
            exportCrop.height() > 1f &&
            contentWidth > 1f &&
            contentHeight > 1f
        ) {
            CropTransformSdk.buildCropScreenMatrix(
                base = matrixValues,
                contentLeft = contentLeft,
                contentTop = contentTop,
                contentWidth = contentWidth,
                contentHeight = contentHeight,
                cropLeft = exportCrop.left,
                cropTop = exportCrop.top,
                cropRight = exportCrop.right,
                cropBottom = exportCrop.bottom,
            )
        } else {
            matrixValues.copyOf()
        }
        val rotatedExportValues = CropTransformSdk.multiplyMatrix(exportValues, exportRotationValues)

        // screenMatrix 杈撳叆鏄?content NDC锛岃緭鍑烘槸 view 鍍忕礌锛?
        // 杩欓噷鎹㈢畻涓?content-relative NDC锛孲DK 鍐嶆寜瑙嗛瀹介珮姣斿仛 letterbox銆?
        // 淇濈暀 3x3 perspective 鍒嗛噺 m6/m7锛屾敮鎸?Camera 3D 缈昏浆銆?
        val rotatedContentWidth = if (textureRotation % 180f == 0f) {
            contentWidth
        } else {
            contentHeight
        }
        val rotatedContentHeight = if (textureRotation % 180f == 0f) {
            contentHeight
        } else {
            contentWidth
        }
        // 90/270 rotates the content box; NDC normalization must use the
        // rotated dimensions or the exported frame gets black bands.
        val sx = 2f / rotatedContentWidth
        val sy = -2f / rotatedContentHeight
        // 鍐呭鐭╁舰鐩稿 viewport 鐨勫綊涓€鍖栧亸绉伙紝鍙備笌閫忚鐭╅樀鐨?w 鍒嗛噺鎹㈢畻銆?
        // Rotated content box stays centered on the viewport.
        val leftTerm = viewWidth / rotatedContentWidth
        val topTerm = viewHeight / rotatedContentHeight
        ndcMatrix.fill(0f)
        ndcMatrix[0] = sx * rotatedExportValues[0] - leftTerm * rotatedExportValues[6]
        ndcMatrix[4] = sx * rotatedExportValues[1] - leftTerm * rotatedExportValues[7]
        ndcMatrix[12] = sx * rotatedExportValues[2] - leftTerm * rotatedExportValues[8]
        ndcMatrix[1] = sy * rotatedExportValues[3] + topTerm * rotatedExportValues[6]
        ndcMatrix[5] = sy * rotatedExportValues[4] + topTerm * rotatedExportValues[7]
        ndcMatrix[13] = topTerm * rotatedExportValues[8] + sy * rotatedExportValues[5]
        ndcMatrix[3] = rotatedExportValues[6]
        ndcMatrix[7] = rotatedExportValues[7]
        ndcMatrix[15] = rotatedExportValues[8]

        // 镜像只翻转最终输出的 x（围绕输出中心），不改变 cropRect、
        // 宽高比或导出分辨率；裁剪框仍是唯一的取景依据。
        if (mirrorFlipped) {
            ndcMatrix[0] = -ndcMatrix[0]
            ndcMatrix[4] = -ndcMatrix[4]
            ndcMatrix[12] = -ndcMatrix[12]
        }
        Log.i(
            "MirrorExport",
            "mirrored=$mirrorFlipped crop=(${cropRect.left},${cropRect.top}," +
                "${cropRect.right},${cropRect.bottom}) " +
                "selection=(${exportCrop.left},${exportCrop.top}," +
                "${exportCrop.right},${exportCrop.bottom}) ndc=${ndcMatrix.joinToString()}",
        )
        onMatrixChanged?.invoke(ndcMatrix.copyOf())

        // 导出尺寸按裁剪框实际覆盖的源像素计算，旋转时宽高互换。
        // 否则完整竖屏视频旋转 90° 后会按源短边编码成 1080x606。
        if (videoWidth > 0 && videoHeight > 0 &&
            contentWidth > 0f && contentHeight > 0f &&
            cropRect.width() > 1f && cropRect.height() > 1f
        ) {
            val cropPixelWidth = cropRect.width() / contentWidth * videoWidth
            val cropPixelHeight = cropRect.height() / contentHeight * videoHeight
            val rawWidth: Float
            val rawHeight: Float
            if (textureRotation % 180f == 0f) {
                rawWidth = cropPixelWidth
                rawHeight = cropPixelHeight
            } else {
                rawWidth = cropPixelHeight
                rawHeight = cropPixelWidth
            }
            fun even(value: Float): Int =
                (value.roundToInt() / 2 * 2).coerceAtLeast(2)
            onExportSizeChanged?.invoke(even(rawWidth), even(rawHeight))
        }

        // 预览使用完整 SurfaceView viewport；这里单独生成 full-viewport NDC 矩阵。
        val previewScreenValues = matrixValues
        val pv = FloatArray(16)
        val pxs = 2f / viewWidth
        val pys = -2f / viewHeight
        pv[0] = pxs * previewScreenValues[0] - previewScreenValues[6]
        pv[4] = pxs * previewScreenValues[1] - previewScreenValues[7]
        pv[12] = pxs * previewScreenValues[2] - previewScreenValues[8]
        pv[1] = pys * previewScreenValues[3] + previewScreenValues[6]
        pv[5] = pys * previewScreenValues[4] + previewScreenValues[7]
        pv[13] = previewScreenValues[8] + pys * previewScreenValues[5]
        pv[3] = previewScreenValues[6]
        pv[7] = previewScreenValues[7]
        pv[10] = 1f
        pv[15] = previewScreenValues[8]
        Log.d(
            "MatrixDump",
            "rot=$textureRotation screen=${matrixValues.joinToString()} " +
                "content=($contentLeft,$contentTop,$contentWidth,$contentHeight) " +
                "crop=(${cropRect.left},${cropRect.top},${cropRect.right},${cropRect.bottom}) " +
                "pv=${pv.joinToString()}",
        )
        onPreviewMatrixChanged?.invoke(pv)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!initialized) return
        if (!cropFrameVisible) return
        drawCropMask(canvas)
        canvas.save()
        canvas.concat(displayMatrix())

        // 逻辑裁剪框保持与视频纹理边缘重合；只把描边画在边缘内侧，避免被 View 裁掉。
        val strokeInset = cropPaint.strokeWidth / 2f
        canvas.drawRect(
            cropRect.left + strokeInset,
            cropRect.top + strokeInset,
            cropRect.right - strokeInset,
            cropRect.bottom - strokeInset,
            cropPaint,
        )
        val r = 12f
        fun handle(x: Float, y: Float) {
            canvas.drawCircle(
                x.coerceIn(r, viewWidth - r),
                y.coerceIn(r, viewHeight - r),
                r,
                handlePaint,
            )
        }
        handle(cropRect.left, cropRect.top)
        handle(cropRect.right, cropRect.top)
        handle(cropRect.left, cropRect.bottom)
        handle(cropRect.right, cropRect.bottom)
        handle(cropRect.centerX(), cropRect.top)
        handle(cropRect.centerX(), cropRect.bottom)
        handle(cropRect.left, cropRect.centerY())
        handle(cropRect.right, cropRect.centerY())
        canvas.restore()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!initialized) return false
        if (velocityTracker == null) {
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(event)
        settleAnimator?.cancel()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pinchGestureActive = false
                val p = toBase(event.x, event.y)
                lastX = p[0]
                lastY = p[1]
                lastScreenX = event.x
                lastScreenY = event.y
                gestureStartScale = currentScale()
                gestureStartMatrix.set(screenMatrix)
                activeHandle = findHandle(p[0], p[1])
                mode = if (activeHandle >= 0) Mode.CROP else Mode.TRANSFORM
                if (mode == Mode.CROP) {
                    cropPreviewBase.set(screenMatrix)
                    cropPreviewStartRect.set(cropRect)
                    val b = contentBounds(screenMatrix)
                    cropBoundsAtDragStart.set(b[0], b[1], b[2], b[3])
                }
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (mode == Mode.TRANSFORM && event.pointerCount >= 2) {
                    pinchGestureActive = true
                    gestureStartScale = currentScale()
                    gestureStartMatrix.set(screenMatrix)
                    lastDistance = distance(event)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.CROP) {
                    // 拖动裁剪框时不移动纹理，避免纹理和裁剪框错位；
                    // 抬手后统一按选中区域等比缩放到预览中心。
                    val p = toBase(event.x, event.y)
                    moveCrop(p[0], p[1])
                } else if (event.pointerCount >= 2) {
                    val rawFocusX = focusX(event)
                    val rawFocusY = focusY(event)
                    // 镜像后屏幕 x 的方向反转；先把焦点映射回纹理坐标，
                    // 再围绕正确焦点缩放，否则放大会从错的位置开始。
                    val focusDx = if (mirrorFlipped) {
                        viewWidth / 2f - rawFocusX
                    } else {
                        rawFocusX - viewWidth / 2f
                    }
                    val focusDelta = toTextureDelta(
                        focusDx,
                        rawFocusY - viewHeight / 2f,
                    )
                    val focusX = viewWidth / 2f + focusDelta[0]
                    val focusY = viewHeight / 2f + focusDelta[1]
                    Log.d(
                        "PinchDump",
                        "raw=($rawFocusX,$rawFocusY) local=($focusX,$focusY) " +
                            "rot=$textureRotation scale=$textureRotationScale mirror=$mirrorFlipped",
                    )
                    val distance = distance(event)
                    if (lastDistance > 0f) {
                        val rawFactor = distance / lastDistance
                        val factor = rawFactor.coerceAtLeast(0.05f)
                        screenMatrix.postScale(factor, factor, focusX, focusY)
                    }
                    lastDistance = distance
                } else {
                    val rawDx = event.x - lastScreenX
                    val rawDy = event.y - lastScreenY
                    // 镜像后纹理视觉 x 反向，手指右滑需要给基础矩阵反向平移。
                    val panDx = if (mirrorFlipped) -rawDx else rawDx
                    val local = toTextureDelta(panDx, rawDy)
                    val dx = local[0]
                    val dy = local[1]
                    Log.d(
                        "RotPan",
                        "raw=($rawDx,$rawDy) local=($dx,$dy) rot=$textureRotation mirror=$mirrorFlipped",
                    )
                    screenMatrix.postTranslate(dx, dy)
                    lastScreenX = event.x
                    lastScreenY = event.y
                }
                emitMatrix()
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 鎶捣涓€鎸囧悗锛岄噸鏂板缓绔嬪崟鎸囨嫋鍔ㄥ熀鍑嗐€?
                if (event.pointerCount >= 2) {
                    lastDistance = 0f
                    val remaining = if (event.actionIndex == 0) 1 else 0
                    lastX = event.getX(remaining)
                    lastY = event.getY(remaining)
                    lastScreenX = event.getX(remaining)
                    lastScreenY = event.getY(remaining)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val vx = velocityTracker?.let {
                    it.computeCurrentVelocity(1000)
                    it.xVelocity
                } ?: 0f
                val vy = velocityTracker?.let {
                    it.computeCurrentVelocity(1000)
                    it.yVelocity
                } ?: 0f
                val wasCrop = mode == Mode.CROP
                mode = Mode.NONE
                activeHandle = -1
                if (wasCrop) {
                    commitCropPreview()
                } else {
                    settle(vx, vy)
                    pinchGestureActive = false
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (mode == Mode.CROP) {
                    screenMatrix.set(cropPreviewBase)
                    cropRect.set(cropPreviewStartRect)
                    emitMatrix()
                    invalidate()
                }
                mode = Mode.NONE
                activeHandle = -1
                if (mode != Mode.CROP) settle(0f, 0f)
                return true
            }
        }
        return true
    }

    /**
     * 鎵嬪娍缁撴潫鍚庢妸瑙嗛鍐呭鎷夊洖瑁佸壀妗嗗唴銆?
     *
     * 绾︽潫锛氳棰戝唴瀹圭殑鍖呭洿鐩掑繀椤昏鐩?cropRect銆?
     * 濡傛灉缂╂斁鍚庡唴瀹瑰昂瀵镐笉瓒筹紝鍏堝洿缁曡鍓涓績鏀惧ぇ鍒板垰濂借鐩栵紱
     * 鍐嶆寜鏈€杩戣竟淇浣嶇Щ锛屾渶鍚庣敤鍑忛€熷姩鐢诲洖寮广€?
     */
    private fun updateCropPreview() {
        if (cropRect.width() <= 1f || cropRect.height() <= 1f) return
        val base = FloatArray(9)
        cropPreviewBase.getValues(base)
        screenMatrix.setValues(
            CropTransformSdk.buildCropScreenMatrix(
                base = base,
                contentLeft = 0f,
                contentTop = 0f,
                contentWidth = viewWidth.toFloat(),
                contentHeight = viewHeight.toFloat(),
                cropLeft = cropRect.left,
                cropTop = cropRect.top,
                cropRight = cropRect.right,
                cropBottom = cropRect.bottom,
            )
        )
        emitMatrix()
        invalidate()
    }

    private fun commitCropPreview() {
        // 与 CSDN CropView.animateCropToCenter 对齐：
        // 拖动期间纹理不变；抬手后纹理等比缩放，并把裁剪框内容移动到预览中心。
        if (cropRect.width() <= 1f || cropRect.height() <= 1f) return
        // 镜像后屏幕裁剪框对应的基础纹理区域不是 cropRect 本身；
        // 居中必须围绕 selection 的中心，否则会朝相反方向回弹。
        val selection = selectionCropRect()
        val k = min(
            contentWidth / selection.width(),
            contentHeight / selection.height(),
        )
        val targetScaleMatrix = Matrix(screenMatrix)
        targetScaleMatrix.postScale(k, k, selection.centerX(), selection.centerY())
        targetScaleMatrix.postTranslate(
            viewWidth / 2f - selection.centerX(),
            viewHeight / 2f - selection.centerY(),
        )
        val targetCropWidth = selection.width() * k
        val targetCropHeight = selection.height() * k
        Log.i(
            "CropCommit",
            "mirror=$mirrorFlipped crop=(${cropRect.left},${cropRect.top}," +
                "${cropRect.right},${cropRect.bottom}) selection=(${selection.left}," +
                "${selection.top},${selection.right},${selection.bottom}) k=$k",
        )
        val targetCrop = RectF(
            viewWidth / 2f - targetCropWidth / 2f,
            viewHeight / 2f - targetCropHeight / 2f,
            viewWidth / 2f + targetCropWidth / 2f,
            viewHeight / 2f + targetCropHeight / 2f,
        )
        val startValues = FloatArray(9)
        screenMatrix.getValues(startValues)
        val targetValues = FloatArray(9)
        targetScaleMatrix.getValues(targetValues)
        val startCrop = RectF(cropRect)
        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedValue as Float
                screenMatrix.setValues(
                    FloatArray(9) { i -> startValues[i] + (targetValues[i] - startValues[i]) * t }
                )
                cropRect.set(
                    startCrop.left + (targetCrop.left - startCrop.left) * t,
                    startCrop.top + (targetCrop.top - startCrop.top) * t,
                    startCrop.right + (targetCrop.right - startCrop.right) * t,
                    startCrop.bottom + (targetCrop.bottom - startCrop.bottom) * t,
                )
                emitMatrix()
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    screenMatrix.setValues(targetValues)
                    cropRect.set(targetCrop)
                    emitMatrix()
                    invalidate()
                }
            })
            start()
        }
    }

    private fun centerCropAndVideo() {
        val dx = viewWidth / 2f - cropRect.centerX()
        val dy = viewHeight / 2f - cropRect.centerY()
        if (abs(dx) < 0.5f && abs(dy) < 0.5f) return
        cropRect.offset(dx, dy)
        screenMatrix.postTranslate(dx, dy)
        emitMatrix()
        invalidate()
    }

    private fun animateMatrixTo(target: Matrix, durationMs: Long) {
        val start = FloatArray(9)
        val end = FloatArray(9)
        screenMatrix.getValues(start)
        target.getValues(end)
        settleAnimator?.cancel()
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedValue as Float
                screenMatrix.setValues(
                    FloatArray(9) { index -> start[index] + (end[index] - start[index]) * t }
                )
                emitMatrix()
                invalidate()
            }
            start()
        }
    }

    private fun settle(velocityX: Float, velocityY: Float) {
        if (!initialized || cropRect.width() <= 0f || cropRect.height() <= 0f) return
        if (!cropFrameVisible) {
            val scaleNow = currentScale()
            if (pinchGestureActive && scaleNow <= baseScale + 0.001f) {
                animateMatrixTo(baseMatrix, 220L)
            } else {
                // 旋转状态下裁剪框隐藏，没有裁剪边界可吸附；
                // 单指/缩放松手统一回弹到本次手势开始位置。
                animateMatrixTo(gestureStartMatrix, 220L)
            }
            return
        }
        val currentBounds = contentBounds(screenMatrix)
        val width = currentBounds[2] - currentBounds[0]
        val height = currentBounds[3] - currentBounds[1]
        if (width <= 0f || height <= 0f) return

        val currentScale = currentScale()

        // 参考 CropView.bounceBackToValidPosition：
        // 1) 保证图片至少回到基准大小，并且覆盖裁剪框；
        // 2) 只对真正越界的边做贴边，不按速度无条件吸附到另一边。
        val targetMatrix = Matrix(screenMatrix)
        val baseFactor = max(
            contentWidth / width,
            contentHeight / height,
        ).coerceAtLeast(1f)
        val coverFactor = max(
            cropRect.width() / width,
            cropRect.height() / height,
        ).coerceAtLeast(1f)
        val factor = max(baseFactor, coverFactor)
        if (factor > 1.001f) {
            targetMatrix.postScale(
                factor,
                factor,
                cropRect.centerX(),
                cropRect.centerY(),
            )
        }

        val targetBounds = contentBounds(targetMatrix)
        val targetWidth = targetBounds[2] - targetBounds[0]
        val targetHeight = targetBounds[3] - targetBounds[1]
        var dx = 0f
        var dy = 0f

        if (targetWidth >= cropRect.width()) {
            if (targetBounds[0] > cropRect.left) {
                dx = cropRect.left - targetBounds[0]
            } else if (targetBounds[2] < cropRect.right) {
                dx = cropRect.right - targetBounds[2]
            }
        } else {
            if (targetBounds[0] < cropRect.left) {
                dx = cropRect.left - targetBounds[0]
            } else if (targetBounds[2] > cropRect.right) {
                dx = cropRect.right - targetBounds[2]
            }
        }

        if (targetHeight >= cropRect.height()) {
            if (targetBounds[1] > cropRect.top) {
                dy = cropRect.top - targetBounds[1]
            } else if (targetBounds[3] < cropRect.bottom) {
                dy = cropRect.bottom - targetBounds[3]
            }
        } else {
            if (targetBounds[1] < cropRect.top) {
                dy = cropRect.top - targetBounds[1]
            } else if (targetBounds[3] > cropRect.bottom) {
                dy = cropRect.bottom - targetBounds[3]
            }
        }

        val needsScale = factor > 1.001f
        if (!needsScale && abs(dx) < 0.5f && abs(dy) < 0.5f) {
            return
        }
        targetMatrix.postTranslate(dx, dy)

        screenMatrix.getValues(startValues)
        targetMatrix.getValues(targetValues)
        val distance = hypot(
            (velocityX / 1000f) + (targetValues[2] - startValues[2]),
            (velocityY / 1000f) + (targetValues[5] - startValues[5]),
        )
        val duration = (180 + distance.toInt().coerceAtMost(120)).toLong()
        settleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator()
            addUpdateListener { animator ->
                val fraction = animator.animatedValue as Float
                for (index in 0 until 9) {
                    matrixValues[index] =
                        startValues[index] +
                            (targetValues[index] - startValues[index]) * fraction
                }
                screenMatrix.setValues(matrixValues)
                emitMatrix()
                invalidate()
            }
            start()
        }
    }

    private fun contentBounds(matrix: Matrix): FloatArray {
        cornerPoints[0] = -1f; cornerPoints[1] = -1f
        cornerPoints[2] = 1f; cornerPoints[3] = -1f
        cornerPoints[4] = -1f; cornerPoints[5] = 1f
        cornerPoints[6] = 1f; cornerPoints[7] = 1f
        matrix.mapPoints(cornerPoints)
        return floatArrayOf(
            min(min(cornerPoints[0], cornerPoints[2]), min(cornerPoints[4], cornerPoints[6])),
            min(min(cornerPoints[1], cornerPoints[3]), min(cornerPoints[5], cornerPoints[7])),
            max(max(cornerPoints[0], cornerPoints[2]), max(cornerPoints[4], cornerPoints[6])),
            max(max(cornerPoints[1], cornerPoints[3]), max(cornerPoints[5], cornerPoints[7])),
        )
    }

    private fun findHandle(x: Float, y: Float): Int {
        val candidates = floatArrayOf(
            cropRect.left, cropRect.top,
            cropRect.right, cropRect.top,
            cropRect.left, cropRect.bottom,
            cropRect.right, cropRect.bottom,
        )
        var best = -1
        var bestDistance = HANDLE_RADIUS
        for (i in 0 until 4) {
            val d = hypot(x - candidates[i * 2], y - candidates[i * 2 + 1])
            if (d < bestDistance) {
                bestDistance = d
                best = i
            }
        }
        if (best >= 0) return best

        // 四边 handle，命中优先级低于四角。
        val edgeSlop = HANDLE_RADIUS
        if (abs(x - cropRect.left) <= edgeSlop &&
            y in cropRect.top..cropRect.bottom) return 4
        if (abs(y - cropRect.top) <= edgeSlop &&
            x in cropRect.left..cropRect.right) return 5
        if (abs(x - cropRect.right) <= edgeSlop &&
            y in cropRect.top..cropRect.bottom) return 6
        if (abs(y - cropRect.bottom) <= edgeSlop &&
            x in cropRect.left..cropRect.right) return 7
        return -1
    }

    private fun moveCrop(x: Float, y: Float) {
        val b = cropBoundsAtDragStart
        val leftBound = if (b.isEmpty) contentLeft else b.left
        val rightBound = if (b.isEmpty) contentLeft + contentWidth else b.right
        val topBound = if (b.isEmpty) contentTop else b.top
        val bottomBound = if (b.isEmpty) contentTop + contentHeight else b.bottom
        val safeX = x.coerceIn(leftBound, rightBound)
        val safeY = y.coerceIn(topBound, bottomBound)
        when (activeHandle) {
            0 -> {
                cropRect.left = safeX.coerceAtMost(cropRect.right - MIN_CROP_SIZE)
                cropRect.top = safeY.coerceAtMost(cropRect.bottom - MIN_CROP_SIZE)
            }
            1 -> {
                cropRect.right = safeX.coerceAtLeast(cropRect.left + MIN_CROP_SIZE)
                cropRect.top = safeY.coerceAtMost(cropRect.bottom - MIN_CROP_SIZE)
            }
            2 -> {
                cropRect.left = safeX.coerceAtMost(cropRect.right - MIN_CROP_SIZE)
                cropRect.bottom = safeY.coerceAtLeast(cropRect.top + MIN_CROP_SIZE)
            }
            3 -> {
                cropRect.right = safeX.coerceAtLeast(cropRect.left + MIN_CROP_SIZE)
                cropRect.bottom = safeY.coerceAtLeast(cropRect.top + MIN_CROP_SIZE)
            }
            4 -> cropRect.left = safeX.coerceAtMost(cropRect.right - MIN_CROP_SIZE)
            5 -> cropRect.top = safeY.coerceAtMost(cropRect.bottom - MIN_CROP_SIZE)
            6 -> cropRect.right = safeX.coerceAtLeast(cropRect.left + MIN_CROP_SIZE)
            7 -> cropRect.bottom = safeY.coerceAtLeast(cropRect.top + MIN_CROP_SIZE)
        }
        clampCropToBounds(leftBound, topBound, rightBound, bottomBound)
        invalidate()
    }

    private fun clampCropToBounds(leftBound: Float, topBound: Float, rightBound: Float, bottomBound: Float) {
        val minSize = MIN_CROP_SIZE.coerceAtMost(rightBound - leftBound)
        if (cropRect.width() >= rightBound - leftBound) {
            cropRect.left = leftBound
            cropRect.right = rightBound
        } else {
            if (cropRect.left < leftBound) {
                cropRect.offset(leftBound - cropRect.left, 0f)
            }
            if (cropRect.right > rightBound) {
                cropRect.offset(rightBound - cropRect.right, 0f)
            }
        }
        if (cropRect.height() >= bottomBound - topBound) {
            cropRect.top = topBound
            cropRect.bottom = bottomBound
        } else {
            if (cropRect.top < topBound) {
                cropRect.offset(0f, topBound - cropRect.top)
            }
            if (cropRect.bottom > bottomBound) {
                cropRect.offset(0f, bottomBound - cropRect.bottom)
            }
        }
        if (cropRect.width() < minSize) cropRect.right = cropRect.left + minSize
        if (cropRect.height() < minSize) cropRect.bottom = cropRect.top + minSize
    }

    private fun distance(event: MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        return hypot(event.getX(1) - event.getX(0), event.getY(1) - event.getY(0))
    }

    private fun focusX(event: MotionEvent): Float {
        if (event.pointerCount < 2) return event.x
        return (event.getX(0) + event.getX(1)) / 2f
    }

    private fun focusY(event: MotionEvent): Float {
        if (event.pointerCount < 2) return event.y
        return (event.getY(0) + event.getY(1)) / 2f
    }
}
