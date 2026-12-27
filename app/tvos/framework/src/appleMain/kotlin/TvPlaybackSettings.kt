/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.him188.ani.app.data.models.preference.HlsAdFilteringMode
import me.him188.ani.app.data.models.preference.VideoScaffoldConfig
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.media.loudness.VolumeNormalizationSetting
import me.him188.ani.utils.coroutines.childScope

/** 只有开和关的播放设置 */
enum class TvPlaybackOption {
    /** 播放结束后自动播放下一集 */
    AUTO_PLAY_NEXT,

    /** 播放到 90% 时标记看过 */
    AUTO_MARK_WATCHED,

    /** 播放到片头或片尾时提示跳过, 见 [TvOpEdSkipper] */
    SKIP_OP_ED,

    /** 播放出错时换到其他数据源 */
    AUTO_SWITCH_SOURCE,

    /** 播放时选择的倍速用于之后的所有播放 */
    REMEMBER_SPEED,

    /** 统一不同视频的音量, 见 [TvVolumeNormalizer] */
    NORMALIZE_VOLUME,
}

/** 对哪些数据源过滤视频中插入的广告. 过滤由上游的 `HlsManifestFilter` 完成. */
enum class TvAdFilterMode(internal val upstream: HlsAdFilteringMode) {
    ALL(HlsAdFilteringMode.ALL),

    /** 只过滤订阅标记为含有广告的数据源 */
    SMART(HlsAdFilteringMode.SMART),
    OFF(HlsAdFilteringMode.OFF),
}

class TvPlaybackSettingsState internal constructor(
    private val enabledOptions: Set<TvPlaybackOption>,
    /** 开始播放时的倍速 */
    val speed: Float,
    val speedOptions: List<Float>,
    val adFilterMode: TvAdFilterMode,
) {
    fun isEnabled(option: TvPlaybackOption): Boolean = option in enabledOptions
}

/**
 * 读取和修改播放设置. 设置由所有账号共用. 不再使用时必须 [close].
 *
 * 必须在主线程使用, 回调也在主线程执行. [close] 之前的修改总会保存.
 */
class TvPlaybackSettings(
    application: TvApplication,
    onUpdate: (TvPlaybackSettingsState) -> Unit,
) {
    private val settings = application.koin.get<SettingsRepository>()
    private val volumeNormalization = application.koin.get<VolumeNormalizationSetting>()
    private val writeScope = application.scope
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            combine(
                settings.videoScaffoldConfig.flow.distinctUntilChanged(),
                volumeNormalization.enabled,
                ::Pair,
            ).collect { (config, normalizeVolume) ->
                onUpdate(
                    TvPlaybackSettingsState(
                        enabledOptions = buildSet {
                            if (config.autoPlayNext) add(TvPlaybackOption.AUTO_PLAY_NEXT)
                            if (config.autoMarkDone) add(TvPlaybackOption.AUTO_MARK_WATCHED)
                            if (config.autoSkipOpEd) add(TvPlaybackOption.SKIP_OP_ED)
                            if (config.autoSwitchMediaOnPlayerError) add(TvPlaybackOption.AUTO_SWITCH_SOURCE)
                            if (config.rememberPlaybackSpeed) add(TvPlaybackOption.REMEMBER_SPEED)
                            if (normalizeVolume) add(TvPlaybackOption.NORMALIZE_VOLUME)
                        },
                        speed = config.playbackSpeed,
                        speedOptions = config.speedOptions(),
                        adFilterMode = TvAdFilterMode.entries.first {
                            it.upstream == config.effectiveHlsAdFilteringMode
                        },
                    ),
                )
            }
        }
    }

    fun setEnabled(option: TvPlaybackOption, enabled: Boolean) {
        if (option == TvPlaybackOption.NORMALIZE_VOLUME) {
            writeScope.launch(Dispatchers.Main) { volumeNormalization.setEnabled(enabled) }
        } else {
            update { withOption(option, enabled) }
        }
    }

    private fun VideoScaffoldConfig.withOption(option: TvPlaybackOption, enabled: Boolean): VideoScaffoldConfig =
        when (option) {
            TvPlaybackOption.AUTO_PLAY_NEXT -> copy(autoPlayNext = enabled)
            TvPlaybackOption.AUTO_MARK_WATCHED -> copy(autoMarkDone = enabled)
            TvPlaybackOption.SKIP_OP_ED -> copy(autoSkipOpEd = enabled)
            TvPlaybackOption.AUTO_SWITCH_SOURCE -> copy(autoSwitchMediaOnPlayerError = enabled)
            TvPlaybackOption.REMEMBER_SPEED -> copy(rememberPlaybackSpeed = enabled)
            // 不保存在 VideoScaffoldConfig 中
            TvPlaybackOption.NORMALIZE_VOLUME -> this
        }

    fun setSpeed(speed: Float) = update { copy(playbackSpeed = speed) }

    /** 从下一次加载视频时开始生效. */
    fun setAdFilterMode(mode: TvAdFilterMode) = update { copy(hlsAdFilteringMode = mode.upstream) }

    fun close() = scope.cancel()

    private fun update(block: VideoScaffoldConfig.() -> VideoScaffoldConfig) {
        writeScope.launch(Dispatchers.Main) { settings.videoScaffoldConfig.update(block) }
    }
}

/** 可以选择的倍速, 每级 0.25 */
internal fun VideoScaffoldConfig.speedOptions(): List<Float> =
    (1..16).map { it * 0.25f }.filter { it in minPlaybackSpeed..maxPlaybackSpeed }
