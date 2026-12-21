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

/** 一层滤镜；intensity 0..1。 */
data class FilterLayer(
    val id: FilterId,
    val intensity: Float = 1f,
) {
    fun normalized(): FilterLayer = copy(intensity = intensity.coerceIn(0f, 1f))
}

/**
 * 当前选中的单个滤镜。
 *
 * 不做叠加：任何时刻最多一个滤镜；再次点击同一个滤镜会取消。
 * 不可变；所有变更返回新实例，便于 MVI 状态比较。
 */
data class FilterState(
    val layers: List<FilterLayer> = emptyList(),
) {
    val selected: FilterLayer? get() = layers.firstOrNull()
    val isActive: Boolean get() = selected != null

    val summary: String
        get() = selected?.id?.label.orEmpty()

    fun contains(id: FilterId): Boolean = selected?.id == id

    fun toggle(id: FilterId): FilterState =
        if (contains(id)) Empty else FilterState(listOf(FilterLayer(id)))

    fun add(id: FilterId): FilterState =
        if (contains(id)) this else FilterState(listOf(FilterLayer(id)))

    fun remove(id: FilterId): FilterState =
        if (contains(id)) Empty else this

    fun setIntensity(id: FilterId, intensity: Float): FilterState =
        if (contains(id)) {
            copy(
                layers = listOf(
                    FilterLayer(id, intensity.coerceIn(0f, 1f))
                )
            )
        } else {
            this
        }

    fun intensityOf(id: FilterId): Float =
        if (contains(id)) selected?.intensity ?: 0f else 0f

    fun normalized(): FilterState =
        copy(layers = layers.take(1).map { it.normalized() })

    companion object {
        val Empty = FilterState()

        val All: List<FilterId> = FilterId.values().toList()
    }
}
