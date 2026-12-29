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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.danmaku.DanmakuTextConversionSettings
import me.him188.ani.app.domain.danmaku.TraditionalDanmakuFilter
import me.him188.ani.app.domain.episode.EpisodeDanmakuLoader
import me.him188.ani.app.domain.episode.GetSubjectEpisodeInfoBundleFlowUseCase
import me.him188.ani.app.domain.episode.GetSubjectEpisodeInfoBundleFlowUseCase.SubjectIdAndEpisodeId
import me.him188.ani.app.domain.episode.SubjectEpisodeInfoBundle
import me.him188.ani.danmaku.api.DanmakuEvent
import me.him188.ani.danmaku.api.DanmakuInfo
import me.him188.ani.danmaku.api.DanmakuLocation
import me.him188.ani.danmaku.api.DanmakuServiceId
import me.him188.ani.danmaku.api.provider.DanmakuFetchResult
import me.him188.ani.danmaku.api.provider.DanmakuMatchInfo
import me.him188.ani.danmaku.api.provider.DanmakuMatchMethod
import me.him188.ani.danmaku.api.provider.DanmakuProviderId
import me.him188.ani.danmaku.dandanplay.DandanplayPoolResult
import me.him188.ani.danmaku.dandanplay.DandanplayPoolSource
import me.him188.ani.danmaku.ui.DanmakuConfig
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Duration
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
data class TvDanmakuConfig(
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
) {
    /** 除不透明度外都相同, 不需要重新绘制弹幕 */
    fun hasSameLayout(other: TvDanmakuConfig): Boolean = copy(alpha = other.alpha) == other
}

enum class TvDanmakuMatchResult {
    SUCCESS,

    /** 所选的剧集没有弹幕 */
    NOT_FOUND,
    FAILED,
}

/**
 * 加载剧集的弹幕, 并随 [player] 的进度发出. 不再使用时必须 [close].
 *
 * 必须在主线程创建, 所有回调都在主线程执行. 加载失败时会一直重试, 因此网络恢复后能自动显示弹幕.
 *
 * @param playback 正在播放 [episodeId]. 弹弹play 无法按标题匹配时, 使用其中选择的资源的标题匹配
 * @param onConfig 弹幕设置变化时调用, 首次调用可能晚于其他回调中的弹幕
 * @param onCount 加载到的弹幕总数变化时调用
 * @param onAdd 播放到一条弹幕时调用
 * @param onRepopulate 需要清空屏幕并重新填充时调用, 例如跳转进度. 第二个参数为当前播放进度
 */
class TvDanmakuLoader(
    application: TvApplication,
    player: TvPlayer,
    playback: TvEpisodePlayback,
    private val subjectId: Int,
    private val episodeId: Int,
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

    private var matchJob: Job? = null

    /** 重新加载的次数. 变化时重新请求弹幕 */
    private val reloadCount = MutableStateFlow(0)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val loader = EpisodeDanmakuLoader(
        player = player.mediampPlayer,
        selectedMedia = playback.selectedMedia,
        bundleFlow = reloadCount.flatMapLatest { count ->
            flow<SubjectEpisodeInfoBundle?> {
                // 上游忽略连续的相同剧集, 先发出 null 才会重新请求
                if (count > 0) emit(null)
                emitAll(
                    koin.get<GetSubjectEpisodeInfoBundleFlowUseCase>()
                        .invoke(flowOf(SubjectIdAndEpisodeId(subjectId, episodeId)))
                        .retryWhen { error, attempt ->
                            // 除了网络错误, 首次加载条目时也会失败: 条目先于剧集写入数据库, 在两者之间查询会找不到剧集
                            logger.warn(error) {
                                "Failed to load episode info, subjectId=$subjectId, episodeId=$episodeId, attempt=$attempt"
                            }
                            delay(retryDelay(attempt))
                            true
                        },
                )
            }
        },
        danmakuRepository = koin.get(),
        getDanmakuRegexFilterListFlowUseCase = koin.get<TraditionalDanmakuFilter>().applyTo(koin.get()),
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
        qualityFilter = settings.danmakuFilterConfig.flow.map { it.qualityFilter }.distinctUntilChanged(),
    )

    init {
        callbackScope.launch {
            settings.danmakuConfig.flow.distinctUntilChanged().collect { onConfig(it.toTvConfig()) }
        }
        loaderScope.launch {
            loader.fetchResults.collectLatest { results ->
                // 上游把请求失败表示为 NoMatch, 而 Animeko 服务器请求成功时一定是 ExactId.
                // 已经有其他来源的弹幕时不重试, 避免清空屏幕.
                val failed = results.all { it.matchInfo.count == 0 } && results.any {
                    it.providerId == DanmakuProviderId.Animeko && it.matchInfo.method is DanmakuMatchMethod.NoMatch
                }
                if (!failed) return@collectLatest
                val attempt = reloadCount.value
                delay(retryDelay(attempt.toLong()))
                logger.warn { "Reloading danmaku, subjectId=$subjectId, episodeId=$episodeId, attempt=$attempt" }
                reloadCount.value = attempt + 1
            }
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

    /**
     * 使用另一集的弹弹play 弹幕, 直到关闭. 没有弹幕或加载失败时, 保留目前的弹幕.
     *
     * 上游的手动匹配直接搜索弹弹play, 需要密钥. 这里由 Animeko 服务器根据 Bangumi 的剧集提供弹幕.
     */
    fun match(matchedSubjectId: Int, matchedEpisodeId: Int, onResult: (TvDanmakuMatchResult) -> Unit) {
        matchJob?.cancel()
        matchJob = callbackScope.launch {
            val pool = try {
                koin.get<DandanplayPoolSource>().byEpisode(matchedEpisodeId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Failed to match danmaku, episodeId=$matchedEpisodeId" }
                null
            }
            val result = when (pool) {
                is DandanplayPoolResult.Ready if pool.items.isNotEmpty() -> {
                    val method = DanmakuMatchMethod.ExactId(matchedSubjectId, matchedEpisodeId)
                    loader.overrideResults(subjectId, episodeId, DanmakuProviderId.Dandanplay, pool.toFetchResults(method))
                    TvDanmakuMatchResult.SUCCESS
                }

                is DandanplayPoolResult.Ready, DandanplayPoolResult.Unmatched -> TvDanmakuMatchResult.NOT_FOUND
                null -> TvDanmakuMatchResult.FAILED
            }
            onResult(result)
        }
    }

    fun cancelMatch() {
        matchJob?.cancel()
    }

    fun close() {
        loaderScope.cancel()
    }

    private companion object {
        private val logger = logger<TvDanmakuLoader>()

        /** 从 1 秒开始翻倍, 最长 30 秒 */
        private fun retryDelay(attempt: Long): Duration = (1 shl attempt.coerceAtMost(5).toInt()).coerceAtMost(30).seconds
    }
}

/** 按弹幕的来源分组, 与上游的 `DandanplayDanmakuProvider` 相同. */
private fun DandanplayPoolResult.Ready.toFetchResults(method: DanmakuMatchMethod): List<DanmakuFetchResult> =
    items.groupBy { it.serviceId }.map { (serviceId, list) ->
        DanmakuFetchResult(
            DanmakuProviderId.Dandanplay,
            DanmakuMatchInfo(serviceId, list.size, method),
            list,
            filteredDandanplayEpisodeId = episodeId,
        )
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

internal fun DanmakuConfig.toTvConfig() = TvDanmakuConfig(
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
