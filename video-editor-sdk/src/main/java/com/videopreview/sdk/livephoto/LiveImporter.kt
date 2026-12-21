package com.videopreview.sdk.livephoto

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * LivePhoto 编辑会话：组合现有 VideoEditor 与 LivePhoto 解析/封装。
 * 不修改 VideoEditor 的 MVI 状态机，只在外层提供 LivePhoto 专属状态。
 */
class LiveImporter(
    private val context: Context,
    val sourceUri: Uri,
) {

    data class State(
        val info: LivePhotoParser.Parsed? = null,
        val coverPositionUs: Long = 0L,
        val coverChanged: Boolean = false,
        val loading: Boolean = false,
        val error: String? = null,
    )

    private val mutableState = MutableStateFlow(State(loading = true))
    val state: StateFlow<State> = mutableState.asStateFlow()

    suspend fun load(): LivePhotoParser.Parsed? = withContext(Dispatchers.IO) {
        mutableState.value = mutableState.value.copy(loading = true, error = null)
        val parsed = LivePhotoParser.parse(context, sourceUri)
        mutableState.value = if (parsed == null) {
            mutableState.value.copy(
                loading = false,
                error = "不是可编辑的 LivePhoto",
            )
        } else {
            State(
                info = parsed,
                coverPositionUs = parsed.coverPtsUs,
                coverChanged = false,
                loading = false,
            )
        }
        parsed
    }

    fun setCover(positionUs: Long) {
        val current = mutableState.value
        if (current.info == null) {
            return
        }
        mutableState.value = current.copy(
            coverPositionUs = positionUs.coerceAtLeast(0L),
            coverChanged = true,
        )
    }

    fun export(
        trimStartUs: Long,
        trimEndUs: Long,
        muteAudio: Boolean,
        onProgress: ((Int) -> Unit)? = null,
    ): LivePhotoExporter.Result {
        val current = mutableState.value
        val info = current.info ?: error("LivePhoto 尚未加载")
        return LivePhotoExporter(context).export(
            info = info,
            trimStartUs = trimStartUs,
            trimEndUs = trimEndUs,
            muteAudio = muteAudio,
            coverPositionUs = current.coverPositionUs,
            coverChanged = current.coverChanged,
            onProgress = onProgress,
        )
    }

    fun release() {
        val info = mutableState.value.info ?: return
        info.jpegFile.delete()
        info.primaryFile.delete()
        info.videoFile.delete()
        mutableState.value = State()
    }
}
