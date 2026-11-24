package com.videopreview.sdk.editor

import com.videopreview.sdk.core.EditorIntent
import com.videopreview.sdk.core.EditorStore
import com.videopreview.sdk.plugin.EditorPlugin
import com.videopreview.sdk.plugin.EditorPluginRegistry

/**
 * SDK 门面。
 *
 * 宿主只持有 VideoEditor：
 * - dispatch(EditorIntent) 改变状态
 * - observe store.state 渲染 UI
 * - 从 store.effects 执行命令或接入默认引擎
 *
 * 组件通过 EditorPluginRegistry 替换，不依赖 Activity。
 */
class VideoEditor(
    val store: EditorStore = EditorStore(),
    val plugins: EditorPluginRegistry = EditorPluginRegistry(),
) {
    fun dispatch(intent: EditorIntent) {
        store.dispatch(intent)
    }

    fun register(plugin: EditorPlugin) {
        plugins.register(plugin)
    }

    fun unregister(pluginId: String): EditorPlugin? =
        plugins.unregister(pluginId)
}