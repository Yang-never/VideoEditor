package com.videopreview.sdk.core

import android.net.Uri

/** 媒体类型；图片/LivePhoto 通过同一入口扩展。 */
enum class MediaKind {
    VIDEO,
    IMAGE,
    LIVE_PHOTO,
}

/** 导入后的媒体来源；只描述“选了什么”，不包含解码状态。 */
data class MediaSource(
    val uri: Uri,
    val displayName: String = "",
    val kind: MediaKind = MediaKind.VIDEO,
    /** True only for a cache file produced by an injected compatibility normalizer. */
    val isNormalized: Boolean = false,
)

/**
 * 媒体元数据统一模型。
 *
 * 把原来分散在 VideoInfo / AudioInfo / Activity 字段里的信息收敛成一个不可变快照。
 * SDK 外部只依赖这个模型，不直接依赖 MediaExtractor / MediaCodec。
 */
data class MediaMetadata(
    val durationUs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val rotationDegrees: Int = 0,
    val videoMime: String = "",
    val videoDecoderName: String = "",
    val hasAudio: Boolean = false,
    val audioMime: String = "",
    val sampleRate: Int = 0,
    val channelCount: Int = 0,
    val audioDecoderName: String = "",
) {
    val displayWidth: Int
        get() = if (rotationDegrees % 180 == 0) width else height

    val displayHeight: Int
        get() = if (rotationDegrees % 180 == 0) height else width
}