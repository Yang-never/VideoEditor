package com.videopreview.sdk.exporting

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.util.Log

/**
 * 设备 HDR 编码能力探测。
 *
 * 只回答一个问题：这台设备能不能把 10bit / BT.2020 / HLG 的帧
 * 用 HEVC Main10 编码出来。不能就回退 SDR，绝不静默丢 HDR。
 */
object HdrCodecSupport {

    private const val TAG = "HdrCodecSupport"

    data class HevcEncoder(
        val name: String,
        val supportsMain10: Boolean,
    )

    /**
     * 找支持 Surface 输入、Main10、且能覆盖目标尺寸/帧率的 HEVC 编码器。
     * 找不到返回 null。
     */
    fun findHevcMain10Encoder(
        width: Int,
        height: Int,
        frameRate: Int,
    ): HevcEncoder? {
        val codecList = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS) }
            .getOrNull() ?: return null

        for (info in codecList.codecInfos) {
            if (!info.isEncoder) {
                continue
            }
            if (info.supportedTypes.none { it.equals("video/hevc", ignoreCase = true) }) {
                continue
            }
            val caps = runCatching { info.getCapabilitiesForType("video/hevc") }
                .getOrNull() ?: continue
            if (!caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)) {
                continue
            }
            val supportsMain10 = caps.profileLevels.any { level ->
                level.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                    level.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                    level.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            }
            if (!supportsMain10) {
                continue
            }
            val sizeSupported = runCatching {
                val videoCaps = caps.videoCapabilities ?: return@runCatching true
                videoCaps.isSizeSupported(width, height) ||
                    videoCaps.areSizeAndRateSupported(width, height, frameRate.toDouble())
            }.getOrDefault(true)
            if (!sizeSupported) {
                continue
            }
            Log.i(TAG, "HEVC Main10 编码器：${info.name}")
            return HevcEncoder(info.name, true)
        }

        Log.w(TAG, "没有找到可用的 HEVC Main10 编码器")
        return null
    }
}
