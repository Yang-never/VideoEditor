package com.videopreview.sdk.exporting

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn

class DefaultCompositionExportEngine(
    private val context: Context,
) : CompositionExportEngine {

    override fun export(request: CompositionExportRequest): Flow<ExportEvent> =
        channelFlow {
            trySend(ExportEvent.Preparing)
            try {
                val result = CompositionExporter(context).export(request) { percent ->
                    trySend(ExportEvent.Progress(percent))
                }
                trySend(
                    ExportEvent.Success(
                        uri = result.uri,
                        displayPath = result.displayPath,
                    )
                )
            } catch (error: Throwable) {
                trySend(
                    ExportEvent.Failed(
                        message = error.message ?: error.javaClass.simpleName,
                        cause = error,
                    )
                )
            }
        }.flowOn(Dispatchers.IO)

    override fun cancel() = Unit
}