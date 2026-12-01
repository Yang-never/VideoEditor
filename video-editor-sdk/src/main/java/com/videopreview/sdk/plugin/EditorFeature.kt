package com.videopreview.sdk.plugin

import com.videopreview.sdk.core.EditorIntent
import kotlinx.coroutines.flow.StateFlow

/** Feature 自己发布的扩展状态；不要塞进核心 EditorState。 */
interface EditorFeatureState

/**
 * 可插拔功能扩展。
 *
 * 未来图片、LivePhoto、滤镜、调节、变换、遮罩、截屏等功能：
 * - 实现 EditorFeature
 * - 注册到 EditorPluginRegistry
 * - 通过 FeatureIntent 接收自己的输入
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
     * 返回 true 表示该 Feature 已消费这个 FeatureIntent。
     * false 交给下一个组件或核心 reducer。
     */
    fun handle(intent: EditorIntent.Feature): Boolean = false
}