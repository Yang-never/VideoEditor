package com.videopreview.sdk.filter

import com.videopreview.sdk.core.FilterLayer
import com.videopreview.sdk.core.FilterState

/**
 * 纯 Kotlin 的 LUT 组合器。
 *
 *  - 单测可以注入内存 LUT；
 *  - 预览/导出把“滤镜栈”预合成为一张 LUT，shader 只采样一次；
 *  - 多滤镜叠加 = 按顺序对每个 LUT 求值并按 intensity 混合。
 */
object LutComposer {

    fun identity(size: Int = LutRepository.SIZE): LutData {
        val values = FloatArray(size * size * size * 3)
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val index = ((b * size + g) * size + r) * 3
                    values[index] = r / (size - 1f)
                    values[index + 1] = g / (size - 1f)
                    values[index + 2] = b / (size - 1f)
                }
            }
        }
        return LutData(size, values)
    }

    /**
     * 把滤镜栈合成为一张 LUT。
     *
     * 空栈返回 identity；调用方可用 identity 之外的 isActive 判断是否启用 LUT。
     */
    fun compose(layers: List<FilterLayer>, provider: LutProvider): LutData {
        if (layers.isEmpty()) {
            return identity()
        }
        var current = identity()
        for (layer in layers) {
            val lut = provider.get(layer.id)
            val intensity = layer.intensity.coerceIn(0f, 1f)
            if (intensity <= 0f) {
                continue
            }
            val size = current.size
            val out = FloatArray(current.values.size)
            var index = 0
            while (index < current.values.size) {
                val r = current.values[index]
                val g = current.values[index + 1]
                val b = current.values[index + 2]
                val mapped = sample(lut, r, g, b)
                out[index] = r + (mapped[0] - r) * intensity
                out[index + 1] = g + (mapped[1] - g) * intensity
                out[index + 2] = b + (mapped[2] - b) * intensity
                index += 3
            }
            current = LutData(size, out)
        }
        return current
    }

    fun compose(state: FilterState, provider: LutProvider): LutData =
        compose(state.layers, provider)

    /** 三线性采样；输入/输出均为 0..1。 */
    fun sample(lut: LutData, r: Float, g: Float, b: Float): FloatArray {
        val size = lut.size
        val max = (size - 1).toFloat()

        val rf = r.coerceIn(0f, 1f) * max
        val gf = g.coerceIn(0f, 1f) * max
        val bf = b.coerceIn(0f, 1f) * max

        val r0 = rf.toInt().coerceIn(0, size - 1)
        val g0 = gf.toInt().coerceIn(0, size - 1)
        val b0 = bf.toInt().coerceIn(0, size - 1)
        val r1 = (r0 + 1).coerceAtMost(size - 1)
        val g1 = (g0 + 1).coerceAtMost(size - 1)
        val b1 = (b0 + 1).coerceAtMost(size - 1)

        val fr = rf - r0
        val fg = gf - g0
        val fb = bf - b0

        val c000 = lut.valueAt(r0, g0, b0)
        val c100 = lut.valueAt(r1, g0, b0)
        val c010 = lut.valueAt(r0, g1, b0)
        val c110 = lut.valueAt(r1, g1, b0)
        val c001 = lut.valueAt(r0, g0, b1)
        val c101 = lut.valueAt(r1, g0, b1)
        val c011 = lut.valueAt(r0, g1, b1)
        val c111 = lut.valueAt(r1, g1, b1)

        val out = FloatArray(3)
        for (channel in 0..2) {
            val c00 = c000[channel] + (c100[channel] - c000[channel]) * fr
            val c10 = c010[channel] + (c110[channel] - c010[channel]) * fr
            val c01 = c001[channel] + (c101[channel] - c001[channel]) * fr
            val c11 = c011[channel] + (c111[channel] - c011[channel]) * fr
            val c0 = c00 + (c10 - c00) * fg
            val c1 = c01 + (c11 - c01) * fg
            out[channel] = (c0 + (c1 - c0) * fb).coerceIn(0f, 1f)
        }
        return out
    }

    /** 对 ARGB 像素数组应用 LUT，用于封面缩略图。 */
    fun applyToArgb(lut: LutData, pixels: IntArray): IntArray {
        val out = IntArray(pixels.size)
        for (i in pixels.indices) {
            val color = pixels[i]
            val a = (color ushr 24) and 0xFF
            val r = ((color shr 16) and 0xFF) / 255f
            val g = ((color shr 8) and 0xFF) / 255f
            val b = (color and 0xFF) / 255f
            val mapped = sample(lut, r, g, b)
            val nr = (mapped[0] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val ng = (mapped[1] * 255f + 0.5f).toInt().coerceIn(0, 255)
            val nb = (mapped[2] * 255f + 0.5f).toInt().coerceIn(0, 255)
            out[i] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        return out
    }
}
