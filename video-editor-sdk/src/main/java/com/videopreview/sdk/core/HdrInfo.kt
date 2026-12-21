package com.videopreview.sdk.core

import android.media.MediaCodecInfo
import android.media.MediaFormat

/**
 * 动态范围类型。
 *
 * 只做“识别 + 描述”，不参与渲染；
 * 渲染策略由导出策略与设备能力决定。
 */
enum class HdrType {
    SDR,
    HDR10,
    HLG,
    DOLBY_VISION,
    UNKNOWN,
}

/**
 * 一路视频轨的 HDR 静态信息。
 *
 * 数据全部来自 MediaExtractor 的 MediaFormat 颜色键：
 *  - KEY_COLOR_STANDARD / KEY_COLOR_TRANSFER / KEY_COLOR_RANGE
 *  - KEY_PROFILE / KEY_LEVEL（用于推断 10bit）
 *
 * 注意：HLG 不带静态母版元数据（mdcv/clli），所以没有字段是正常的。
 */
data class HdrInfo(
    val type: HdrType = HdrType.SDR,
    val colorStandard: Int = 0,
    val colorTransfer: Int = 0,
    val colorRange: Int = 0,
    val profile: Int = 0,
    val level: Int = 0,
    val bitDepth: Int = 8,
    val width: Int = 0,
    val height: Int = 0,
) {
    val isHdr: Boolean
        get() = type == HdrType.HLG || type == HdrType.HDR10 || type == HdrType.DOLBY_VISION

    /** 是否 10bit 源；导出 10bit 编码的前提。 */
    val isTenBit: Boolean
        get() = bitDepth >= 10

    val label: String
        get() = when (type) {
            HdrType.SDR -> "SDR"
            HdrType.HDR10 -> "HDR10"
            HdrType.HLG -> "HLG"
            HdrType.DOLBY_VISION -> "Dolby Vision"
            HdrType.UNKNOWN -> "未知"
        }

    companion object {
        // MediaFormat 颜色键的语义值（H.273 / Android MediaFormat）
        const val COLOR_STANDARD_BT709 = 1
        const val COLOR_STANDARD_BT2020 = 6
        const val COLOR_TRANSFER_SDR = 3
        const val COLOR_TRANSFER_ST2084 = 6
        const val COLOR_TRANSFER_HLG = 7
        const val COLOR_RANGE_LIMITED = 2

        fun fromFormat(
            format: MediaFormat,
            mime: String = "",
            width: Int = 0,
            height: Int = 0,
        ): HdrInfo {
            val standard = format.intOrZero(MediaFormat.KEY_COLOR_STANDARD)
            val transfer = format.intOrZero(MediaFormat.KEY_COLOR_TRANSFER)
            val range = format.intOrZero(MediaFormat.KEY_COLOR_RANGE)
            val profile = format.intOrZero(MediaFormat.KEY_PROFILE)
            val level = format.intOrZero(MediaFormat.KEY_LEVEL)

            val main10 = profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
            val bitDepth = if (main10) 10 else 8

            val type = when {
                mime.startsWith("video/dolby-vision") -> HdrType.DOLBY_VISION
                transfer == COLOR_TRANSFER_ST2084 -> HdrType.HDR10
                transfer == COLOR_TRANSFER_HLG -> HdrType.HLG
                standard == COLOR_STANDARD_BT2020 && main10 -> HdrType.UNKNOWN
                else -> HdrType.SDR
            }

            return HdrInfo(
                type = type,
                colorStandard = standard,
                colorTransfer = transfer,
                colorRange = range,
                profile = profile,
                level = level,
                bitDepth = bitDepth,
                width = width,
                height = height,
            )
        }

        private fun MediaFormat.intOrZero(key: String): Int {
            if (!containsKey(key)) {
                return 0
            }
            return runCatching { getInteger(key) }.getOrDefault(0)
        }
    }
}
