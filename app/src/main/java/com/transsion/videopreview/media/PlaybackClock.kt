package com.transsion.videopreview.media

/**
 * 视频同步用的时钟。
 *
 * 有音频时由 AudioPlayer 实现，位置来自 AudioTrack 的播放头；
 * 没有音频时 VideoDecoder 回退到系统墙钟。
 */
interface PlaybackClock {
    /** 当前播放位置，微秒 */
    fun positionUs(): Long

    /** 每次循环/seek/重置 +1，视频据此判断是否要跟随到 seekTargetUs */
    fun generation(): Int

    /** 音频是否已经启动、可以取位置 */
    fun isClockReady(): Boolean

    /** 最近一次 seek/循环的目标位置，微秒 */
    fun seekTargetUs(): Long
}