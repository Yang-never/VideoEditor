package com.videopreview.sdk.preview

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log
import android.util.Size
import android.view.Surface
import com.videopreview.sdk.core.HdrInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 把解码器输出画到窗口 / 编码器输入面。
 *
 * 只做 HDR 相关的最小渲染：
 *  - SDR 源：直接输出；
 *  - HLG 源、导出模式：HLG 直通，不 tone map；
 *  - HLG 源、预览且设备不支持 HDR：HLG→SDR tone map。
 *
 * 容器旋转在采样阶段处理；部分设备的 SurfaceTexture 矩阵已带旋转，
 * 这里从矩阵反推并扣掉，避免转两次。
 */
class TextureRenderer(private val eglCore: EglCore) {

    enum class Mode {
        SDR,
        HLG_PASSTHROUGH,
        HLG_TO_SDR,
    }

    companion object {
        private const val TAG = "TextureRenderer"

        private const val VERTEX_COMPONENTS = 4
        private const val VERTEX_STRIDE_BYTES = VERTEX_COMPONENTS * 4
        private const val VERTEX_COUNT = 4

        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec4 aPosition;
            layout(location = 1) in vec4 aTextureCoordinate;
            out vec2 vUv;

            void main() {
                gl_Position = aPosition;
                vUv = aTextureCoordinate.xy;
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision highp float;

            in vec2 vUv;
            out vec4 fragColor;

            uniform samplerExternalOES sTexture;
            uniform sampler2D uLut0;
            uniform sampler2D uLut1;
            uniform sampler2D uLut2;
            uniform sampler2D uLut3;
            uniform float uLutMix0;
            uniform float uLutMix1;
            uniform float uLutMix2;
            uniform float uLutMix3;
            uniform int uLutCount;
            uniform mat4 uTextureMatrix;
            uniform int uRotation;
            uniform int uMode;

            const vec3 LUMA_2020 = vec3(0.2627, 0.6780, 0.0593);
            const float HLG_A = 0.17883277;
            const float HLG_B = 0.28466892;
            const float HLG_C = 0.55991073;
            const float LUT_SIZE = 33.0;
            const float LUT_TILES = 6.0;
            const float LUT_IMAGE = 198.0;

            vec3 hlgInvOetf(vec3 v) {
                v = clamp(v, 0.0, 1.0);
                vec3 low = v * v / 3.0;
                vec3 high = (exp((v - HLG_C) / HLG_A) + HLG_B) / 12.0;
                return mix(low, high, step(vec3(0.5), v));
            }

            vec3 hlgToDisplay(vec3 lin) {
                float y = dot(lin, LUMA_2020);
                vec3 disp = lin * pow(max(y, 1e-4), 0.2);
                const mat3 BT2020_TO_709 = mat3(
                    1.6605, -0.1246, -0.0182,
                   -0.5876,  1.1329, -0.1006,
                   -0.0728, -0.0083,  1.1187
                );
                vec3 c = clamp(BT2020_TO_709 * disp, 0.0, 1.0);
                return pow(c, vec3(1.0 / 2.2));
            }

            vec2 lutCoord(vec2 rg, float slice) {
                float tile = floor(slice);
                float tileX = mod(tile, LUT_TILES);
                float tileY = floor(tile / LUT_TILES);
                vec2 pixel = vec2(tileX, tileY) * LUT_SIZE
                    + rg * (LUT_SIZE - 1.0)
                    + 0.5;
                return pixel / LUT_IMAGE;
            }

            vec3 applyLut(sampler2D lut, vec3 c) {
                c = clamp(c, 0.0, 1.0);
                float blue = c.b * (LUT_SIZE - 1.0);
                float b0 = floor(blue);
                float b1 = min(b0 + 1.0, LUT_SIZE - 1.0);
                float t = blue - b0;
                vec3 c0 = texture(lut, lutCoord(c.rg, b0)).rgb;
                vec3 c1 = texture(lut, lutCoord(c.rg, b1)).rgb;
                return mix(c0, c1, t);
            }

            vec3 applyChain(vec3 c) {
                if (uLutCount > 0) {
                    c = mix(c, applyLut(uLut0, c), uLutMix0);
                }
                if (uLutCount > 1) {
                    c = mix(c, applyLut(uLut1, c), uLutMix1);
                }
                if (uLutCount > 2) {
                    c = mix(c, applyLut(uLut2, c), uLutMix2);
                }
                if (uLutCount > 3) {
                    c = mix(c, applyLut(uLut3, c), uLutMix3);
                }
                return c;
            }

            void main() {
                vec2 d = vUv;
                vec2 s;
                if (uRotation == 1) {
                    s = vec2(1.0 - d.y, d.x);
                } else if (uRotation == 2) {
                    s = vec2(1.0 - d.x, 1.0 - d.y);
                } else if (uRotation == 3) {
                    s = vec2(d.y, 1.0 - d.x);
                } else {
                    s = d;
                }

                vec2 tex = (uTextureMatrix * vec4(s, 0.0, 1.0)).xy;
                vec3 rgb = texture(sTexture, tex).rgb;
                rgb = applyChain(rgb);

                if (uMode == 2) {
                    fragColor = vec4(hlgToDisplay(hlgInvOetf(rgb)), 1.0);
                } else {
                    fragColor = vec4(rgb, 1.0);
                }
            }
        """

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
    private var rotationLocation = -1
    private var modeLocation = -1
    private var textureLocation = -1
    private val lutLocations = IntArray(4) { -1 }
    private val lutMixLocations = IntArray(4) { -1 }
    private var lutCountLocation = -1

    /** 4 个 LUT 采样槽；按滤镜栈顺序采样。 */
    private val lutTextures = IntArray(4)
    private val lutMixes = FloatArray(4)
    private var lutCount = 0

    var surfaceTexture: SurfaceTexture? = null
        private set

    var inputSurface: Surface? = null
        private set

    private val textureMatrix = FloatArray(16)

    private var videoWidth = 0
    private var videoHeight = 0
    private var sourceRotationSteps = 0
    private var matrixRotationSteps = 0
    private var mode = Mode.SDR
    private var hdrInfo = HdrInfo()

    private var lastSurfaceWidth = 0
    private var lastSurfaceHeight = 0

    init {
        uploadQuad()
        program = buildProgram()
        textureId = createExternalTexture()

        val surfaceTexture = SurfaceTexture(textureId)
        surfaceTexture.setDefaultBufferSize(16, 16)
        this.surfaceTexture = surfaceTexture
        inputSurface = Surface(surfaceTexture)

        Log.i(TAG, "渲染器初始化完成：program=$program, vao=$vertexArrayId, vbo=$vertexBufferId, texture=$textureId")
    }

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

    fun setRotation(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        val steps = normalized / 90
        if (steps == sourceRotationSteps) {
            return
        }
        sourceRotationSteps = steps
        Log.i(TAG, "容器旋转：${steps * 90}°")
    }

    fun setHdrInfo(info: HdrInfo) {
        hdrInfo = info
        Log.i(TAG, "HDR 信息：type=${info.label}, bitDepth=${info.bitDepth}")
    }

    fun setMode(mode: Mode) {
        this.mode = mode
        Log.i(TAG, "渲染模式：$mode")
    }

    /** 设置最多 4 层的 LUT 链；count=0 时禁用滤镜。 */
    fun setLuts(textureIds: IntArray, intensities: FloatArray, count: Int) {
        val safeCount = count.coerceIn(0, 4)
        for (i in 0 until 4) {
            lutTextures[i] = if (i < safeCount && i < textureIds.size) textureIds[i] else 0
            lutMixes[i] = if (i < intensities.size) intensities[i].coerceIn(0f, 1f) else 1f
        }
        lutCount = safeCount
        Log.i(TAG, "LUT 链：count=$lutCount, textures=${lutTextures.take(lutCount)}")
    }

    /** 显示方向尺寸（容器旋转后）。 */
    fun outputSize(): Size {
        val rotated = sourceRotationSteps % 2 == 1
        val width = if (rotated) videoHeight else videoWidth
        val height = if (rotated) videoWidth else videoHeight
        return Size(width, height)
    }

    fun drawFrame(windowSurface: EGLSurface) {
        drawFrame(windowSurface, null)
    }

    fun drawFrame(windowSurface: EGLSurface, presentationTimeNs: Long?) {
        renderFrame(windowSurface, updateTexture = true, presentationTimeNs, scaleToFit = true)
    }

    fun drawFrame(
        windowSurface: EGLSurface,
        presentationTimeNs: Long?,
        scaleToFit: Boolean,
    ) {
        renderFrame(windowSurface, updateTexture = true, presentationTimeNs, scaleToFit)
    }

    fun redrawLastFrame(windowSurface: EGLSurface) {
        renderFrame(windowSurface, updateTexture = false, presentationTimeNs = null, scaleToFit = true)
    }

    private fun renderFrame(
        windowSurface: EGLSurface,
        updateTexture: Boolean,
        presentationTimeNs: Long?,
        scaleToFit: Boolean,
    ) {
        val surfaceTexture = surfaceTexture ?: return

        eglCore.makeCurrent(windowSurface)
        if (updateTexture) {
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(textureMatrix)
            matrixRotationSteps = rotationFromTextureMatrix()
        }

        val surfaceWidth = eglCore.querySurfaceWidth(windowSurface)
        val surfaceHeight = eglCore.querySurfaceHeight(windowSurface)
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            return
        }
        if (surfaceWidth != lastSurfaceWidth || surfaceHeight != lastSurfaceHeight) {
            lastSurfaceWidth = surfaceWidth
            lastSurfaceHeight = surfaceHeight
            Log.i(TAG, "目标面尺寸：${surfaceWidth}x$surfaceHeight")
        }

        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES30.glClearColor(0.0f, 0.0f, 0.0f, 1.0f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        val out = outputSize()
        if (scaleToFit && out.width > 0 && out.height > 0) {
            if (out.width != surfaceWidth || out.height != surfaceHeight) {
                val scale = min(
                    surfaceWidth.toFloat() / out.width,
                    surfaceHeight.toFloat() / out.height
                )
                val drawWidth = (out.width * scale).roundToInt().coerceAtLeast(1)
                val drawHeight = (out.height * scale).roundToInt().coerceAtLeast(1)
                val left = (surfaceWidth - drawWidth) / 2
                val bottom = (surfaceHeight - drawHeight) / 2
                GLES30.glViewport(left, bottom, drawWidth, drawHeight)
            }
        }

        drawQuad()

        eglCore.setPresentationTime(presentationTimeNs ?: surfaceTexture.timestamp)
        eglCore.swapBuffers()
    }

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
        rotationLocation = GLES30.glGetUniformLocation(program, "uRotation")
        modeLocation = GLES30.glGetUniformLocation(program, "uMode")
        textureLocation = GLES30.glGetUniformLocation(program, "sTexture")
        lutCountLocation = GLES30.glGetUniformLocation(program, "uLutCount")
        for (i in 0 until 4) {
            lutLocations[i] = GLES30.glGetUniformLocation(program, "uLut$i")
            lutMixLocations[i] = GLES30.glGetUniformLocation(program, "uLutMix$i")
        }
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

    private fun drawQuad() {
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glUniform1i(textureLocation, 0)

        for (i in 0 until 4) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1 + i)
            GLES30.glBindTexture(
                GLES30.GL_TEXTURE_2D,
                if (i < lutCount) lutTextures[i] else 0
            )
            GLES30.glUniform1i(lutLocations[i], 1 + i)
            GLES30.glUniform1f(lutMixLocations[i], lutMixes[i])
        }
        GLES30.glUniform1i(lutCountLocation, lutCount)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        GLES30.glUniformMatrix4fv(textureMatrixLocation, 1, false, textureMatrix, 0)

        val totalRotation = sourceRotationSteps * 90
        val shaderRotation = ((totalRotation - matrixRotationSteps * 90) % 360 + 360) % 360 / 90
        GLES30.glUniform1i(rotationLocation, shaderRotation)

        val modeValue = when (mode) {
            Mode.SDR -> 0
            Mode.HLG_PASSTHROUGH -> 1
            Mode.HLG_TO_SDR -> 2
        }
        GLES30.glUniform1i(modeLocation, modeValue)

        GLES30.glBindVertexArray(vertexArrayId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT)
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        for (i in 0 until 4) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1 + i)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun rotationFromTextureMatrix(): Int {
        val angleDegrees = Math.toDegrees(
            atan2(textureMatrix[1].toDouble(), textureMatrix[0].toDouble())
        )
        val effective = ((-angleDegrees % 360.0) + 360.0) % 360.0
        return ((effective + 45.0).toInt() / 90) % 4
    }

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
