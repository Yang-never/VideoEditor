package com.videopreview.sdk.preview

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log
import android.util.Size
import android.view.Surface
import com.videopreview.sdk.adjust.AdjustChain
import com.videopreview.sdk.adjust.AdjustUniforms
import com.videopreview.sdk.core.AdjustState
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
            uniform mat4 uTextureMatrix;
            uniform int uRotation;
            uniform int uMode;
            uniform int uHasAdjust;
            uniform int uHasDetail;
            uniform vec2 uTexelSize;

            uniform float uExposure;
            uniform float uContrast;
            uniform float uBrightness;
            uniform float uHighlights;
            uniform float uShadows;
            uniform float uBlacks;
            uniform float uSaturation;
            uniform float uTemperature;
            uniform float uTint;
            uniform float uSharpen;
            uniform float uClarity;
            uniform float uDenoise;
            uniform float uVignette;

            const vec3 LUMA_2020 = vec3(0.2627, 0.6780, 0.0593);
            const float HLG_A = 0.17883277;
            const float HLG_B = 0.28466892;
            const float HLG_C = 0.55991073;

            vec3 hlgInvOetf(vec3 v) {
                v = clamp(v, 0.0, 1.0);
                vec3 low = v * v / 3.0;
                vec3 high = (exp((v - HLG_C) / HLG_A) + HLG_B) / 12.0;
                return mix(low, high, step(vec3(0.5), v));
            }

            vec3 hlgOetf(vec3 e) {
                e = clamp(e, 0.0, 1.0);
                vec3 low = sqrt(3.0 * e);
                vec3 high = HLG_A * log(max(12.0 * e - HLG_B, vec3(1e-6))) + HLG_C;
                return mix(low, high, step(vec3(1.0 / 12.0), e));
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

            vec3 sampleLinear(vec2 uv) {
                vec3 c = texture(sTexture, uv).rgb;
                if (uMode == 0) {
                    return pow(clamp(c, 0.0, 1.0), vec3(2.2));
                }
                return hlgInvOetf(c);
            }

            vec3 applyDetail(vec3 center, vec2 uv) {
                vec2 dx = vec2(uTexelSize.x, 0.0);
                vec2 dy = vec2(0.0, uTexelSize.y);
                vec3 blur = center;
                blur += sampleLinear(uv + dx);
                blur += sampleLinear(uv - dx);
                blur += sampleLinear(uv + dy);
                blur += sampleLinear(uv - dy);
                blur += sampleLinear(uv + dx + dy);
                blur += sampleLinear(uv + dx - dy);
                blur += sampleLinear(uv - dx + dy);
                blur += sampleLinear(uv - dx - dy);
                blur /= 9.0;

                vec3 c = center;
                c += (center - blur) * uSharpen * 1.5;
                c += (center - blur) * uClarity * 2.0;
                c = mix(c, blur, uDenoise * 0.8);
                return max(c, 0.0);
            }

            vec3 applyTone(vec3 c) {
                c *= exp2(uExposure + uBrightness * 0.5);
                c = (c - 0.18) * (1.0 + uContrast) + 0.18;

                float y = dot(c, LUMA_2020);
                c *= 1.0 + uShadows * (1.0 - smoothstep(0.0, 0.5, y)) * 0.5;
                c *= 1.0 - uHighlights * smoothstep(0.5, 1.0, y) * 0.5;
                c *= 1.0 + uBlacks * 0.3;
                c = max(c, 0.0);

                y = dot(c, LUMA_2020);
                c = mix(vec3(y), c, 1.0 + uSaturation);
                c.r *= 1.0 + uTemperature * 0.08;
                c.b *= 1.0 - uTemperature * 0.08;
                c.g *= 1.0 + uTint * 0.05;
                c.r *= 1.0 - uTint * 0.025;
                c.b *= 1.0 - uTint * 0.025;
                return max(c, 0.0);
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
                vec3 raw = texture(sTexture, tex).rgb;

                if (uHasAdjust == 0) {
                    if (uMode == 2) {
                        fragColor = vec4(hlgToDisplay(hlgInvOetf(raw)), 1.0);
                    } else {
                        fragColor = vec4(raw, 1.0);
                    }
                    return;
                }

                vec3 lin = sampleLinear(tex);
                if (uHasDetail == 1) {
                    lin = applyDetail(lin, tex);
                }
                lin = applyTone(lin);

                if (uVignette != 0.0) {
                    float dist = distance(vUv, vec2(0.5));
                    lin *= 1.0 - uVignette * 0.6 * smoothstep(0.35, 0.75, dist);
                }

                if (uMode == 1) {
                    fragColor = vec4(hlgOetf(lin), 1.0);
                } else if (uMode == 2) {
                    fragColor = vec4(hlgToDisplay(lin), 1.0);
                } else {
                    fragColor = vec4(pow(clamp(lin, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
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
    private var hasAdjustLocation = -1
    private var hasDetailLocation = -1
    private var texelSizeLocation = -1
    private var exposureLocation = -1
    private var contrastLocation = -1
    private var brightnessLocation = -1
    private var highlightsLocation = -1
    private var shadowsLocation = -1
    private var blacksLocation = -1
    private var saturationLocation = -1
    private var temperatureLocation = -1
    private var tintLocation = -1
    private var sharpenLocation = -1
    private var clarityLocation = -1
    private var denoiseLocation = -1
    private var vignetteLocation = -1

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
    private val adjustChain = AdjustChain()
    private var adjustUniforms = AdjustUniforms()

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

    /** 调节参数；由 AdjustChain 聚合后上传 shader。 */
    fun setAdjustState(state: AdjustState) {
        adjustUniforms = adjustChain.uniforms(state)
        Log.i(
            TAG,
            "调节参数：active=${adjustChain.activeEffectIds(state)}，hasAdjust=${adjustUniforms.hasAdjustment}，" +
                "exp=${adjustUniforms.exposure}, bright=${adjustUniforms.brightness}, " +
                "contrast=${adjustUniforms.contrast}, shadow=${adjustUniforms.shadows}, " +
                "black=${adjustUniforms.blacks}, sat=${adjustUniforms.saturation}"
        )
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
        hasAdjustLocation = GLES30.glGetUniformLocation(program, "uHasAdjust")
        hasDetailLocation = GLES30.glGetUniformLocation(program, "uHasDetail")
        texelSizeLocation = GLES30.glGetUniformLocation(program, "uTexelSize")
        exposureLocation = GLES30.glGetUniformLocation(program, "uExposure")
        contrastLocation = GLES30.glGetUniformLocation(program, "uContrast")
        brightnessLocation = GLES30.glGetUniformLocation(program, "uBrightness")
        highlightsLocation = GLES30.glGetUniformLocation(program, "uHighlights")
        shadowsLocation = GLES30.glGetUniformLocation(program, "uShadows")
        blacksLocation = GLES30.glGetUniformLocation(program, "uBlacks")
        saturationLocation = GLES30.glGetUniformLocation(program, "uSaturation")
        temperatureLocation = GLES30.glGetUniformLocation(program, "uTemperature")
        tintLocation = GLES30.glGetUniformLocation(program, "uTint")
        sharpenLocation = GLES30.glGetUniformLocation(program, "uSharpen")
        clarityLocation = GLES30.glGetUniformLocation(program, "uClarity")
        denoiseLocation = GLES30.glGetUniformLocation(program, "uDenoise")
        vignetteLocation = GLES30.glGetUniformLocation(program, "uVignette")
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

        val uniforms = adjustUniforms
        GLES30.glUniform1i(hasAdjustLocation, if (uniforms.hasAdjustment) 1 else 0)
        GLES30.glUniform1i(hasDetailLocation, if (uniforms.hasDetail) 1 else 0)
        GLES30.glUniform2f(
            texelSizeLocation,
            if (videoWidth > 0) 1f / videoWidth else 0f,
            if (videoHeight > 0) 1f / videoHeight else 0f,
        )
        GLES30.glUniform1f(exposureLocation, uniforms.exposure)
        GLES30.glUniform1f(contrastLocation, uniforms.contrast)
        GLES30.glUniform1f(brightnessLocation, uniforms.brightness)
        GLES30.glUniform1f(highlightsLocation, uniforms.highlights)
        GLES30.glUniform1f(shadowsLocation, uniforms.shadows)
        GLES30.glUniform1f(blacksLocation, uniforms.blacks)
        GLES30.glUniform1f(saturationLocation, uniforms.saturation)
        GLES30.glUniform1f(temperatureLocation, uniforms.temperature)
        GLES30.glUniform1f(tintLocation, uniforms.tint)
        GLES30.glUniform1f(sharpenLocation, uniforms.sharpen)
        GLES30.glUniform1f(clarityLocation, uniforms.clarity)
        GLES30.glUniform1f(denoiseLocation, uniforms.noiseReduction)
        GLES30.glUniform1f(vignetteLocation, uniforms.vignette)

        GLES30.glBindVertexArray(vertexArrayId)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT)
        GLES30.glBindVertexArray(0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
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
