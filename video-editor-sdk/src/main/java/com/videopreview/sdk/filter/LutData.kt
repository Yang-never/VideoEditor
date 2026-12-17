package com.videopreview.sdk.filter

/**
 * 33×33×33 的 3D LUT 数据，按 (b, g, r) 顺序展平。
 *
 * values 长度 = size^3 × 3，取值范围 0..1。
 */
class LutData(
    val size: Int = 33,
    val values: FloatArray,
) {
    init {
        require(values.size == size * size * size * 3) {
            "LUT 数据长度不匹配：size=$size, values=${values.size}"
        }
    }

    fun valueAt(r: Int, g: Int, b: Int): FloatArray {
        val index = ((b * size + g) * size + r) * 3
        return floatArrayOf(values[index], values[index + 1], values[index + 2])
    }
}

/** LUT 提供方；生产环境从 assets 读取，单测可注入内存 LUT。 */
interface LutProvider {
    fun get(id: com.videopreview.sdk.core.FilterId): LutData
}
