package com.videopreview.sdk.exporting

import android.content.Context
import com.videopreview.sdk.importing.MediaNormalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

/**
 * 默认导出引擎：把现有 VideoExporter 适配成 ExportEngine。
 *
 * 兼容格式回退是可选的：只有宿主注入了 [MediaNormalizer] 才会在导出前
 * 把平台无法解码的源转成硬件可消费的缓存文件。原 MVI 命令和
 * MediaCodec/GLES 导出实现均不感知 FFmpeg。
 */
class DefaultExportEngine(
    private val context: Context,
    private val normalizer: MediaNormalizer? = null,
) : ExportEngine {

    val id: String = "default-export"

    override fun export(request: ExportRequest): Flow<ExportEvent> = channelFlow {
        trySend(ExportEvent.Preparing)
        try {
            val effectiveSource = normalizer?.ensureCompatible(request.source)
                ?: request.source
            val result = VideoExporter(context).export(
                sourceUri = effectiveSource.uri,
                muteAudio = request.config.muteAudio,
                trimStartUs = request.range.startUs,
                trimEndUs = request.range.endUs,
                transform = request.config.transform,
                outputAspect = request.config.outputAspect,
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
        normalizer?.cancel()
        // VideoExporter 当前没有取消句柄；后续用协程+可控导出任务补齐。
    }
}