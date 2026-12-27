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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import me.him188.ani.app.domain.episode.CreateMediaFetchSelectBundleFlowUseCase
import me.him188.ani.app.domain.episode.EpisodeFetchSelectPlayState
import me.him188.ani.app.domain.episode.GetSubjectEpisodeInfoBundleFlowUseCase
import me.him188.ani.app.domain.episode.GetSubjectEpisodeInfoBundleFlowUseCase.SubjectIdAndEpisodeId
import me.him188.ani.app.domain.episode.SubjectMediaFetchSessions
import me.him188.ani.app.domain.media.fetch.MediaFetchSession
import me.him188.ani.app.domain.media.selector.FastestMediaAutoSelectUseCase
import me.him188.ani.app.domain.player.VideoLoadingState
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import org.koin.core.Koin
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.features.Buffering
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * 播放当前剧集时, 提前为下一集选源并下载开头的一段视频, 使切换到下一集时立即开始播放.
 *
 * 选源规则与切换剧集时相同, 见 [FastestMediaAutoSelectUseCase]. 更换数据源后会重新准备.
 * 视频地址可能有时效, 因此播放期间会定期更新.
 *
 * @param nextEpisode 参数为当前剧集 ID, 没有下一集时为 `null`
 */
internal class TvNextEpisodePreloader(
    koin: Koin,
    private val playState: EpisodeFetchSelectPlayState,
    private val nextEpisode: (episodeId: Int) -> Flow<Int?>,
) {
    private val autoSelect = koin.get<FastestMediaAutoSelectUseCase>()
    private val getInfoBundle = koin.get<GetSubjectEpisodeInfoBundleFlowUseCase>()
    private val createFetchSelect = koin.get<CreateMediaFetchSelectBundleFlowUseCase>()

    private data class Target(val nextEpisodeId: Int?, val currentMediaId: String?, val isLoaded: Boolean)

    suspend fun run() {
        playState.episodeSessionFlow.collectLatest { session ->
            session.fetchSelectFlow.collectLatest inner@{ current ->
                if (current == null) return@inner
                combine(
                    nextEpisode(session.episodeId),
                    current.mediaSelector.selected,
                    playState.playerSession.videoLoadingState.map { it is VideoLoadingState.Succeed },
                ) { next, media, isLoaded -> Target(next, media?.mediaId, isLoaded) }
                    .distinctUntilChanged()
                    .collectLatest { target ->
                        if (target.nextEpisodeId != null && target.currentMediaId != null && target.isLoaded) {
                            preloadWhilePlaying(target.nextEpisodeId, current.mediaFetchSession)
                        }
                    }
            }
        }
    }

    private suspend fun preloadWhilePlaying(episodeId: Int, session: MediaFetchSession): Nothing {
        var retryDelay = MIN_RETRY_DELAY
        while (true) {
            awaitSufficientBuffer()
            if (preload(episodeId, session)) {
                retryDelay = MIN_RETRY_DELAY
                delay(REFRESH_INTERVAL)
            } else {
                // 已经尝试过所有数据源, 逐渐延长间隔以避免频繁请求
                delay(retryDelay)
                retryDelay = minOf(retryDelay * 2, MAX_RETRY_DELAY)
            }
        }
    }

    /**
     * 等到当前剧集正在播放, 并且已经缓冲了足够的内容, 避免与它争用网络.
     *
     * 网络较慢时可能一直等待, 此时不预载. 暂停或播放结束时也会等待, 避免一直更新.
     */
    private suspend fun awaitSufficientBuffer() {
        val player = playState.playerSession.player
        val buffering = player.features[Buffering] ?: return
        combine(
            player.state, player.currentPositionMillis, player.mediaProperties, buffering.bufferedPositionMillis,
        ) { state, position, properties, bufferedPosition ->
            val target = position + MIN_BUFFER.inWholeMilliseconds
            // 接近结尾时, 只需要缓冲到结尾. 缓冲的位置可能略早于时长
            val end = properties?.durationMillis?.takeIf { it > 0 }?.let { it - 1000 } ?: Long.MAX_VALUE
            state.mediaStatus == MediaStatus.Ready && state.playWhenReady && !state.isBuffering &&
                    bufferedPosition >= minOf(target, end)
        }.first { it }
    }

    /**
     * @param session 同一番剧的各集共用查询会话, 因此不需要重新查询
     * @return 是否找到了可以播放的资源
     */
    private suspend fun preload(episodeId: Int, session: MediaFetchSession): Boolean = coroutineScope {
        val sessions = SubjectMediaFetchSessions(this) { session }
        try {
            val info = getInfoBundle(flowOf(SubjectIdAndEpisodeId(playState.subjectId, episodeId)))
            val bundle = createFetchSelect(info, sessions).filterNotNull().first()
            autoSelect.preload(bundle.mediaFetchSession, bundle.mediaSelector)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Failed to preload next episode, episodeId=$episodeId" }
            false
        } finally {
            sessions.close()
        }
    }

    private companion object {
        private val logger = logger<TvNextEpisodePreloader>()
        private val MIN_BUFFER = 30.seconds
        private val MIN_RETRY_DELAY = 5.seconds
        private val MAX_RETRY_DELAY = 1.minutes

        /** 短于 [FastestMediaAutoSelectUseCase] 保留结果的时间, 使播放期间总有可以使用的结果 */
        private val REFRESH_INTERVAL = 15.minutes
    }
}
