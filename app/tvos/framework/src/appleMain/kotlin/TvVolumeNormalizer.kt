/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */
package me.him188.ani.tvos

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import me.him188.ani.app.domain.media.loudness.MediaLoudnessMeter
import me.him188.ani.app.domain.media.loudness.VolumeNormalizationSetting
import me.him188.ani.app.domain.media.loudness.normalizationVolume
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import org.koin.core.Koin
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.features.AudioLevelController
import org.openani.mediamp.source.UriMediaData
import kotlin.math.pow
import kotlin.time.Duration.Companion.milliseconds

/**
 * 使不同番剧和数据源的音量一致: 由 [MediaLoudnessMeter] 估计每个视频的响度, 再调整播放器的音量.
 *
 * 同一个视频内使用固定的音量, 因此不改变其中安静和响亮部分的差别.
 * 得到结果之前使用上一个视频的音量, 无法估计时恢复原来的音量.
 */
internal class TvVolumeNormalizer(
    koin: Koin,
    private val player: MediampPlayer,
) {
    private val meter = koin.get<MediaLoudnessMeter>()
    private val setting = koin.get<VolumeNormalizationSetting>()

    /** 必须在主线程调用. */
    suspend fun run() {
        val controller = player.features[AudioLevelController] ?: return
        combine(setting.enabled, player.mediaData, ::Pair).distinctUntilChanged().collectLatest { (enabled, data) ->
            if (!enabled) {
                controller.fadeTo(1f)
                return@collectLatest
            }
            // 开始播放前就设置, 避免开头的音量突然变化
            if (data == null) controller.setVolume(latestVolume) else controller.fadeTo(latestVolume)
            if (data !is UriMediaData) return@collectLatest
            var isMeasured = false
            try {
                meter.measure(data, beforeSample = ::awaitSmoothPlayback).collectLatest { loudness ->
                    isMeasured = true
                    latestVolume = normalizationVolume(loudness)
                    logger.info { "Loudness: $loudness LUFS, volume: $latestVolume" }
                    controller.fadeTo(latestVolume)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Failed to measure loudness" }
            }
            if (!isMeasured) {
                latestVolume = 1f
                controller.fadeTo(latestVolume)
            }
        }
    }

    /** 优先保证播放流畅. 暂停时用户可能在拖动进度条, 不与预览画面争用网络. */
    private suspend fun awaitSmoothPlayback() {
        player.state.first { it.mediaStatus == MediaStatus.Ready && it.playWhenReady && !it.isBuffering }
    }

    /** 逐渐改变音量, 避免播放中突然变化. */
    private suspend fun AudioLevelController.fadeTo(target: Float) {
        val start = volume.value
        if (start == target) return
        if (start > 0) {
            for (step in 1..<FADE_STEPS) {
                setVolume(start * (target / start).pow(step.toFloat() / FADE_STEPS))
                delay(FADE_INTERVAL)
            }
        }
        setVolume(target)
    }

    private companion object {
        private val logger = logger<TvVolumeNormalizer>()
        private const val FADE_STEPS = 20
        private val FADE_INTERVAL = 50.milliseconds

        /** 最近播放的视频的音量. 只在主线程访问 */
        private var latestVolume = 1f
    }
}
