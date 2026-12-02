package com.videopreview.sdk.exporting

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 两段 Clip 的合成导出。
 *
 * 当前实现策略：
 * 1. 每个选中区间先由 VideoExporter 统一重新编码成中间 MP4；
 * 2. 按顺序复制视频/音频编码样本到最终 Muxer；
 * 3. 第二个 Clip 的 PTS 加上第一个 Clip 的输出时长。
 *
 * 限制：
 * - 两段素材的编码输出规格必须一致（mime/宽高/音频 sampleRate）；
 * - 两段之间是硬切，无转场；
 * - 没有音频的 Clip 目前要求 muteAudio 或两段都含音频。
 */
class CompositionExporter(private val context: Context) {

    companion object {
        private const val TAG = "CompositionExporter"
    }

    fun export(
        request: CompositionExportRequest,
        onProgress: ((Int) -> Unit)? = null,
    ): VideoExporter.Result {
        require(request.clips.isNotEmpty()) { "至少需要一个 Clip" }
        require(request.clips.size <= 2) { "当前最多支持两个 Clip" }

        val intermediates = mutableListOf<Uri>()
        var pendingUri: Uri? = null
        val outputName = "VideoComposition_${
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        }.mp4"
        val composedFile = File(context.cacheDir, "composition_$outputName")

        try {
            request.clips.forEachIndexed { index, clip ->
                Log.i(TAG, "encode clip $index: ${clip.source.uri}, ${clip.range}")
                val result = VideoExporter(context).export(
                    sourceUri = clip.source.uri,
                    muteAudio = request.muteAudio,
                    trimStartUs = clip.range.startUs,
                    trimEndUs = clip.range.endUs,
                    onProgress = { percent ->
                        val total = ((index * 100 + percent) / request.clips.size)
                            .coerceIn(0, 90)
                        onProgress?.invoke(total)
                    },
                )
                intermediates.add(result.uri)
                Log.i(TAG, "encoded clip $index -> ${result.uri}")
            }

            concatenate(
                intermediates = intermediates,
                outputFile = composedFile,
                clips = request.clips,
                muteAudio = request.muteAudio,
                onProgress = { percent ->
                    onProgress?.invoke((90 + percent / 10).coerceIn(90, 100))
                },
            )

            Log.i(TAG, "concatenated; publishing")
            return VideoExporter(context).publish(
                tempFile = composedFile,
                displayName = outputName,
            ) { uri -> pendingUri = uri }
        } catch (error: Throwable) {
            Log.e(TAG, "composition failed", error)
            pendingUri?.let { uri ->
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
            throw error
        } finally {
            intermediates.forEach { uri ->
                runCatching { context.contentResolver.delete(uri, null, null) }
            }
            runCatching { composedFile.delete() }
        }
    }

    private fun concatenate(
        intermediates: List<Uri>,
        outputFile: File,
        clips: List<ExportClip>,
        muteAudio: Boolean,
        onProgress: ((Int) -> Unit)?,
    ) {
        val extractors = mutableListOf<MediaExtractor>()
        var muxer: MediaMuxer? = null

        try {
            extractors.addAll(intermediates.map { uri ->
                MediaExtractor().apply {
                    setDataSource(context, uri, null)
                }
            })

            val first = extractors.first()
            val videoTrack = findTrack(first, "video/")
                ?: error("合成中间文件没有视频轨")
            val firstVideoFormat = first.getTrackFormat(videoTrack)
            val firstAudioTrack = if (muteAudio) null else findTrack(first, "audio/")
            val firstAudioFormat = firstAudioTrack?.let {
                first.getTrackFormat(it)
            }

            extractors.drop(1).forEachIndexed { index, extractor ->
                val currentVideo = findTrack(extractor, "video/")
                    ?: error("第 ${index + 2} 段没有视频轨")
                ensureSameFormat(
                    firstVideoFormat,
                    extractor.getTrackFormat(currentVideo),
                    "视频",
                )

                if (!muteAudio) {
                    val currentAudio = findTrack(extractor, "audio/")
                    if (firstAudioFormat == null || currentAudio == null) {
                        error("两段素材音频轨不一致")
                    }
                    ensureSameFormat(
                        firstAudioFormat,
                        extractor.getTrackFormat(currentAudio),
                        "音频",
                    )
                }
            }

            val activeMuxer = MediaMuxer(
                outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = activeMuxer
            val outputVideoTrack = activeMuxer.addTrack(firstVideoFormat)
            val outputAudioTrack = firstAudioFormat?.let { activeMuxer.addTrack(it) } ?: -1
            activeMuxer.start()
            Log.i(TAG, "muxer started")

            var offsetUs = 0L
            val info = MediaCodec.BufferInfo()
            val buffer = java.nio.ByteBuffer.allocateDirect(2 * 1024 * 1024)

            extractors.forEachIndexed { index, extractor ->
                val videoIndex = findTrack(extractor, "video/")
                    ?: error("合成中间文件没有视频轨")
                extractor.selectTrack(videoIndex)
                var clipEndUs = copyTrack(
                    extractor = extractor,
                    muxer = activeMuxer,
                    outputTrack = outputVideoTrack,
                    offsetUs = offsetUs,
                    info = info,
                    buffer = buffer,
                )

                if (outputAudioTrack >= 0) {
                    val audioIndex = findTrack(extractor, "audio/")
                    if (audioIndex != null) {
                        extractor.selectTrack(audioIndex)
                        clipEndUs = maxOf(
                            clipEndUs,
                            copyTrack(
                                extractor = extractor,
                                muxer = activeMuxer,
                                outputTrack = outputAudioTrack,
                                offsetUs = offsetUs,
                                info = info,
                                buffer = buffer,
                            ),
                        )
                    }
                }

                offsetUs = maxOf(clipEndUs, offsetUs) + 1L
                onProgress?.invoke(
                    ((index + 1) * 100 / clips.size).coerceIn(0, 100)
                )
            }

            activeMuxer.stop()
            activeMuxer.release()
            muxer = null
        } finally {
            runCatching { muxer?.release() }
            extractors.forEach { runCatching { it.release() } }
        }
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        outputTrack: Int,
        offsetUs: Long,
        info: MediaCodec.BufferInfo,
        buffer: java.nio.ByteBuffer,
    ): Long {
        var lastPtsUs = offsetUs
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                return lastPtsUs
            }
            val sampleTime = extractor.sampleTime
            val flags = extractor.sampleFlags
            if (sampleTime >= 0 &&
                flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
            ) {
                val outputPtsUs = offsetUs + sampleTime
                info.set(0, size, outputPtsUs, flags)
                muxer.writeSampleData(outputTrack, buffer, info)
                lastPtsUs = maxOf(lastPtsUs, outputPtsUs)
            }
            extractor.advance()
        }
    }

    private fun ensureSameFormat(
        expected: MediaFormat,
        actual: MediaFormat,
        label: String,
    ) {
        val expectedMime = expected.getString(MediaFormat.KEY_MIME)
        val actualMime = actual.getString(MediaFormat.KEY_MIME)
        if (expectedMime != actualMime) {
            error("${label}编码不一致：$expectedMime / $actualMime")
        }

        if (label == "视频") {
            val expectedWidth = expected.safeInt(MediaFormat.KEY_WIDTH)
            val expectedHeight = expected.safeInt(MediaFormat.KEY_HEIGHT)
            val actualWidth = actual.safeInt(MediaFormat.KEY_WIDTH)
            val actualHeight = actual.safeInt(MediaFormat.KEY_HEIGHT)
            if (expectedWidth != actualWidth || expectedHeight != actualHeight) {
                error("视频尺寸不一致：${expectedWidth}x${expectedHeight} / ${actualWidth}x${actualHeight}")
            }
        }

        if (label == "音频") {
            val expectedRate = expected.safeInt(MediaFormat.KEY_SAMPLE_RATE)
            val actualRate = actual.safeInt(MediaFormat.KEY_SAMPLE_RATE)
            if (expectedRate != actualRate) {
                error("音频采样率不一致：$expectedRate / $actualRate")
            }
        }
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (index in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(index)
                .getString(MediaFormat.KEY_MIME)
                ?: continue
            if (mime.startsWith(prefix)) {
                return index
            }
        }
        return null
    }

    private fun MediaFormat.safeInt(key: String): Int =
        runCatching { if (containsKey(key)) getInteger(key) else 0 }
            .getOrDefault(0)
}