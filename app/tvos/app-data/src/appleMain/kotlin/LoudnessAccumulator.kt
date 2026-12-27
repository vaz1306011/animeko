/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */
package me.him188.ani.app.domain.media.loudness

import kotlin.math.log10
import kotlin.math.pow

/**
 * 按 ITU-R BS.1770 计算整体响度, 单位为 LUFS.
 *
 * 声音可以分为不连续的多段加入, 每段之前调用 [startSection]. 所有声道的权重相同.
 */
internal class LoudnessAccumulator {
    private class Biquad(
        private val b0: Double, private val b1: Double, private val b2: Double,
        private val a1: Double, private val a2: Double,
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }
    }

    /** K 计权, 系数来自 BS.1770, 只适用于 [SAMPLE_RATE] */
    private class KWeighting {
        private val shelf =
            Biquad(1.53512485958697, -2.69169618940638, 1.19839281085285, -1.69065929318241, 0.73248077421585)
        private val highPass = Biquad(1.0, -2.0, 1.0, -1.99004745483398, 0.99007225036621)

        fun process(x: Double): Double = highPass.process(shelf.process(x))
    }

    private var filters = emptyList<KWeighting>()

    /** 当前这一段中, 每 100 ms 的能量 */
    private val steps = ArrayDeque<Double>()
    private var stepSum = 0.0
    private var stepFrames = 0

    /** 每 400 ms 的平均能量, 相邻的重叠 75% */
    private val blocks = mutableListOf<Double>()

    /** 开始与之前不连续的一段声音. */
    fun startSection() {
        filters = emptyList()
        steps.clear()
        stepSum = 0.0
        stepFrames = 0
    }

    /** @param samples 采样率为 [SAMPLE_RATE], 各声道交错排列 */
    fun add(samples: FloatArray, frameCount: Int, channelCount: Int) {
        if (filters.size != channelCount) filters = List(channelCount) { KWeighting() }
        for (frame in 0..<frameCount) {
            for (channel in 0..<channelCount) {
                val y = filters[channel].process(samples[frame * channelCount + channel].toDouble())
                stepSum += y * y
            }
            if (++stepFrames == STEP_FRAMES) finishStep()
        }
    }

    private fun finishStep() {
        steps.addLast(stepSum)
        stepSum = 0.0
        stepFrames = 0
        if (steps.size < STEPS_PER_BLOCK) return
        blocks.add(steps.sum() / (STEPS_PER_BLOCK * STEP_FRAMES))
        steps.removeFirst()
    }

    /** 忽略静音和明显较安静的部分. 没有声音时为 `null`. */
    fun loudness(): Double? {
        val audible = blocks.filter { it.toLoudness() > ABSOLUTE_THRESHOLD }
        if (audible.isEmpty()) return null
        val threshold = audible.average().toLoudness() + RELATIVE_THRESHOLD
        return audible.filter { it.toLoudness() > threshold }.average().toLoudness()
    }

    private fun Double.toLoudness() = -0.691 + 10 * log10(this)

    companion object {
        const val SAMPLE_RATE = 48000
        private const val STEP_FRAMES = SAMPLE_RATE / 10
        private const val STEPS_PER_BLOCK = 4
        private const val ABSOLUTE_THRESHOLD = -70.0
        private const val RELATIVE_THRESHOLD = -10.0
    }
}

/** 把响度为 [loudness] 的声音调整到 [TARGET_LOUDNESS] 的音量. 播放器不能放大声音, 因此最大为 1. */
fun normalizationVolume(loudness: Double): Float =
    10.0.pow((TARGET_LOUDNESS - loudness).coerceIn(MIN_GAIN, 0.0) / 20).toFloat()

/** 日本电视节目的标准响度 (ARIB TR-B32). 多数视频不低于它, 因此只降低音量就可以统一 */
private const val TARGET_LOUDNESS = -24.0
private const val MIN_GAIN = -20.0
