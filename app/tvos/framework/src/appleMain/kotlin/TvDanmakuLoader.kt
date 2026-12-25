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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.danmaku.DanmakuTextConversionSettings
import me.him188.ani.app.domain.episode.EpisodeDanmakuLoader
import me.him188.ani.app.domain.episode.GetSubjectEpisodeInfoBundleFlowUseCase
import me.him188.ani.app.domain.episode.GetSubjectEpisodeInfoBundleFlowUseCase.SubjectIdAndEpisodeId
import me.him188.ani.app.domain.episode.SubjectEpisodeInfoBundle
import me.him188.ani.danmaku.api.DanmakuEvent
import me.him188.ani.danmaku.api.DanmakuInfo
import me.him188.ani.danmaku.api.DanmakuLocation
import me.him188.ani.danmaku.api.DanmakuServiceId
import me.him188.ani.danmaku.ui.DanmakuConfig
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.error
import me.him188.ani.utils.logging.logger
import kotlin.time.Duration.Companion.seconds

enum class TvDanmakuLocation {
    TOP, BOTTOM, FLOATING
}

class TvDanmaku(
    val text: String,
    /** `0xRRGGBB` */
    val color: Int,
    val location: TvDanmakuLocation,
    val playTimeMillis: Long,
)

/** 用户的弹幕设置. 长度单位为 dp, 以 960dp 宽的屏幕为基准. */
class TvDanmakuConfig(
    val fontSize: Float,
    val fontWeight: Int,
    val alpha: Float,
    val strokeWidth: Float,
    /** 单位 dp/s */
    val speed: Float,
    val safeSeparation: Float,
    /** 显示区域占屏幕高度的比例 */
    val displayArea: Float,
    val enableColor: Boolean,
    val enableTop: Boolean,
    val enableFloating: Boolean,
    val enableBottom: Boolean,
)

/**
 * 加载剧集的弹幕, 并随 [player] 的进度发出. 不再使用时必须 [close].
 *
 * 必须在主线程创建, 所有回调都在主线程执行.
 *
 * @param onConfig 弹幕设置变化时调用, 首次调用早于其他回调中的弹幕
 * @param onCount 加载到的弹幕总数变化时调用
 * @param onAdd 播放到一条弹幕时调用
 * @param onRepopulate 需要清空屏幕并重新填充时调用, 例如跳转进度. 第二个参数为当前播放进度
 */
class TvDanmakuLoader(
    application: TvApplication,
    player: TvPlayer,
    subjectId: Int,
    episodeId: Int,
    onConfig: (TvDanmakuConfig) -> Unit,
    onCount: (Int) -> Unit,
    onAdd: (TvDanmaku) -> Unit,
    onRepopulate: (List<TvDanmaku>, Long) -> Unit,
) {
    private val koin = application.koin
    private val settings = koin.get<SettingsRepository>()

    /** 加载和匹配在后台线程执行 */
    private val loaderScope = application.scope.childScope()
    private val callbackScope: CoroutineScope = loaderScope + Dispatchers.Main

    private val loader = EpisodeDanmakuLoader(
        player = player.mediampPlayer,
        selectedMedia = flowOf(null),
        bundleFlow = koin.get<GetSubjectEpisodeInfoBundleFlowUseCase>()
            .invoke(flowOf(SubjectIdAndEpisodeId(subjectId, episodeId)))
            .retryWhen { _, attempt ->
                // 首次加载条目时, 条目先于剧集写入数据库, 在两者之间查询会因找不到剧集而失败
                delay(1.seconds)
                attempt < 5
            }
            .catch<SubjectEpisodeInfoBundle?> { error ->
                logger.error(error) { "Failed to load episode info, subjectId=$subjectId, episodeId=$episodeId" }
                emit(null)
            },
        danmakuRepository = koin.get(),
        getDanmakuRegexFilterListFlowUseCase = koin.get(),
        backgroundScope = loaderScope,
        danmakuTextConversion = combine(
            settings.danmakuConfig.flow,
            settings.danmakuTextConversionOverrides.flow,
        ) { config, overrides ->
            DanmakuTextConversionSettings(
                global = config.textConversion,
                overrides = overrides.overrides.mapKeys { DanmakuServiceId(it.key) },
            )
        }.distinctUntilChanged(),
    )

    init {
        callbackScope.launch {
            settings.danmakuConfig.flow.distinctUntilChanged().collect { onConfig(it.toTvConfig()) }
        }
        callbackScope.launch {
            loader.allDanmakuFlow.collect { onCount(it.size) }
        }
        callbackScope.launch {
            @OptIn(ExperimentalCoroutinesApi::class)
            settings.danmakuEnabled.flow.distinctUntilChanged().flatMapLatest { enabled ->
                if (enabled) loader.danmakuEventFlow else flowOf(DanmakuEvent.Repopulate(emptyList(), 0))
            }.collect { event ->
                when (event) {
                    is DanmakuEvent.Add -> onAdd(event.danmaku.toTvDanmaku())
                    is DanmakuEvent.Repopulate ->
                        onRepopulate(event.list.map { it.toTvDanmaku() }, event.playTimeMillis)
                }
            }
        }
    }

    fun close() {
        loaderScope.cancel()
    }

    private companion object {
        private val logger = logger<TvDanmakuLoader>()
    }
}

private fun DanmakuInfo.toTvDanmaku() = TvDanmaku(
    text = text,
    color = color,
    location = when (location) {
        DanmakuLocation.TOP -> TvDanmakuLocation.TOP
        DanmakuLocation.BOTTOM -> TvDanmakuLocation.BOTTOM
        DanmakuLocation.NORMAL -> TvDanmakuLocation.FLOATING
    },
    playTimeMillis = playTimeMillis,
)

private fun DanmakuConfig.toTvConfig() = TvDanmakuConfig(
    fontSize = style.fontSize.value,
    fontWeight = style.fontWeight.weight,
    alpha = style.alpha,
    strokeWidth = style.strokeWidth,
    speed = speed,
    safeSeparation = safeSeparation.value,
    displayArea = displayArea,
    enableColor = enableColor,
    enableTop = enableTop,
    enableFloating = enableFloating,
    enableBottom = enableBottom,
)
