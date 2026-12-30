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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.him188.ani.app.data.models.preference.HlsAdFilteringMode
import me.him188.ani.app.data.models.preference.VideoEnhancementDefaultMode
import me.him188.ani.app.data.models.preference.VideoScaffoldConfig
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.utils.coroutines.childScope
import kotlin.time.Duration.Companion.seconds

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
}

/** 对哪些数据源过滤视频中插入的广告. 过滤由上游的 `HlsManifestFilter` 完成. */
enum class TvAdFilterMode(internal val upstream: HlsAdFilteringMode) {
    ALL(HlsAdFilteringMode.ALL),

    /** 只过滤订阅标记为含有广告的数据源 */
    SMART(HlsAdFilteringMode.SMART),
    OFF(HlsAdFilteringMode.OFF),
}

/** 画质增强的档位. 画面由界面处理 */
enum class TvVideoEnhancement(internal val upstream: VideoEnhancementDefaultMode) {
    OFF(VideoEnhancementDefaultMode.OFF),
    PERFORMANCE(VideoEnhancementDefaultMode.PERFORMANCE),
    QUALITY(VideoEnhancementDefaultMode.QUALITY),
}

/** 开始播放时的画质增强档位 */
internal val VideoScaffoldConfig.defaultVideoEnhancement: TvVideoEnhancement
    get() = TvVideoEnhancement.entries.first { it.upstream == videoEnhancementDefaultMode }

class TvPlaybackSettingsState internal constructor(
    private val enabledOptions: Set<TvPlaybackOption>,
    /** 开始播放时的倍速 */
    val speed: Float,
    val speedOptions: List<Float>,
    /** 播放时可以选择的最低和最高倍速 */
    val minSpeed: Float,
    val maxSpeed: Float,
    /** [minSpeed] 和 [maxSpeed] 各自可以选择的值, 使两者至少相差一级 */
    val minSpeedOptions: List<Float>,
    val maxSpeedOptions: List<Float>,
    /** 跳过片头和片尾时跳过的秒数. 较短的剧集使用固定的长度 */
    val skipSeconds: Int,
    val adFilterMode: TvAdFilterMode,
    /** 开始播放时的画质增强档位 */
    val videoEnhancement: TvVideoEnhancement,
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
    private val writeScope = application.scope
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            settings.videoScaffoldConfig.flow.distinctUntilChanged().collect { config ->
                onUpdate(
                    TvPlaybackSettingsState(
                        enabledOptions = buildSet {
                            if (config.autoPlayNext) add(TvPlaybackOption.AUTO_PLAY_NEXT)
                            if (config.autoMarkDone) add(TvPlaybackOption.AUTO_MARK_WATCHED)
                            if (config.autoSkipOpEd) add(TvPlaybackOption.SKIP_OP_ED)
                            if (config.autoSwitchMediaOnPlayerError) add(TvPlaybackOption.AUTO_SWITCH_SOURCE)
                            if (config.rememberPlaybackSpeed) add(TvPlaybackOption.REMEMBER_SPEED)
                        },
                        speed = config.playbackSpeed,
                        speedOptions = config.speedOptions(),
                        minSpeed = config.minPlaybackSpeed,
                        maxSpeed = config.maxPlaybackSpeed,
                        minSpeedOptions = supportedSpeeds.filter { it < config.maxPlaybackSpeed },
                        maxSpeedOptions = supportedSpeeds.filter { it > config.minPlaybackSpeed },
                        skipSeconds = config.opEdSkipDuration.inWholeSeconds.toInt(),
                        adFilterMode = TvAdFilterMode.entries.first {
                            it.upstream == config.effectiveHlsAdFilteringMode
                        },
                        videoEnhancement = config.defaultVideoEnhancement,
                    ),
                )
            }
        }
    }

    fun setEnabled(option: TvPlaybackOption, enabled: Boolean) = update { withOption(option, enabled) }

    private fun VideoScaffoldConfig.withOption(option: TvPlaybackOption, enabled: Boolean): VideoScaffoldConfig =
        when (option) {
            TvPlaybackOption.AUTO_PLAY_NEXT -> copy(autoPlayNext = enabled)
            TvPlaybackOption.AUTO_MARK_WATCHED -> copy(autoMarkDone = enabled)
            TvPlaybackOption.SKIP_OP_ED -> copy(autoSkipOpEd = enabled)
            TvPlaybackOption.AUTO_SWITCH_SOURCE -> copy(autoSwitchMediaOnPlayerError = enabled)
            TvPlaybackOption.REMEMBER_SPEED -> copy(rememberPlaybackSpeed = enabled)
        }

    fun setSpeed(speed: Float) = update { copy(playbackSpeed = speed) }

    /** 默认倍速和长按时的倍速也会限制在新的范围内. */
    fun setSpeedRange(min: Float, max: Float) = update { withPlaybackSpeedRange(min..max) }

    fun setSkipSeconds(seconds: Int) = update { copy(opEdSkipDuration = seconds.seconds) }

    /** 从下一次加载视频时开始生效. */
    fun setAdFilterMode(mode: TvAdFilterMode) = update { copy(hlsAdFilteringMode = mode.upstream) }

    /** 从下一次播放时开始生效. */
    fun setVideoEnhancement(mode: TvVideoEnhancement) = update { copy(videoEnhancementDefaultMode = mode.upstream) }

    fun close() = scope.cancel()

    private fun update(block: VideoScaffoldConfig.() -> VideoScaffoldConfig) {
        writeScope.launch(Dispatchers.Main) { settings.videoScaffoldConfig.update(block) }
    }
}

/** 播放器支持的倍速, 每级 0.25 */
private val supportedSpeeds = (1..16).map { it * 0.25f }

/** 可以选择的倍速 */
internal fun VideoScaffoldConfig.speedOptions(): List<Float> =
    supportedSpeeds.filter { it in minPlaybackSpeed..maxPlaybackSpeed }
