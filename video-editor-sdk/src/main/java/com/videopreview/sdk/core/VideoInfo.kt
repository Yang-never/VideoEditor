package com.videopreview.sdk.core

/**
 * 职责：纯数据类，描述一路视频轨的“静态信息”，供 UI 顶部信息条显示。
 * 不持有任何资源，可在任意线程创建/传递。
 *
 * 字段来源：
 *  - mime / width / height / rotationDegrees / durationUs 全部来自 MediaExtractor 的 track MediaFormat，
 *    所以换容器/编码（avc / hevc / vp9 / av01）都不用改代码。
 *  - decoderName 来自 MediaCodecList(REGULAR_CODECS).findDecoderForFormat()。
 */
data class VideoInfo(
    /** 视频 MIME，例如 video/avc、video/hevc、video/x-vnd.on2.vp9、video/av01 */
    val mime: String,
    /** 编码宽（未经旋转）。注意这是“显示宽”，不是 stride 宽 */
    val width: Int,
    /** 编码高（未经旋转） */
    val height: Int,
    /** 容器里的旋转元数据（0/90/180/270），来自 MediaFormat.KEY_ROTATION，缺失时为 0 */
    val rotationDegrees: Int,
    /** 时长，微秒；拿不到时为 0 */
    val durationUs: Long,
    /** 系统为这个 format 选出的解码器组件名，例如 c2.qti.avc.decoder */
    val decoderName: String,
    /** 视频轨在 extractor 里的索引，调试用 */
    val trackIndex: Int,
    /** HDR 静态信息；SDR 时为默认值。 */
    val hdr: HdrInfo = HdrInfo(),
) {
    /** 旋转 90/270 时宽高互换，UI 上显示“显示尺寸”时用它 */
    val displayWidth: Int get() = if (rotationDegrees % 180 == 0) width else height
    val displayHeight: Int get() = if (rotationDegrees % 180 == 0) height else width
}