package com.videopreview.sdk.preview

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 把解码器输出的一帧画到 SurfaceView 上。
 *
 * 这条链是：
 *   MediaCodec → Surface ① → SurfaceTexture → OES 纹理 → GL 四边形 → Surface ②
 *
 * 显示策略只有一种：
 * - 始终保持视频原始宽高比；
 * - 完整显示，不裁剪；
 * - 居中，四周留黑边；
 * - 不拉伸。
 *
 * 具体做法：
 * - 四边形永远是整个 NDC（-1..1）；
 * - 顶点数据放 VBO，顶点属性状态由 VAO 记录，每帧只 bind VAO + draw；
 * - 用 glViewport 把绘制区域限制成一个“按视频比例算出来的居中矩形”；
 * - 先清黑整个窗口，再在矩形里画，所以黑边自然出现。
 *
 * 线程约束：
 * 所有方法都必须由持有 EGLContext 的渲染线程调用。
 */
class TextureRenderer(
    private val eglCore: EglCore,
    private val fillViewport: Boolean = false,
    private val rotateGeometry: Boolean = false,
) {

    companion object {
        private const val TAG = "TextureRenderer"

        /** 每个顶点 2 个位置 + 2 个纹理坐标 */
        private const val VERTEX_COMPONENTS = 4
        private const val VERTEX_STRIDE_BYTES = VERTEX_COMPONENTS * 4
        private const val VERTEX_COUNT = 4

        private val IDENTITY_MATRIX = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )

        private const val VERTEX_SHADER = """#version 300 es
            uniform mat4 uTextureMatrix;
            uniform mat4 uTransform;
            uniform int uRotation;
            layout(location = 0) in vec4 aPosition;
            layout(location = 1) in vec4 aTextureCoordinate;
            out vec2 vTextureCoordinate;

            void main() {
                gl_Position = uTransform * aPosition;

                vec2 uv = (uTextureMatrix * aTextureCoordinate).xy;
                if (uRotation == 1) {
                    uv = vec2(uv.y, 1.0 - uv.x);
                } else if (uRotation == 2) {
                    uv = vec2(1.0 - uv.x, 1.0 - uv.y);
                } else if (uRotation == 3) {
                    uv = vec2(1.0 - uv.y, uv.x);
                }
                vTextureCoordinate = uv;
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            in vec2 vTextureCoordinate;
            uniform samplerExternalOES sTexture;
            out vec4 fragColor;

            void main() {
                fragColor = texture(sTexture, vTextureCoordinate);
            }
        """

        /** 位置（NDC）+ 纹理坐标，TRIANGLE_STRIP 的 4 个顶点 */
        private val QUAD_VERTICES = floatArrayOf(
            -1.0f, -1.0f, 0.0f, 0.0f,
            1.0f, -1.0f, 1.0f, 0.0f,
            -1.0f, 1.0f, 0.0f, 1.0f,
            1.0f, 1.0f, 1.0f, 1.0f
        )
    }

    private var program = 0
    private var vertexBufferId = 0
    private var vertexArrayId = 0
    private var textureId = 0

    private var textureMatrixLocation = -1
    private var transformLocation = -1
    private var rotationLocation = -1
    private var textureLocation = -1

    var surfaceTexture: SurfaceTexture? = null
        private set

    /** 给 MediaCodec 的写入端，也就是 Surface ① */
    var inputSurface: Surface? = null
        private set

    private val textureMatrix = FloatArray(16)
    private var transformMatrix: FloatArray? = null

    /**
     * 预览专用后置变换（NDC clip space）。
     *
     * 它在几何旋转之后应用，用于镜像翻转的透视动画：
     * final = postTransform * rotation * transform。
     * 导出不设置该矩阵，避免把预览的镜像透视带入编码。
     */
    private var postTransform: FloatArray? = null

    private var videoWidth = 0
    private var videoHeight = 0
    private var rotationSteps = 0
    private var rotationScale = 1f
    private var textureMatrixHasRotation = false

    /** 只用于日志，避免每帧刷屏 */
    private var lastSurfaceWidth = 0
    private var lastSurfaceHeight = 0
    private var lastDrawWidth = 0
    private var lastDrawHeight = 0

    init {
        uploadQuad()
        program = buildProgram()
        textureId = createExternalTexture()

        val surfaceTexture = SurfaceTexture(textureId)
        surfaceTexture.setDefaultBufferSize(16, 16)
        this.surfaceTexture = surfaceTexture
        inputSurface = Surface(surfaceTexture)

        Log.i(
            TAG,
            "渲染器初始化完成：program=$program, vao=$vertexArrayId, vbo=$vertexBufferId, texture=$textureId"
        )
    }

    /** 视频编码宽高（未旋转）。真正显示时会按 rotation 交换。 */
    fun setVideoSize(width: Int, height: Int) {
        if (width == videoWidth && height == videoHeight) {
            return
        }
        videoWidth = width
        videoHeight = height
        if (width > 0 && height > 0) {
            surfaceTexture?.setDefaultBufferSize(width, height)
        }
        Log.i(TAG, "视频尺寸：${width}x$height")
    }

    /**
     * 设置 content-relative NDC 变换矩阵。
     * null 表示恢复 SDK 默认的完整居中显示。
     */
    fun setTransform(matrix: FloatArray?) {
        if (matrix != null && matrix.size != 16) {
            throw IllegalArgumentException("transform matrix must be 16 floats")
        }
        transformMatrix = matrix?.copyOf()
    }

    /** 预览后置 NDC 变换；null 表示不做镜像/透视。 */
    fun setPostTransform(matrix: FloatArray?) {
        if (matrix != null && matrix.size != 16) {
            throw IllegalArgumentException("post transform matrix must be 16 floats")
        }
        postTransform = matrix?.copyOf()
        Log.i(TAG, "后置变换：${postTransform?.joinToString() ?: "null"}")
    }

    /** 容器里的旋转角，只取 0/90/180/270。 */
    fun setRotation(degrees: Int, scale: Float = 1f) {
        rotationScale = scale.coerceIn(0.01f, 10f)
        val steps = ((degrees / 90) % 4 + 4) % 4
        if (steps == rotationSteps) {
            return
        }
        rotationSteps = steps
        Log.i(TAG, "视频旋转：${steps * 90}°")
    }

    /**
     * 画一帧到窗口面。
     *
     * 顺序不能换：
     * makeCurrent → updateTexImage → getTransformMatrix
     * → 清黑 → 算居中视口 → 画四边形 → 时间戳 → swap
     */
    fun drawFrame(windowSurface: EGLSurface) {
        drawFrame(windowSurface, null)
    }

    fun drawFrame(windowSurface: EGLSurface, presentationTimeNs: Long?) {
        renderFrame(windowSurface, updateTexture = true, presentationTimeNs)
    }

    /**
     * 重新画最后一帧纹理，不调用 updateTexImage。
     * 用于 App 从后台回来、SurfaceView 的缓冲被系统清空时恢复画面。
     */
    fun redrawLastFrame(windowSurface: EGLSurface) {
        renderFrame(windowSurface, updateTexture = false, presentationTimeNs = null)
    }

    private fun renderFrame(
        windowSurface: EGLSurface,
        updateTexture: Boolean,
        presentationTimeNs: Long?,
    ) {
        val surfaceTexture = surfaceTexture ?: return

        eglCore.makeCurrent(windowSurface)
        if (updateTexture) {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(textureMatrix)

            // 有些设备会把容器旋转写进 buffer transform，矩阵里已经带了旋转。
            // m[1] / m[4] 是 90/270 的 sin 分量；m[0] < 0 用来覆盖 180。
            textureMatrixHasRotation =
                abs(textureMatrix[1]) > 0.1f ||
                    abs(textureMatrix[4]) > 0.1f ||
                    textureMatrix[0] < -0.1f
        }

        val surfaceWidth = eglCore.querySurfaceWidth(windowSurface)
        val surfaceHeight = eglCore.querySurfaceHeight(windowSurface)
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            return
        }

        if (surfaceWidth != lastSurfaceWidth || surfaceHeight != lastSurfaceHeight) {
            lastSurfaceWidth = surfaceWidth
            lastSurfaceHeight = surfaceHeight
            Log.i(TAG, "窗口尺寸：${surfaceWidth}x$surfaceHeight")
        }

        // 先清黑整个窗口，后面没画到的区域就是黑边
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        if (fillViewport) {
            GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
        } else {
            // 始终保留视频原始宽高比的内容矩形。
            val contentWidth = if (rotationSteps % 2 == 0) videoWidth else videoHeight
            val contentHeight = if (rotationSteps % 2 == 0) videoHeight else videoWidth
            if (contentWidth > 0 && contentHeight > 0) {
                val scale = min(
                    surfaceWidth.toFloat() / contentWidth,
                    surfaceHeight.toFloat() / contentHeight
                )
                val drawWidth = (contentWidth * scale).roundToInt().coerceAtLeast(1)
                val drawHeight = (contentHeight * scale).roundToInt().coerceAtLeast(1)
                val left = (surfaceWidth - drawWidth) / 2
                val bottom = (surfaceHeight - drawHeight) / 2

                GLES30.glViewport(left, bottom, drawWidth, drawHeight)

                if (drawWidth != lastDrawWidth || drawHeight != lastDrawHeight) {
                    lastDrawWidth = drawWidth
                    lastDrawHeight = drawHeight
                    Log.i(
                        TAG,
                        "显示区域：${drawWidth}x$drawHeight，位置=($left,$bottom)，" +
                            "视频=${contentWidth}x$contentHeight"
                    )
                }
            }
        }

        drawQuad(transformMatrix)

        eglCore.setPresentationTime(presentationTimeNs ?: surfaceTexture.timestamp)
        eglCore.swapBuffers()
    }

    /**
     * 没有窗口时的消费路径：只 updateTexImage，不画。
     * 不做这一步，Surface ① 的 BufferQueue 会满，解码线程会被卡住。
     */
    fun consumeFrameOffscreen() {
        val surfaceTexture = surfaceTexture ?: return
        eglCore.makeCurrentOffscreen()
        surfaceTexture.updateTexImage()
    }

    private fun uploadQuad() {
        val vertexBuffer = ByteBuffer
            .allocateDirect(QUAD_VERTICES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES)
                position(0)
            }

        val bufferIds = IntArray(1)
        GLES30.glGenBuffers(1, bufferIds, 0)
        vertexBufferId = bufferIds[0]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBufferId)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            QUAD_VERTICES.size * 4,
            vertexBuffer,
            GLES30.GL_STATIC_DRAW
        )
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        // VAO 记录顶点属性指针和 VBO 绑定；之后每帧只 bind VAO + draw
        val vertexArrayIds = IntArray(1)
        GLES30.glGenVertexArrays(1, vertexArrayIds, 0)
        vertexArrayId = vertexArrayIds[0]
        GLES30.glBindVertexArray(vertexArrayId)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vertexBufferId)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 8)

        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun buildProgram(): Int {
        val vertexShader = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)

        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vertexShader)
        GLES30.glAttachShader(program, fragmentShader)
        // 顶点属性位置由 shader 里的 layout(location = 0/1) 指定
        GLES30.glLinkProgram(program)

        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES30.GL_TRUE) {
            val programLog = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw RuntimeException("着色器链接失败：$programLog")
        }

        GLES30.glDeleteShader(vertexShader)
        GLES30.glDeleteShader(fragmentShader)

        textureMatrixLocation = GLES30.glGetUniformLocation(program, "uTextureMatrix")
        transformLocation = GLES30.glGetUniformLocation(program, "uTransform")
        rotationLocation = GLES30.glGetUniformLocation(program, "uRotation")
        textureLocation = GLES30.glGetUniformLocation(program, "sTexture")
        return program
    }

    private fun compileShader(shaderType: Int, source: String): Int {
        val shader = GLES30.glCreateShader(shaderType)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)

        val compileStatus = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compileStatus, 0)
        if (compileStatus[0] != GLES30.GL_TRUE) {
            val shaderLog = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            val shaderName = if (shaderType == GLES30.GL_VERTEX_SHADER) "顶点" else "片元"
            throw RuntimeException("${shaderName}着色器编译失败：$shaderLog\n$source")
        }
        return shader
    }

    private fun createExternalTexture(): Int {
        val textureIds = IntArray(1)
        GLES30.glGenTextures(1, textureIds, 0)
        val textureId = textureIds[0]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return textureId
    }

    private fun rotateTransform(
        source: FloatArray,
        steps: Int,
        surfaceAspect: Float,
        surfaceWidth: Int,
        surfaceHeight: Int,
    ): FloatArray {
        val rad = Math.toRadians(90.0 * steps)
        val c = kotlin.math.cos(rad).toFloat()
        val s = kotlin.math.sin(rad).toFloat()
        // NDC 的 x/y 像素比例不同。90/270 旋转必须在 NDC 中补偿
        // surfaceHeight/surfaceWidth，否则纹理会被拉伸。
        val ax = if (steps % 2 == 0) 1f else surfaceAspect
        val ay = if (steps % 2 == 0) 1f else 1f / surfaceAspect
        val fit = rotationScale
        val rot = floatArrayOf(
            fit * c, fit * s * ax, 0f, 0f,
            -fit * s * ay, fit * c, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
        return multiply4(rot, source)
    }

    /** 4x4 列主序矩阵乘法：result = left * right。 */
    private fun multiply4(left: FloatArray, right: FloatArray): FloatArray {
        val out = FloatArray(16)
        for (col in 0 until 4) for (row in 0 until 4) {
            var sum = 0f
            for (k in 0 until 4) sum += left[k * 4 + row] * right[col * 4 + k]
            out[col * 4 + row] = sum
        }
        return out
    }

    private fun drawQuad(transform: FloatArray?) {
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glUniform1i(textureLocation, 0)

        GLES30.glUniformMatrix4fv(textureMatrixLocation, 1, false, textureMatrix, 0)
        val rotatedTransform = if (rotateGeometry && !textureMatrixHasRotation && rotationSteps != 0) {
            rotateTransform(
                transform ?: IDENTITY_MATRIX,
                rotationSteps,
                lastSurfaceWidth.toFloat() / lastSurfaceHeight.coerceAtLeast(1).toFloat(),
                lastSurfaceWidth,
                lastSurfaceHeight,
            )
        } else {
            transform ?: IDENTITY_MATRIX
        }
        val finalTransform = postTransform?.let { multiply4(it, rotatedTransform) }
            ?: rotatedTransform
        GLES30.glUniformMatrix4fv(
            transformLocation,
            1,
            false,
            finalTransform,
            0,
        )
        val uvRotation = if (rotateGeometry || textureMatrixHasRotation) 0 else rotationSteps
        GLES30.glUniform1i(rotationLocation, uvRotation)

        // VAO 里已经记好 VBO 和属性指针，绑定即可画
        GLES30.glBindVertexArray(vertexArrayId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT)
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    /** 由 PreviewPipeline 在“解码器已停”之后调用，且上下文已经 current 在 pbuffer。 */
    fun release() {
        surfaceTexture?.setOnFrameAvailableListener(null)

        inputSurface?.release()
        inputSurface = null

        surfaceTexture?.let { surfaceTexture ->
            try {
                surfaceTexture.detachFromGLContext()
            } catch (exception: Throwable) {
                Log.w(TAG, "detachFromGLContext 失败", exception)
            }
            surfaceTexture.release()
        }
        surfaceTexture = null

        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        if (vertexArrayId != 0) {
            GLES30.glDeleteVertexArrays(1, intArrayOf(vertexArrayId), 0)
            vertexArrayId = 0
        }
        if (vertexBufferId != 0) {
            GLES30.glDeleteBuffers(1, intArrayOf(vertexBufferId), 0)
            vertexBufferId = 0
        }
        if (textureId != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = 0
        }
        Log.i(TAG, "渲染器已释放")
    }
}