package com.videopreview.sdk.audio

import com.videopreview.sdk.core.SpeedSegment
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * PCM 时间拉伸（WSOLA：Waveform Similarity Overlap-Add）。
 *
 * 输入/输出都是交错 PCM 16bit；用于慢动作导出的音频变速。
 * 只做时间轴拉伸，不改音高。
 */
object PcmTimeStretch {

    fun stretchTimeline(
        pcm: ShortArray,
        channels: Int,
        sampleRate: Int,
        sourceDurationUs: Long,
        segments: List<SpeedSegment>,
    ): ShortArray {
        if (pcm.isEmpty() || channels <= 0 || sampleRate <= 0) {
            return pcm
        }
        val totalFrames = pcm.size / channels
        if (segments.isEmpty()) {
            return pcm.copyOf()
        }
        val output = ArrayList<Short>(pcm.size)
        var cursorFrame = 0
        for (segment in segments) {
            val startFrame = usToFrame(segment.startUs, sampleRate).coerceIn(0, totalFrames)
            val endFrame = usToFrame(segment.endUs, sampleRate).coerceIn(startFrame, totalFrames)
            copyFrames(pcm, channels, cursorFrame, startFrame, output)
            val speed = ((segment.speed + segment.endSpeed) / 2f).coerceIn(0.1f, 8f)
            val stretched = stretchSegment(
                pcm = pcm,
                channels = channels,
                fromFrame = startFrame,
                toFrame = endFrame,
                speed = speed,
            )
            stretched.forEach { output.add(it) }
            cursorFrame = endFrame
        }
        copyFrames(pcm, channels, cursorFrame, totalFrames, output)
        return output.toShortArray()
    }

    private fun stretchSegment(
        pcm: ShortArray,
        channels: Int,
        fromFrame: Int,
        toFrame: Int,
        speed: Float,
    ): ShortArray {
        val inputFrames = toFrame - fromFrame
        if (inputFrames <= 0) {
            return ShortArray(0)
        }
        val frameSize = 1024
        val hopOut = frameSize / 2
        val hopIn = max(1, (hopOut * speed).roundToInt())
        val search = 256
        val outputFrames = max(1, (inputFrames / speed).roundToInt() + frameSize)
        val output = FloatArray(outputFrames * channels)
        val window = FloatArray(frameSize) { index ->
            (0.5 - 0.5 * kotlin.math.cos(2.0 * Math.PI * index / (frameSize - 1))).toFloat()
        }

        var outFrame = 0
        var expectedInFrame = fromFrame
        while (outFrame < outputFrames) {
            val analysisStart = findBestOffset(
                pcm = pcm,
                channels = channels,
                expectedFrame = expectedInFrame,
                minFrame = fromFrame,
                maxFrame = max(fromFrame, toFrame - frameSize),
                search = search,
                referenceFrame = expectedInFrame - hopIn,
                referenceOutFrame = outFrame - hopOut,
                output = output,
                window = window,
            )
            for (index in 0 until frameSize) {
                val sourceFrame = analysisStart + index
                if (sourceFrame >= toFrame) {
                    break
                }
                val outIndex = outFrame + index
                if (outIndex >= outputFrames) {
                    break
                }
                val gain = window[index]
                for (channel in 0 until channels) {
                    output[outIndex * channels + channel] +=
                        pcm[sourceFrame * channels + channel] * gain
                }
            }
            outFrame += hopOut
            expectedInFrame += hopIn
        }

        val result = ShortArray(output.size)
        for (index in output.indices) {
            result[index] = output[index].coerceIn(-32768f, 32767f).toInt().toShort()
        }
        return result
    }

    private fun findBestOffset(
        pcm: ShortArray,
        channels: Int,
        expectedFrame: Int,
        minFrame: Int,
        maxFrame: Int,
        search: Int,
        referenceFrame: Int,
        referenceOutFrame: Int,
        output: FloatArray,
        window: FloatArray,
    ): Int {
        if (maxFrame <= minFrame) {
            return minFrame.coerceAtLeast(0)
        }
        val start = (expectedFrame - search).coerceIn(minFrame, maxFrame)
        val end = (expectedFrame + search).coerceIn(minFrame, maxFrame)
        var best = expectedFrame.coerceIn(minFrame, maxFrame)
        var bestScore = Double.NEGATIVE_INFINITY
        for (candidate in start..end) {
            var score = 0.0
            for (index in 0 until 256) {
                val source = candidate + index
                if (source >= pcm.size / channels) {
                    break
                }
                val refOut = referenceOutFrame + index
                if (refOut < 0 || refOut >= output.size / channels) {
                    continue
                }
                val a = pcm[source * channels].toDouble()
                val b = output[refOut * channels].toDouble() * window[index]
                score += a * b
            }
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best
    }

    private fun copyFrames(
        pcm: ShortArray,
        channels: Int,
        fromFrame: Int,
        toFrame: Int,
        output: MutableList<Short>,
    ) {
        if (toFrame <= fromFrame) {
            return
        }
        val start = fromFrame * channels
        val end = min(pcm.size, toFrame * channels)
        for (index in start until end) {
            output.add(pcm[index])
        }
    }

    private fun usToFrame(us: Long, sampleRate: Int): Int =
        ((us.coerceAtLeast(0L) * sampleRate) / 1_000_000L).toInt()
}
