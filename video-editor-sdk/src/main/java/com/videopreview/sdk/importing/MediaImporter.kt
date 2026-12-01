package com.videopreview.sdk.importing

import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import com.videopreview.sdk.plugin.EditorCapability
import com.videopreview.sdk.plugin.EditorPlugin

data class ImportedMedia(
    val source: MediaSource,
    val metadata: MediaMetadata,
)

/**
 * 导入职责只到“URI + 元数据”。
 * Photo Picker / 权限 / ActivityResult 由宿主负责，SDK 不持有 Activity。
 */
interface MediaImporter : EditorPlugin {
    override val capabilities: Set<EditorCapability>
        get() = setOf(EditorCapability.IMPORT)

    suspend fun load(source: MediaSource): ImportedMedia
}