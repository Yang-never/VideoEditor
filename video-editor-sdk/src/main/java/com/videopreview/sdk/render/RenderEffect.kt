package com.videopreview.sdk.render

import com.videopreview.sdk.plugin.EditorPlugin

/**
 * 一帧 GL 纹理描述。
 *
 * textureId 由 Preview/Export 引擎的 EGL 上下文创建；
 * RenderEffect 只能在同一个 EGL 上下文中处理它。
 */
data class RenderFrame(
    val textureId: Int,
    val width: Int,
    val height: Int,
    val ptsUs: Long,
)

/**
 * 预览/导出共享的渲染效果扩展点。
 *
 * 滤镜、调节、变换、遮罩可以各自实现 RenderEffect：
 * 同一个实例同时交给 PreviewEngine 和 ExportEngine，
 * 避免预览与导出两套效果参数分叉。
 */
interface RenderEffect : EditorPlugin {
    val order: Int
        get() = 0

    fun apply(frame: RenderFrame): RenderFrame
    fun release() = Unit
}