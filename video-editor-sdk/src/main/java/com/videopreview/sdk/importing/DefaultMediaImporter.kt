package com.videopreview.sdk.importing

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 默认导入器：只读取元数据，不启动 MediaCodec。
 *
 * 兼容性回退是可选端口：
 * - 有平台解码器：完全走原来的 MediaCodec 路径。
 * - 没有平台解码器：调用注入的 [MediaNormalizer]（通常是 FFmpeg bridge），
 *   得到平台可消费的缓存文件后再返回。
 * - 没有注入 normalizer：明确失败，不隐式引入 native 依赖。
 *
 * Photo Picker / 权限仍由宿主处理。
 */
class DefaultMediaImporter(
    private val context: Context,
    private val normalizer: MediaNormalizer? = null,
) : MediaImporter {

    val id: String = "default-importer"

    override suspend fun load(source: MediaSource): ImportedMedia = withContext(Dispatchers.IO) {
        val original = read(source)
        if (original.isCompatible) {
            return@withContext ImportedMedia(source = source, metadata = original.metadata)
        }

        val fallback = normalizer
            ?: error(
                "当前设备无法解码 ${original.metadata.videoMime.ifBlank { "该视频" }}，" +
                    "且未接入兼容格式转码器"
            )

        val normalized = fallback.ensureCompatible(source)
        val normalizedResult = read(normalized)
        check(normalizedResult.isCompatible) {
            "FFmpeg 转码后仍无法被 MediaCodec 解码：" +
                normalizedResult.metadata.videoMime
        }
        ImportedMedia(
            source = normalized.copy(
                displayName = source.displayName.ifBlank { normalized.displayName },
                kind = source.kind,
            ),
            metadata = normalizedResult.metadata,
        )
    }

    private fun read(source: MediaSource): ParsedMedia {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, source.uri, null)
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoFormat == null) {
                    videoFormat = format
                } else if (mime.startsWith("audio/") && audioFormat == null) {
                    audioFormat = format
                }
            }
            val video = videoFormat ?: error("源文件没有视频轨")
            val audio = audioFormat
            val videoMime = video.getString(MediaFormat.KEY_MIME).orEmpty()
            val audioMime = audio?.getString(MediaFormat.KEY_MIME).orEmpty()

            val decodedVideo = findDecoderName(video, videoMime)
            val decodedAudio = audio?.let { findDecoderName(it, audioMime) }.orEmpty()
            return ParsedMedia(
                metadata = MediaMetadata(
                    durationUs = video.getLongSafe(MediaFormat.KEY_DURATION),
                    width = video.getIntSafe(MediaFormat.KEY_WIDTH),
                    height = video.getIntSafe(MediaFormat.KEY_HEIGHT),
                    rotationDegrees = video.getIntSafe(MediaFormat.KEY_ROTATION),
                    videoMime = videoMime,
                    videoDecoderName = decodedVideo,
                    hasAudio = audio != null,
                    audioMime = audioMime,
                    sampleRate = audio?.getIntSafe(MediaFormat.KEY_SAMPLE_RATE) ?: 0,
                    channelCount = audio?.getIntSafe(MediaFormat.KEY_CHANNEL_COUNT) ?: 0,
                    audioDecoderName = decodedAudio,
                ),
                isCompatible = decodedVideo.isNotBlank() &&
                    (audio == null || decodedAudio.isNotBlank()),
            )
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun findDecoderName(format: MediaFormat, mime: String): String {
        if (mime.isEmpty()) {
            return ""
        }
        return runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findDecoderForFormat(format)
                .orEmpty()
        }.getOrDefault("")
    }

    private fun MediaFormat.getIntSafe(key: String): Int =
        runCatching { if (containsKey(key)) getInteger(key) else 0 }.getOrDefault(0)

    private fun MediaFormat.getLongSafe(key: String): Long =
        runCatching { if (containsKey(key)) getLong(key) else 0L }.getOrDefault(0L)

    private data class ParsedMedia(
        val metadata: MediaMetadata,
        val isCompatible: Boolean,
    )
}