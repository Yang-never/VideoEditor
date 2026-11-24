package com.videopreview.sdk.core

import kotlin.math.max
import kotlin.math.min

/** 时间区间；统一使用微秒，避免 progress / us / ms 混用。 */
data class TimeRange(
    val startUs: Long,
    val endUs: Long,
) {
    val durationUs: Long
        get() = (endUs - startUs).coerceAtLeast(0L)

    val isValid: Boolean
        get() = startUs >= 0L && endUs > startUs

    fun clampTo(durationUs: Long): TimeRange {
        if (durationUs <= 0L) {
            return Full
        }
        val safeStart = startUs.coerceIn(0L, durationUs)
        val safeEnd = endUs.coerceIn(safeStart, durationUs)
        return TimeRange(safeStart, safeEnd)
    }

    /** 把 0..1 的 UI 选区换算成时间区间。 */
    companion object {
        val Full = TimeRange(0L, Long.MAX_VALUE)

        fun of(startUs: Long, endUs: Long): TimeRange =
            TimeRange(startUs.coerceAtLeast(0L), endUs.coerceAtLeast(0L))

        fun fromProgress(
            startProgress: Float,
            endProgress: Float,
            durationUs: Long,
        ): TimeRange {
            if (durationUs <= 0L) {
                return Full
            }
            val start = (durationUs * startProgress.coerceIn(0f, 1f)).toLong()
            val end = (durationUs * endProgress.coerceIn(0f, 1f)).toLong()
            return TimeRange(
                startUs = min(start, end),
                endUs = max(start, end),
            ).clampTo(durationUs)
        }
    }
}