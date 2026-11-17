package com.transsion.videopreview.media

import kotlin.math.ceil

/**
 * 时间轴缩略图采样计算。
 *
 * 只负责“算多少张、每张取什么时间”，不负责解码、裁剪或绘制。
 *
 * 张数：
 *   trackWidthPx = durationSeconds * pxPerSecond
 *   count = clamp(ceil(trackWidthPx / thumbnailSizePx), minCount, maxCount)
 *
 * 时间点（每个格子取中点）：
 *   timeUs = durationUs * (index + 0.5) / count
 */
object ThumbnailTimelineCalculator {

    const val DEFAULT_MIN_COUNT = 3
    const val DEFAULT_MAX_COUNT = 40

    data class Sample(
        val index: Int,
        val timeUs: Long,
    )

    data class Plan(
        val count: Int,
        val trackWidthPx: Float,
        val thumbnailSizePx: Int,
        val samples: List<Sample>,
    )

    fun calculateCount(
        trackWidthPx: Float,
        thumbnailSizePx: Int,
        minCount: Int = DEFAULT_MIN_COUNT,
        maxCount: Int = DEFAULT_MAX_COUNT,
    ): Int {
        require(thumbnailSizePx > 0) {
            "thumbnailSizePx must be greater than 0"
        }
        require(minCount > 0 && minCount <= maxCount) {
            "minCount must be greater than 0 and less than or equal to maxCount"
        }
        if (trackWidthPx <= 0f) {
            return minCount
        }
        val rawCount = ceil(trackWidthPx / thumbnailSizePx).toInt()
        return rawCount.coerceIn(minCount, maxCount)
    }

    fun buildSamples(durationUs: Long, count: Int): List<Sample> {
        if (durationUs <= 0L || count <= 0) {
            return emptyList()
        }
        return List(count) { index ->
            val progress = (index + 0.5) / count.toDouble()
            Sample(
                index = index,
                timeUs = (durationUs * progress)
                    .toLong()
                    .coerceIn(0L, (durationUs - 1L).coerceAtLeast(0L)),
            )
        }
    }

    fun buildPlan(
        durationUs: Long,
        pxPerSecond: Float,
        thumbnailSizePx: Int,
        minCount: Int = DEFAULT_MIN_COUNT,
        maxCount: Int = DEFAULT_MAX_COUNT,
    ): Plan? {
        if (durationUs <= 0L || pxPerSecond <= 0f || thumbnailSizePx <= 0) {
            return null
        }
        val durationSeconds = durationUs / 1_000_000f
        val trackWidthPx = durationSeconds * pxPerSecond
        val count = calculateCount(
            trackWidthPx = trackWidthPx,
            thumbnailSizePx = thumbnailSizePx,
            minCount = minCount,
            maxCount = maxCount,
        )
        return Plan(
            count = count,
            trackWidthPx = trackWidthPx,
            thumbnailSizePx = thumbnailSizePx,
            samples = buildSamples(durationUs, count),
        )
    }
}