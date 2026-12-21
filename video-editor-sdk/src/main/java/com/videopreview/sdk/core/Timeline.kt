package com.videopreview.sdk.core

import kotlin.math.max
import kotlin.math.min

/**
 * 閫熷害娈碉細婧愯棰?[startUs, endUs) 鎸?speed 鎾斁銆? * speed < 1 涓烘參鍔ㄤ綔锛? 1 涓哄揩鏀撅紱鏈鐩栧尯闂存寜 1x銆? */
data class SpeedSegment(
    val startUs: Long,
    val endUs: Long,
    val speed: Float,
    /** 段尾速度；默认等于 speed，形成线性渐变曲线。 */
    val endSpeed: Float = speed,
) {
    val durationUs: Long get() = (endUs - startUs).coerceAtLeast(0L)

    val outputDurationUs: Long
        get() = TimelineMapper.segmentOutputDurationUs(this)

    fun sanitized(sourceDurationUs: Long): SpeedSegment? {
        val start = startUs.coerceIn(0L, sourceDurationUs)
        val end = endUs.coerceIn(start, sourceDurationUs)
        if (end <= start) {
            return null
        }
        return copy(
            startUs = start,
            endUs = end,
            speed = speed.coerceIn(0.1f, 8f),
            endSpeed = endSpeed.coerceIn(0.1f, 8f),
        )
    }
}

/**
 * 鍗?Clip 鏃堕棿杞达細婧愭椂闀?+ 澶氫釜閫熷害娈?+ 杈撳嚭鍙傛暟銆? *
 * 宸ョ▼鍙互鐞嗚В涓衡€滀竴涓?Clip 涓婃寕澶氭潯閫熷害娈碘€濓紱
 * 澶?Clip 鎷兼帴鍙互鍦ㄤ笂灞傛墿灞曪紝涓嶅奖鍝嶈繖閲岀殑杈撳嚭鏃堕棿鏄犲皠銆? */
data class TimelineState(
    val sourceDurationUs: Long = 0L,
    val segments: List<SpeedSegment> = emptyList(),
    val targetFps: Int = 30,
    val bitrate: Int? = null,
) {
    val outputDurationUs: Long
        get() = TimelineMapper.outputDurationUs(sourceDurationUs, segments)

    val hasSpeedChange: Boolean
        get() = segments.any {
            kotlin.math.abs(it.speed - 1f) > 1e-4f ||
                kotlin.math.abs(it.endSpeed - 1f) > 1e-4f
        }

    /** 婧愬尯闂村湪杈撳嚭鏃堕棿杞翠笂鐨勮寖鍥淬€?*/
    fun outputRangeForSource(startUs: Long, endUs: Long): TimeRange {
        val start = TimelineMapper.sourceToOutputUs(startUs, segments)
        val end = TimelineMapper.sourceToOutputUs(endUs, segments)
        return TimeRange(min(start, end), max(start, end))
    }
}

/**
 * 绾嚱鏁版椂闂存槧灏勶紝涓嶄緷璧?Android锛屾柟渚垮崟娴嬨€? */
object TimelineMapper {

    /** 鍘绘帀閲嶅彔/瓒婄晫娈碉紝鎸夊紑濮嬫椂闂存帓搴忋€?*/
    fun sanitize(sourceDurationUs: Long, segments: List<SpeedSegment>): List<SpeedSegment> {
        if (sourceDurationUs <= 0L) {
            return emptyList()
        }
        val sorted = segments
            .mapNotNull { it.sanitized(sourceDurationUs) }
            .sortedBy { it.startUs }
        val result = ArrayList<SpeedSegment>(sorted.size)
        var cursor = 0L
        for (segment in sorted) {
            if (segment.endUs <= cursor) {
                continue
            }
            val start = max(segment.startUs, cursor)
            val sanitized = segment.copy(startUs = start)
            if (sanitized.endUs > sanitized.startUs) {
                result.add(sanitized)
                cursor = sanitized.endUs
            }
        }
        return result
    }

    fun outputDurationUs(sourceDurationUs: Long, segments: List<SpeedSegment>): Long {
        if (sourceDurationUs <= 0L) {
            return 0L
        }
        val safe = sanitize(sourceDurationUs, segments)
        var output = 0L
        var cursor = 0L
        for (segment in safe) {
            output += segment.startUs - cursor
            output += segmentOutputDurationUs(segment)
            cursor = segment.endUs
        }
        output += sourceDurationUs - cursor
        return output.coerceAtLeast(0L)
    }

    fun sourceToOutputUs(sourceUs: Long, segments: List<SpeedSegment>): Long {
        if (sourceUs <= 0L) {
            return 0L
        }
        var output = 0L
        var cursor = 0L
        for (segment in segments) {
            if (sourceUs <= segment.startUs) {
                return output + (sourceUs - cursor)
            }
            output += segment.startUs - cursor
            if (sourceUs < segment.endUs) {
                return output + segmentSourceToOutput(segment, sourceUs - segment.startUs)
            }
            output += segmentOutputDurationUs(segment)
            cursor = segment.endUs
        }
        return output + (sourceUs - cursor)
    }

    fun outputToSourceUs(outputUs: Long, segments: List<SpeedSegment>): Long {
        if (outputUs <= 0L) {
            return 0L
        }
        var remaining = outputUs
        var source = 0L
        var cursor = 0L
        for (segment in segments) {
            val gap = segment.startUs - cursor
            if (remaining <= gap) {
                return source + remaining
            }
            remaining -= gap
            source += gap

            val segmentOutput = segmentOutputDurationUs(segment)
            if (remaining <= segmentOutput) {
                return source + segmentOutputToSource(segment, remaining)
            }
            remaining -= segmentOutput
            source += segment.durationUs
            cursor = segment.endUs
        }
        return source + remaining
    }

    fun speedAtSource(sourceUs: Long, segments: List<SpeedSegment>): Float {
        for (segment in segments) {
            if (sourceUs >= segment.startUs && sourceUs < segment.endUs) {
                val t = (sourceUs - segment.startUs).toFloat() / segment.durationUs
                return segment.speed + (segment.endSpeed - segment.speed) * t
            }
        }
        return 1f
    }

    /** 线性速度渐变段的输出时长：∫ ds / (s0 + (s1-s0)s/L)。 */
    fun segmentOutputDurationUs(segment: SpeedSegment): Long {
        val length = segment.durationUs.toDouble()
        val s0 = segment.speed.toDouble()
        val s1 = segment.endSpeed.toDouble()
        if (length <= 0.0 || s0 <= 0.0 || s1 <= 0.0) {
            return 0L
        }
        val output = if (kotlin.math.abs(s1 - s0) < 1e-6) {
            length / s0
        } else {
            length * kotlin.math.ln(s1 / s0) / (s1 - s0)
        }
        return output.toLong().coerceAtLeast(1L)
    }

    /** 段内源偏移 → 输出偏移。 */
    fun segmentSourceToOutput(segment: SpeedSegment, sourceOffsetUs: Long): Long {
        val length = segment.durationUs.toDouble()
        val x = sourceOffsetUs.toDouble().coerceIn(0.0, length)
        val s0 = segment.speed.toDouble()
        val s1 = segment.endSpeed.toDouble()
        if (length <= 0.0 || s0 <= 0.0) {
            return 0L
        }
        val output = if (kotlin.math.abs(s1 - s0) < 1e-6) {
            x / s0
        } else {
            length * kotlin.math.ln(1.0 + (s1 - s0) * x / (s0 * length)) / (s1 - s0)
        }
        return output.toLong().coerceAtLeast(0L)
    }

    /** 段内输出偏移 → 源偏移，与 segmentSourceToOutput 互逆。 */
    fun segmentOutputToSource(segment: SpeedSegment, outputOffsetUs: Long): Long {
        val length = segment.durationUs.toDouble()
        val s0 = segment.speed.toDouble()
        val s1 = segment.endSpeed.toDouble()
        if (length <= 0.0 || s0 <= 0.0) {
            return 0L
        }
        val o = outputOffsetUs.toDouble().coerceAtLeast(0.0)
        val source = if (kotlin.math.abs(s1 - s0) < 1e-6) {
            o * s0
        } else {
            val s = s0 * kotlin.math.exp((s1 - s0) * o / length)
            length * (s - s0) / (s1 - s0)
        }
        return source.toLong().coerceIn(0L, length.toLong())
    }
}
