package com.videopreview.sdk.core

/**
 * 视频调节参数快照。
 *
 * 所有参数归一化，渲染端按“线性光”顺序叠加：
 * 曝光 → 亮度 → 对比度 → 高光/阴影/黑点 → 饱和度 → 色温/色调 → 细节 → 暗角。
 *
 * 每个字段独立，允许任意组合；全部为 0 时视为无调节（导出直接走原 HDR 路径）。
 */
data class AdjustState(
    /** 对比度，-1..1 */
    val contrast: Float = 0f,
    /** 亮度，-1..1 */
    val brightness: Float = 0f,
    /** 曝光，EV，-2..2 */
    val exposure: Float = 0f,
    /** 高光，-1..1，负值压高光 */
    val highlights: Float = 0f,
    /** 阴影，-1..1，正值提阴影 */
    val shadows: Float = 0f,
    /** 黑点，-1..1，负值压黑 */
    val blacks: Float = 0f,
    /** 饱和度，-1..1 */
    val saturation: Float = 0f,
    /** 色温，-1..1，正值偏暖 */
    val temperature: Float = 0f,
    /** 色调，-1..1，正值偏品红 */
    val tint: Float = 0f,
    /** 锐化，0..1 */
    val sharpen: Float = 0f,
    /** 清晰度（局部对比），0..1 */
    val clarity: Float = 0f,
    /** 噪点消除，0..1 */
    val noiseReduction: Float = 0f,
    /** 暗角，-1..1，正值压暗四角 */
    val vignette: Float = 0f,
    /** 智能调节标记，0..1；仅用于界面提示，实际参数已在各字段 */
    val smart: Float = 0f,
) {
    val isIdentity: Boolean
        get() = contrast == 0f &&
            brightness == 0f &&
            exposure == 0f &&
            highlights == 0f &&
            shadows == 0f &&
            blacks == 0f &&
            saturation == 0f &&
            temperature == 0f &&
            tint == 0f &&
            sharpen == 0f &&
            clarity == 0f &&
            noiseReduction == 0f &&
            vignette == 0f

    fun clamped(): AdjustState = copy(
        contrast = contrast.coerceIn(-1f, 1f),
        brightness = brightness.coerceIn(-1f, 1f),
        exposure = exposure.coerceIn(-2f, 2f),
        highlights = highlights.coerceIn(-1f, 1f),
        shadows = shadows.coerceIn(-1f, 1f),
        blacks = blacks.coerceIn(-1f, 1f),
        saturation = saturation.coerceIn(-1f, 1f),
        temperature = temperature.coerceIn(-1f, 1f),
        tint = tint.coerceIn(-1f, 1f),
        sharpen = sharpen.coerceIn(0f, 1f),
        clarity = clarity.coerceIn(0f, 1f),
        noiseReduction = noiseReduction.coerceIn(0f, 1f),
        vignette = vignette.coerceIn(-1f, 1f),
        smart = smart.coerceIn(0f, 1f),
    )

    companion object {
        val Identity = AdjustState()
    }
}
