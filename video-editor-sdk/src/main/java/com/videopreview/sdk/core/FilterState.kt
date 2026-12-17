package com.videopreview.sdk.core

/**
 * 滤镜标识。
 *
 * 每个滤镜对应一张 33×33×33 的 3D LUT 图（198×198 PNG，6×6 个 tile），
 * 通过 assetName 从 SDK assets/luts 读取；新增滤镜只需加资源与枚举，不改 shader。
 */
enum class FilterId(val assetName: String, val label: String) {
    CINEMATIC("cinematic", "电影感"),
    WARM("warm", "暖阳"),
    COOL("cool", "冷调"),
    VINTAGE("vintage", "复古"),
    MONO("mono", "黑白"),
    VIVID("vivid", "鲜艳"),
    FADED("faded", "褪色"),
    NIGHT("night", "夜色"),
}

/** 一层滤镜；intensity 0..1，用于叠加时的混合强度。 */
data class FilterLayer(
    val id: FilterId,
    val intensity: Float = 1f,
) {
    fun normalized(): FilterLayer = copy(intensity = intensity.coerceIn(0f, 1f))
}

/**
 * 滤镜栈（按加入顺序叠加）。
 *
 * 不可变；所有变更返回新实例，便于 MVI 状态比较。
 */
data class FilterState(
    val layers: List<FilterLayer> = emptyList(),
) {
    val isActive: Boolean get() = layers.isNotEmpty()

    val summary: String
        get() = layers.joinToString(" + ") { it.id.label }

    fun contains(id: FilterId): Boolean = layers.any { it.id == id }

    fun toggle(id: FilterId): FilterState =
        if (contains(id)) remove(id) else add(id)

    fun add(id: FilterId): FilterState {
        if (contains(id) || layers.size >= MAX_LAYERS) {
            return this
        }
        return copy(layers = layers + FilterLayer(id))
    }

    fun remove(id: FilterId): FilterState =
        copy(layers = layers.filterNot { it.id == id })

    fun setIntensity(id: FilterId, intensity: Float): FilterState =
        copy(
            layers = layers.map {
                if (it.id == id) it.copy(intensity = intensity.coerceIn(0f, 1f)) else it
            }
        )

    fun intensityOf(id: FilterId): Float =
        layers.firstOrNull { it.id == id }?.intensity ?: 0f

    fun normalized(): FilterState =
        copy(layers = layers.map { it.normalized() })

    companion object {
        /** GLSL 固定 4 个 LUT 采样槽；超过 4 层不接收。 */
        const val MAX_LAYERS = 4

        val Empty = FilterState()

        val All: List<FilterId> = FilterId.values().toList()
    }
}
