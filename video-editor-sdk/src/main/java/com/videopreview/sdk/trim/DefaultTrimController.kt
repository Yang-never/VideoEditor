package com.videopreview.sdk.trim

import com.videopreview.sdk.core.TimeRange

/** 默认区间裁剪：只维护不可变 TimeRange。 */
class DefaultTrimController : TrimController {

    override val id: String = "default-trim"

    private var current = TimeRange.Full

    override fun setRange(range: TimeRange) {
        current = range
    }

    override fun range(): TimeRange = current

    override fun reset(durationUs: Long) {
        current = TimeRange.Full.clampTo(durationUs)
    }
}