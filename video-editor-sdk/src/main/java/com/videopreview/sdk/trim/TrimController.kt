package com.videopreview.sdk.trim

import com.videopreview.sdk.core.TimeRange
import com.videopreview.sdk.plugin.EditorPlugin

/**
 * 区间裁剪只负责区间状态，不负责 UI 绘制、不负责导出。
 * 默认实现由 TimeRange 驱动；自定义插件可接入吸附、关键帧等策略。
 */
interface TrimController : EditorPlugin {
    fun setRange(range: TimeRange)
    fun range(): TimeRange
    fun reset(durationUs: Long)
}