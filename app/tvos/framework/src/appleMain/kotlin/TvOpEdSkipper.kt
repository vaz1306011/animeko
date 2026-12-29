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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import me.him188.ani.app.data.network.AutoSkipRepository
import me.him188.ani.app.data.repository.subject.SubjectCollectionRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.media.player.prefetch.MediaPrefetchRequest
import me.him188.ani.app.domain.media.player.prefetch.MediaTimeRange
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** 一段可以跳过的片头或片尾 */
data class TvSkipSegment(
    val startMillis: Long,
    /** 不超过视频长度 */
    val endMillis: Long,
    /** 是片尾而不是片头 */
    val isEnding: Boolean,
)

/** 播放进度即将到达或位于 [segment] */
data class TvSkipState(
    val segment: TvSkipSegment,
    /** 还没有到达 [segment], 到达时会自动跳过. 为 `false` 时由用户决定是否跳过 */
    val isUpcoming: Boolean,
    /** 是否在画面上提示. 用户取消过自动跳过, 或者已经自动跳过后又返回时为 `false` */
    val isPrompted: Boolean,
)

/**
 * 自动跳过片头和片尾, 规则与其他平台相同: 提前 5 秒提示, 用户没有 [cancel] 时在开头自动跳过.
 * 有多集时不自动跳过第一集, 由用户决定是否 [skip]. 不再使用时必须 [close].
 *
 * 即将跳过时还会提前下载跳过后的一段视频, 使跳过后可以立即播放.
 *
 * 片头和片尾的位置来自服务器的规则, 长度与上游相同. 设置中关闭时不会通知.
 * 必须在主线程使用, 回调也在主线程执行.
 *
 * @param playback 正在播放 [episodeId]
 * @param onState 即将到达片头或片尾, 进入或离开时调用. 不在其中时参数为 `null`
 */
class TvOpEdSkipper(
    application: TvApplication,
    private val player: TvPlayer,
    playback: TvEpisodePlayback,
    private val episodeId: Int,
    private val onState: (TvSkipState?) -> Unit,
) {
    private val settings = application.koin.get<SettingsRepository>()
    private val repository = application.koin.get<AutoSkipRepository>()
    private val collections = application.koin.get<SubjectCollectionRepository>()
    private val scope: CoroutineScope = application.scope.childScope()
    private val decider = OpEdSkipDecider()
    private var state: TvSkipState? = null

    init {
        scope.launch(Dispatchers.Main) {
            @OptIn(ExperimentalCoroutinesApi::class)
            val segments = settings.videoScaffoldConfig.flow.map { it.autoSkipOpEd }.distinctUntilChanged()
                .flatMapLatest { enabled -> if (enabled) segments() else flowOf(emptyList()) }
            combine(
                segments,
                canSkipAutomatically(playback.subjectId),
                player.mediampPlayer.currentPositionMillis,
                player.mediampPlayer.state.map { it.isPlaying }.distinctUntilChanged(),
            ) { segments, isAutomatic, position, isPlaying ->
                decider.update(segments, position, isPlaying, isAutomatic)
            }.collect { decision ->
                playback.prefetchController.setPrefetchRequest(decision.prefetch)
                decision.skipTo?.let { player.mediampPlayer.seekTo(it) }
                update(decision.state)
            }
        }
    }

    private fun update(newState: TvSkipState?) {
        if (state == newState) return
        state = newState
        onState(newState)
    }

    private fun segments(): Flow<List<TvSkipSegment>> = combine(
        repository.rulesFlow(episodeId).catch {
            logger.warn(it) { "Failed to fetch OP/ED rules, episodeId=$episodeId" }
            emit(emptyList())
        },
        // 切换视频时为 null, 此时不能使用上一个视频的长度
        player.mediampPlayer.mediaProperties.map { it?.durationMillis?.milliseconds }.distinctUntilChanged(),
        settings.videoScaffoldConfig.flow.map { it.opEdSkipDuration }.distinctUntilChanged(),
    ) { startTimes, videoLength, skipDuration ->
        createSkipSegments(startTimes, videoLength ?: Duration.ZERO, skipDuration)
    }

    private fun canSkipAutomatically(subjectId: Int): Flow<Boolean> =
        collections.subjectCollectionFlow(subjectId)
            .map { it.episodes.size <= 1 || it.episodes.first().episodeId != episodeId }
            .catch {
                logger.warn(it) { "Failed to load episodes of subject $subjectId" }
                emit(true)
            }
            .onStart { emit(false) }
            .distinctUntilChanged()

    /** 跳到 [segment] 的结尾 */
    fun skip(segment: TvSkipSegment) = player.mediampPlayer.seekTo(segment.endMillis)

    /** 取消即将进行的自动跳过. 之后也不再自动跳过这一段. */
    fun cancel() {
        decider.cancel()
        update(null)
    }

    fun close() = scope.cancel()

    private companion object {
        private val logger = logger<TvOpEdSkipper>()
    }
}

/** 根据播放进度决定何时提示, 跳过和提前下载. */
internal class OpEdSkipDecider {
    /**
     * @property skipTo 需要立即跳到的位置
     * @property prefetch 需要提前下载的部分
     */
    class Decision(val state: TvSkipState?, val skipTo: Long?, val prefetch: MediaPrefetchRequest?)

    private var upcoming: TvSkipSegment? = null

    /** 已经自动跳过, 或用户取消过的片段的开头 */
    private val handled = mutableSetOf<Long>()

    fun cancel() {
        upcoming?.let { handled += it.startMillis }
        upcoming = null
    }

    fun update(
        segments: List<TvSkipSegment>,
        position: Long,
        isPlaying: Boolean,
        isAutomatic: Boolean,
    ): Decision {
        val previous = upcoming
        upcoming = null
        // 只在播放到开头时跳过. 用户跳转到其中时不跳过
        if (previous != null && isPlaying && isAutomatic &&
            position in previous.startMillis..<min(previous.endMillis, previous.startMillis + MAX_DELAY_MILLIS)
        ) {
            handled += previous.startMillis
            return Decision(state = null, skipTo = previous.endMillis, prefetch = findPrefetch(segments, position, previous))
        }
        val segment = segments.firstOrNull { position in it.startMillis - PROMPT_MILLIS..<it.endMillis }
        val isHandled = segment != null && segment.startMillis in handled
        val state = when {
            segment == null -> null
            position >= segment.startMillis -> TvSkipState(segment, isUpcoming = false, isPrompted = !isHandled)
            isPlaying && isAutomatic && !isHandled -> {
                upcoming = segment
                TvSkipState(segment, isUpcoming = true, isPrompted = true)
            }

            else -> null
        }
        return Decision(state, skipTo = null, prefetch = findPrefetch(segments, position, skipping = null))
    }

    /** @param skipping 正在跳过的片段. 跳转完成前需要继续下载 */
    private fun findPrefetch(
        segments: List<TvSkipSegment>, position: Long, skipping: TvSkipSegment?,
    ): MediaPrefetchRequest? {
        val segment = skipping ?: segments.firstOrNull {
            it.startMillis !in handled && position in it.startMillis - PREFETCH_LEAD_MILLIS..<it.endMillis
        } ?: return null
        return MediaPrefetchRequest(
            range = MediaTimeRange(segment.endMillis, segment.endMillis + PREFETCH_MILLIS),
            requireBufferedUntilMillis = segment.startMillis,
        )
    }

    private companion object {
        /** 提前多久提示, 与上游相同 */
        private const val PROMPT_MILLIS = 5_000L

        /** 播放进度的更新有间隔, 因此到达开头后的一段时间内仍可以跳过 */
        private const val MAX_DELAY_MILLIS = 3_000L

        /** 提前多久开始下载, 以及下载多长的内容, 与上游相同 */
        private const val PREFETCH_LEAD_MILLIS = 30_000L
        private const val PREFETCH_MILLIS = 30_000L
    }
}

/**
 * 规则由用户跳过时的位置得出. 刚开始播放就跳过时会得到接近 0 的位置, 与片头无关.
 * 片头确实在开头时, 用户看到后才会跳过, 位置通常超过 1 秒.
 */
private const val MIN_START_MILLIS = 1000L

private fun createSkipSegments(
    startTimes: List<Long>,
    videoLength: Duration,
    skipDuration: Duration,
): List<TvSkipSegment> {
    val length = when {
        videoLength > 20.minutes -> skipDuration
        videoLength > 10.minutes -> 55.seconds
        else -> return emptyList()
    }
    return startTimes.filter { it >= MIN_START_MILLIS }.map { start ->
        TvSkipSegment(
            startMillis = start,
            endMillis = (start + length.inWholeMilliseconds).coerceAtMost(videoLength.inWholeMilliseconds),
            isEnding = start > videoLength.inWholeMilliseconds / 2,
        )
    }
}
