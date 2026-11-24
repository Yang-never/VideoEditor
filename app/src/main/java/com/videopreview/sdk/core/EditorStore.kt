package com.videopreview.sdk.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * MVI Store。
 *
 * - state：唯一可变状态出口
 * - effects：一次性命令/提示，由 VideoEditor 执行
 *
 * Store 不持有 Activity、Context、MediaCodec；可独立单元测试。
 */
class EditorStore(initialState: EditorState = EditorState()) {

    private val mutableState = MutableStateFlow(initialState)
    private val mutableEffects = MutableSharedFlow<EditorEffect>(
        extraBufferCapacity = 16,
    )

    val state: StateFlow<EditorState> = mutableState.asStateFlow()
    val effects: SharedFlow<EditorEffect> = mutableEffects.asSharedFlow()

    @Synchronized
    fun dispatch(intent: EditorIntent) {
        val result = EditorReducer.reduce(mutableState.value, intent)
        mutableState.value = result.state
        result.effects.forEach { effect ->
            mutableEffects.tryEmit(effect)
        }
    }
}