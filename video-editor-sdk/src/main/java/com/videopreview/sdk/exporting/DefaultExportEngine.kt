package com.videopreview.sdk.exporting

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

/**
 * 默认导出引擎：把现有 VideoExporter 适配成 ExportEngine。
 *
 * 导出链路只走 MediaCodec/GLES：MVI 命令、变换矩阵和编码实现都不感知任何
 * 外部转码器，导出源就是用户选中的原始媒体。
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
                transform = request.config.transform,
                outputAspect = request.config.outputAspect,
                outputWidth = request.config.outputWidth,
                outputHeight = request.config.outputHeight,
                onProgress = { percent ->
                    trySend(ExportEvent.Progress(percent))
                }
            )
            trySend(
                ExportEvent.Success(
                    uri = result.uri,
                    displayPath = result.displayPath,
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