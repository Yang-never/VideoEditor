package com.videopreview.sdk.hdr

/**
 * HLG（BT.2100）色彩数学的 CPU 参考实现。
 *
 * GLSL 里的实现与这里保持同一组常量；
 * 这个类只用于单元测试 / 文档 / 调试，不参与每帧渲染。
 */
object HlgColor {

    /** BT.2100 HLG OETF 常量 */
    const val A = 0.17883277
    const val B = 0.28466892
    const val C = 0.55991073

    /** 亮度权重（BT.2020） */
    val LUMA_2020 = doubleArrayOf(0.2627, 0.6780, 0.0593)

    /** 场景线性光 → HLG 信号（OETF）。 */
    fun oetf(linear: Double): Double {
        val e = linear.coerceIn(0.0, 1.0)
        return if (e <= 1.0 / 12.0) {
            kotlin.math.sqrt(3.0 * e)
        } else {
            A * kotlin.math.ln(12.0 * e - B) + C
        }
    }

    /** HLG 信号 → 场景线性光（逆 OETF）。 */
    fun inverseOetf(signal: Double): Double {
        val v = signal.coerceIn(0.0, 1.0)
        return if (v <= 0.5) {
            v * v / 3.0
        } else {
            (kotlin.math.exp((v - C) / A) + B) / 12.0
        }
    }

    fun luminance(rgb: DoubleArray): Double =
        rgb[0] * LUMA_2020[0] + rgb[1] * LUMA_2020[1] + rgb[2] * LUMA_2020[2]

    /**
     * HLG OOTF：场景线性光 → 显示线性光。
     * Fd = Y^(γ-1) * E，参考 γ = 1.2。
     */
    fun ootf(rgb: DoubleArray, gamma: Double = 1.2): DoubleArray {
        val y = luminance(rgb).coerceAtLeast(1e-6)
        val scale = Math.pow(y, gamma - 1.0)
        return doubleArrayOf(rgb[0] * scale, rgb[1] * scale, rgb[2] * scale)
    }

    /** BT.2020 → BT.709（线性光，D65）。 */
    fun bt2020ToBt709(rgb: DoubleArray): DoubleArray = doubleArrayOf(
        1.6605 * rgb[0] - 0.5876 * rgb[1] - 0.0728 * rgb[2],
        -0.1246 * rgb[0] + 1.1329 * rgb[1] - 0.0083 * rgb[2],
        -0.0182 * rgb[0] - 0.1006 * rgb[1] + 1.1187 * rgb[2],
    )
}
