package com.videopreview.sdk.importing

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import com.videopreview.sdk.core.HdrInfo
import com.videopreview.sdk.core.MediaMetadata
import com.videopreview.sdk.core.MediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 默认导入器：只读取元数据，不启动 MediaCodec。
 * Photo Picker / 权限仍由宿主处理。
 */
class DefaultMediaImporter(
    private val context: Context,
) : MediaImporter {

    val id: String = "default-importer"

    override suspend fun load(source: MediaSource): ImportedMedia = withContext(Dispatchers.IO) {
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

            ImportedMedia(
                source = source,
                metadata = MediaMetadata(
                    durationUs = video.getLongSafe(MediaFormat.KEY_DURATION),
                    width = video.getIntSafe(MediaFormat.KEY_WIDTH),
                    height = video.getIntSafe(MediaFormat.KEY_HEIGHT),
                    rotationDegrees = video.getIntSafe(MediaFormat.KEY_ROTATION),
                    videoMime = videoMime,
                    videoDecoderName = findDecoderName(video, videoMime),
                    hasAudio = audio != null,
                    audioMime = audioMime,
                    sampleRate = audio?.getIntSafe(MediaFormat.KEY_SAMPLE_RATE) ?: 0,
                    channelCount = audio?.getIntSafe(MediaFormat.KEY_CHANNEL_COUNT) ?: 0,
                    audioDecoderName = audio?.let { findDecoderName(it, audioMime) }.orEmpty(),
                    hdr = HdrInfo.fromFormat(
                        video,
                        videoMime,
                        video.getIntSafe(MediaFormat.KEY_WIDTH),
                        video.getIntSafe(MediaFormat.KEY_HEIGHT),
                    ),
                )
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
}