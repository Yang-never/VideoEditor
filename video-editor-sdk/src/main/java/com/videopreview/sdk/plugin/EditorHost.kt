package com.videopreview.sdk.plugin

import com.videopreview.sdk.core.EditorCommand
import com.videopreview.sdk.core.EditorState
import kotlinx.coroutines.flow.StateFlow

/**
 * 给 EditorFeature 的受控门面。
 *
 * Feature 只能通过 host.dispatch() 修改核心状态，
 * 不能直接拿 Activity/Engine 实例，避免反向依赖。
 */
interface EditorHost {
    val state: StateFlow<EditorState>
    val plugins: EditorPluginRegistry

    fun dispatch(command: EditorCommand)
    fun postMessage(message: String)
}