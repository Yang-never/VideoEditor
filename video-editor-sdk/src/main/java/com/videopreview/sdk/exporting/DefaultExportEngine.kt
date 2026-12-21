package com.videopreview.sdk.exporting

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

/**
 * 默认导出引擎：把现有 VideoExporter 适配成 ExportEngine。
 *
 * 当前阶段只映射静音/区间；帧率、码率、H.265、软编、裁剪在后续版本加入。
 */
class DefaultExportEngine(
    private val context: Context,
) : ExportEngine {

    val id: String = "default-export"

    override fun export(request: ExportRequest): Flow<ExportEvent> = channelFlow {
        trySend(ExportEvent.Preparing)
        try {
            val result = VideoExporter(context).export(
                sourceUri = request.source.uri,
                muteAudio = request.config.muteAudio,
                trimStartUs = request.range.startUs,
                trimEndUs = request.range.endUs,
                timeline = request.config.timeline,
                onProgress = { percent ->
                    trySend(ExportEvent.Progress(percent))
                }
            )
            trySend(
                ExportEvent.Success(
                    uri = result.uri,
                    displayPath = result.displayPath,
                    hdrPreserved = result.hdrPreserved,
                    hdrToneMappedToSdr = result.hdrToneMappedToSdr,
                )
            )
        } catch (exception: Throwable) {
            trySend(
                ExportEvent.Failed(
                    message = exception.message ?: exception.javaClass.simpleName,
                    cause = exception,
                )
            )
        }
    }.flowOn(Dispatchers.IO)

    override fun cancel() {
        // VideoExporter 当前没有取消句柄；后续用协程+可控导出任务补齐。
    }
}