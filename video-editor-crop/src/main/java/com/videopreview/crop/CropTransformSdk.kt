package com.videopreview.crop

/**
 * 裁剪矩阵服务。
 *
 * 这个类不持有裁剪框，也不持有 Android Rect；
 * 裁剪框由接入工程维护，SDK 只接收归一化裁剪区域并返回 content-relative 4x4 矩阵。
 *
 * 归一化裁剪坐标约定：
 * - left/top/right/bottom 都是 content 的 [0,1]；
 * - (0,0) 是视频内容左上角，(1,1) 是右下角。
 */
object CropTransformSdk {

    /**
     * 把 content 中指定裁剪区域映射到完整 content。
     *
     * 返回 column-major 4x4 矩阵，可直接交给 TextureRenderer / ExportConfig。
     */
    fun buildCropMatrix(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): FloatArray {
        val l = left.coerceIn(0f, 0.999f)
        val t = top.coerceIn(0f, 0.999f)
        val r = right.coerceIn(l + 0.001f, 1f)
        val b = bottom.coerceIn(t + 0.001f, 1f)
        val w = (r - l).coerceAtLeast(0.001f)
        val h = (b - t).coerceAtLeast(0.001f)
        return floatArrayOf(
            1f / w, 0f, 0f, 0f,
            0f, 1f / h, 0f, 0f,
            (1f - l - r) / w, (t + b - 1f) / h, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
    }


    /**
     * 将裁剪框映射到 content 区域的 3x3 screen matrix。
     *
     * 接入工程仍然持有 crop rect，这里只接收数值，不保存任何 Rect。
     */
    fun buildCropScreenMatrix(
        base: FloatArray,
        contentLeft: Float,
        contentTop: Float,
        contentWidth: Float,
        contentHeight: Float,
        cropLeft: Float,
        cropTop: Float,
        cropRight: Float,
        cropBottom: Float,
    ): FloatArray {
        val cropWidth = (cropRight - cropLeft).coerceAtLeast(1f)
        val cropHeight = (cropBottom - cropTop).coerceAtLeast(1f)
        // 导出目标固定为完整内容区域。分别映射 x/y，保证裁剪区域
        // 无黑边地铺满输出；预览矩阵使用独立路径，不受影响。
        val scaleX = contentWidth / cropWidth
        val scaleY = contentHeight / cropHeight
        val tx = contentLeft + contentWidth / 2f -
            (cropLeft + cropRight) / 2f * scaleX
        val ty = contentTop + contentHeight / 2f -
            (cropTop + cropBottom) / 2f * scaleY
        return floatArrayOf(
            scaleX * base[0], scaleX * base[1], scaleX * base[2] + tx,
            scaleY * base[3], scaleY * base[4], scaleY * base[5] + ty,
            0f, 0f, 1f,
        )
    }

    /**
     * 组合已有 content-relative 矩阵和裁剪矩阵。
     *
     * result = base * crop，先做裁剪归一化，再应用用户缩放/平移/旋转/镜像。
     */

    /** 2D 旋转+缩放矩阵，围绕 center。 */
    fun buildRotationMatrix(
        centerX: Float,
        centerY: Float,
        degrees: Float,
        scale: Float,
    ): FloatArray {
        val rad = Math.toRadians(degrees.toDouble())
        val c = kotlin.math.cos(rad).toFloat() * scale
        val s = kotlin.math.sin(rad).toFloat() * scale
        return floatArrayOf(
            c, s, centerX - c * centerX - s * centerY,
            -s, c, centerY + s * centerX - c * centerY,
            0f, 0f, 1f,
        )
    }

    /** 旋转后的矩形包围盒，返回 left,top,right,bottom。 */
    fun rotatedBounds(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        centerX: Float,
        centerY: Float,
        degrees: Float,
    ): FloatArray {
        val rad = Math.toRadians(degrees.toDouble())
        val c = kotlin.math.cos(rad).toFloat()
        val s = kotlin.math.sin(rad).toFloat()
        val pts = floatArrayOf(left, top, right, top, right, bottom, left, bottom)
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var i = 0
        while (i < pts.size) {
            val dx = pts[i] - centerX
            val dy = pts[i + 1] - centerY
            val x = centerX + dx * c - dy * s
            val y = centerY + dx * s + dy * c
            minX = minOf(minX, x); maxX = maxOf(maxX, x)
            minY = minOf(minY, y); maxY = maxOf(maxY, y)
            i += 2
        }
        return floatArrayOf(minX, minY, maxX, maxY)
    }

    /** 3x3 列主序矩阵乘法。 */
    fun multiplyMatrix(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (row in 0 until 3) for (col in 0 until 3) {
            var sum = 0f
            for (k in 0 until 3) sum += a[k * 3 + row] * b[col * 3 + k]
            out[col * 3 + row] = sum
        }
        return out
    }

    fun compose(base: FloatArray, crop: FloatArray): FloatArray {
        require(base.size == 16 && crop.size == 16)
        val out = FloatArray(16)
        for (column in 0 until 4) {
            for (row in 0 until 4) {
                var value = 0f
                for (k in 0 until 4) {
                    value += base[k * 4 + row] * crop[column * 4 + k]
                }
                out[column * 4 + row] = value
            }
        }
        return out
    }
}
