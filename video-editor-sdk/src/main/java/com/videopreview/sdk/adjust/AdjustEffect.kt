package com.videopreview.sdk.adjust

import com.videopreview.sdk.core.AdjustState

/** 渲染端使用的扁平 uniform 集合；由 [AdjustChain] 按效果顺序聚合。 */
data class AdjustUniforms(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val brightness: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val blacks: Float = 0f,
    val saturation: Float = 0f,
    val temperature: Float = 0f,
    val tint: Float = 0f,
    val sharpen: Float = 0f,
    val clarity: Float = 0f,
    val noiseReduction: Float = 0f,
    val vignette: Float = 0f,
) {
    val hasAdjustment: Boolean
        get() = exposure != 0f || contrast != 0f || brightness != 0f ||
            highlights != 0f || shadows != 0f || blacks != 0f ||
            saturation != 0f || temperature != 0f || tint != 0f ||
            sharpen != 0f || clarity != 0f || noiseReduction != 0f ||
            vignette != 0f

    val hasDetail: Boolean
        get() = sharpen > 0f || clarity > 0f || noiseReduction > 0f

    val hasVignette: Boolean get() = vignette != 0f
}

/** 效果写入器；每个效果只写自己负责的字段。 */
class AdjustUniformBuilder {
    var exposure: Float = 0f
    var contrast: Float = 0f
    var brightness: Float = 0f
    var highlights: Float = 0f
    var shadows: Float = 0f
    var blacks: Float = 0f
    var saturation: Float = 0f
    var temperature: Float = 0f
    var tint: Float = 0f
    var sharpen: Float = 0f
    var clarity: Float = 0f
    var noiseReduction: Float = 0f
    var vignette: Float = 0f

    fun build(): AdjustUniforms = AdjustUniforms(
        exposure = exposure,
        contrast = contrast,
        brightness = brightness,
        highlights = highlights,
        shadows = shadows,
        blacks = blacks,
        saturation = saturation,
        temperature = temperature,
        tint = tint,
        sharpen = sharpen,
        clarity = clarity,
        noiseReduction = noiseReduction,
        vignette = vignette,
    )
}

/**
 * 一个可插拔的调节效果。
 *
 * 新增效果只需实现本接口并加入 [AdjustChain] 的效果列表；
 * order 决定叠加顺序，isActive 决定本次是否参与。
 */
interface AdjustEffect {
    val id: String
    val order: Int
    fun isActive(state: AdjustState): Boolean
    fun apply(builder: AdjustUniformBuilder, state: AdjustState)
}

object ToneAdjustEffect : AdjustEffect {
    override val id = "tone"
    override val order = 10

    override fun isActive(state: AdjustState): Boolean =
        state.exposure != 0f || state.brightness != 0f || state.contrast != 0f ||
            state.highlights != 0f || state.shadows != 0f || state.blacks != 0f

    override fun apply(builder: AdjustUniformBuilder, state: AdjustState) {
        builder.exposure = state.exposure
        builder.brightness = state.brightness
        builder.contrast = state.contrast
        builder.highlights = state.highlights
        builder.shadows = state.shadows
        builder.blacks = state.blacks
    }
}

object ColorAdjustEffect : AdjustEffect {
    override val id = "color"
    override val order = 20

    override fun isActive(state: AdjustState): Boolean =
        state.saturation != 0f || state.temperature != 0f || state.tint != 0f

    override fun apply(builder: AdjustUniformBuilder, state: AdjustState) {
        builder.saturation = state.saturation
        builder.temperature = state.temperature
        builder.tint = state.tint
    }
}

object DetailAdjustEffect : AdjustEffect {
    override val id = "detail"
    override val order = 30

    override fun isActive(state: AdjustState): Boolean =
        state.sharpen > 0f || state.clarity > 0f || state.noiseReduction > 0f

    override fun apply(builder: AdjustUniformBuilder, state: AdjustState) {
        builder.sharpen = state.sharpen
        builder.clarity = state.clarity
        builder.noiseReduction = state.noiseReduction
    }
}

object VignetteAdjustEffect : AdjustEffect {
    override val id = "vignette"
    override val order = 40

    override fun isActive(state: AdjustState): Boolean = state.vignette != 0f

    override fun apply(builder: AdjustUniformBuilder, state: AdjustState) {
        builder.vignette = state.vignette
    }
}

/** 默认效果列表；顺序即叠加顺序。 */
object DefaultAdjustEffects {
    val all: List<AdjustEffect> = listOf(
        ToneAdjustEffect,
        ColorAdjustEffect,
        DetailAdjustEffect,
        VignetteAdjustEffect,
    )
}

/**
 * 调节效果链。
 *
 * 纯 Kotlin、无 Android 依赖，便于单测；渲染器只消费聚合后的 [AdjustUniforms]。
 */
class AdjustChain(
    private val effects: List<AdjustEffect> = DefaultAdjustEffects.all,
) {
    fun uniforms(state: AdjustState): AdjustUniforms {
        val builder = AdjustUniformBuilder()
        effects
            .filter { it.isActive(state) }
            .sortedBy { it.order }
            .forEach { it.apply(builder, state) }
        return builder.build()
    }

    fun activeEffectIds(state: AdjustState): List<String> =
        effects.filter { it.isActive(state) }.sortedBy { it.order }.map { it.id }
}
