package com.transsion.audiopreview.media

/** 音频轨的静态信息，用于界面显示。 */
data class AudioInfo(
    val mime: String,
    val sampleRate: Int,
    val channelCount: Int,
    val decoderName: String,
)