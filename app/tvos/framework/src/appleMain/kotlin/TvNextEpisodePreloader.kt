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
import kotlinx.coroutines.flow.mapNotNull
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
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * 播放时提前为下一集选源, 并下载开头的一段视频, 使切换到下一集时立即开始播放.
 *
 * 选源规则与切换剧集时相同, 见 [FastestMediaAutoSelectUseCase]. 更换数据源后会重新准备.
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

    private suspend fun preloadWhilePlaying(episodeId: Int, session: MediaFetchSession) {
        // 先让当前剧集缓冲
        delay(START_DELAY)
        val start = TimeSource.Monotonic.markNow()
        preload(episodeId, session)

        val player = playState.playerSession.player
        combine(
            player.mediaProperties.mapNotNull { it?.durationMillis?.takeIf { duration -> duration > 0 } },
            player.currentPositionMillis,
        ) { duration, position -> duration - position <= REFRESH_BEFORE_END.inWholeMilliseconds }.first { it }
        // 视频地址可能有时效, 即将自动连播时换成新的
        if (start.elapsedNow() >= REFRESH_AGE) preload(episodeId, session)
    }

    /** @param session 同一番剧的各集共用查询会话, 因此不需要重新查询 */
    private suspend fun preload(episodeId: Int, session: MediaFetchSession) = coroutineScope {
        val sessions = SubjectMediaFetchSessions(this) { session }
        try {
            val info = getInfoBundle(flowOf(SubjectIdAndEpisodeId(playState.subjectId, episodeId)))
            val bundle = createFetchSelect(info, sessions).filterNotNull().first()
            autoSelect.preload(bundle.mediaFetchSession, bundle.mediaSelector)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Failed to preload next episode, episodeId=$episodeId" }
        } finally {
            sessions.close()
        }
    }

    private companion object {
        private val logger = logger<TvNextEpisodePreloader>()
        private val START_DELAY = 20.seconds
        private val REFRESH_BEFORE_END = 2.minutes
        private val REFRESH_AGE = 10.minutes
    }
}
