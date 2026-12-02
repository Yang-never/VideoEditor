package com.videopreview.sdk.plugin

import com.videopreview.sdk.core.EditorCommand
import kotlinx.coroutines.flow.StateFlow

/** Feature 自己发布的扩展状态；不要塞进核心 EditorState。 */
interface EditorFeatureState

/**
 * 可插拔功能扩展。
 *
 * 未来图片、LivePhoto、滤镜、调节、变换、遮罩、截屏等功能：
 * - 实现 EditorFeature
 * - 注册到 EditorPluginRegistry
 * - 通过 EditorCommand.Feature 接收自己的输入
 * - 通过 host.dispatch() 回写核心 EditorState
 *
 * Feature 自己拥有扩展状态/UI 数据，核心 EditorState 不膨胀。
 */
interface EditorFeature : EditorPlugin {

    /** 可选：Feature 自己的状态流，由 Feature 自己定义类型。 */
    val state: StateFlow<out EditorFeatureState>?
        get() = null

    fun attach(host: EditorHost) = Unit
    fun detach() = Unit

    /**
     * 返回 true 表示该 Feature 已消费这个 FeatureCommand。
     */
    fun handle(command: EditorCommand.Feature): Boolean = false
}