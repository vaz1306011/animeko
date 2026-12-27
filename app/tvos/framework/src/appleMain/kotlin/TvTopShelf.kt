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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import me.him188.ani.app.data.models.player.EpisodeHistory
import me.him188.ani.app.data.models.preference.NsfwMode
import me.him188.ani.app.data.models.subject.SubjectCollectionInfo
import me.him188.ani.app.data.persistent.database.AniDatabase
import me.him188.ani.app.data.repository.player.EpisodePlayHistoryRepository
import me.him188.ani.app.data.repository.subject.SubjectCollectionRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.datasources.api.topic.UnifiedCollectionType
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Duration.Companion.seconds

class TvTopShelfItem(
    /** 要继续播放的剧集 */
    val history: TvPlayHistory,
    /** 横幅图片. 条目没有时为 `null` */
    val backdropUrl: String?,
)

/**
 * 观察主屏幕 Top Shelf 显示的内容: 播放过或在看, 并且还有剧集可以继续看的条目. 不再使用时必须 [close]. 回调在主线程执行.
 *
 * 与 App 内的列表相同, 只在用户选择直接显示时才包含 NSFW 条目.
 */
class TvTopShelfObserver(
    application: TvApplication,
    onUpdate: (List<TvTopShelfItem>) -> Unit,
) {
    private val koin = application.koin
    private val scope: CoroutineScope = application.scope.childScope()

    /** 只在主线程访问 */
    private val subjects = mutableMapOf<Int, Flow<SubjectCollectionInfo?>>()

    init {
        scope.launch(Dispatchers.Main) {
            @OptIn(ExperimentalCoroutinesApi::class)
            val candidates = combine(
                koin.get<EpisodePlayHistoryRepository>().flow,
                observeFollowed(),
                ::Pair,
            ).flatMapLatest { (histories, followed) -> observeCandidates(histories, followed) }
            combine(candidates, koin.get<SettingsRepository>().nsfwModeFlow) { items, nsfwMode ->
                // 无法确认是否为 NSFW 时也不显示
                items.filter { nsfwMode == NsfwMode.DISPLAY || it.isNsfw == false }.take(MAX_COUNT).map { it.item }
            }.collect { onUpdate(it) }
        }
    }

    fun close() = scope.cancel()

    /** @property isNsfw 条目加载失败时为 `null` */
    private class Candidate(val item: TvTopShelfItem, val isNsfw: Boolean?)

    /** 在看的条目的 ID 和收藏更新时间. */
    private fun observeFollowed(): Flow<Map<Int, Long>> =
        koin.get<AniDatabase>().subjectCollection()
            .filterMostRecentUpdated(listOf(UnifiedCollectionType.DOING), MAX_CANDIDATES)
            .map { subjects -> subjects.associate { it.subjectId to it.lastUpdated } }
            .distinctUntilChanged()

    /** 播放过的和在看的条目, 最近播放或更新收藏的在前. */
    private fun observeCandidates(
        histories: List<EpisodeHistory>,
        followed: Map<Int, Long>,
    ): Flow<List<Candidate>> {
        val played = histories.toRecentHistories(MAX_CANDIDATES).associateBy { it.subject.id }
        val playedAt = histories.groupBy { it.subjectId }.mapValues { (_, list) -> list.maxOf { it.updatedAtMillis } }
        val subjectIds = (played.keys + followed.keys)
            .sortedByDescending { maxOf(playedAt[it] ?: 0L, followed[it] ?: 0L) }
        if (subjectIds.isEmpty()) return flowOf(emptyList())
        return combine(subjectIds.map { observeSubject(it) }) { subjects ->
            subjectIds.zip(subjects.asList()).mapNotNull { (subjectId, subject) ->
                if (subject == null) {
                    return@mapNotNull played[subjectId]?.let { Candidate(TvTopShelfItem(it, null), isNsfw = null) }
                }
                val next = subject.findContinueWatching(histories.ofSubject(subject)) ?: return@mapNotNull null
                val backdropUrl = subject.subjectInfo.tmdbArt?.primaryBackdrop?.large
                Candidate(TvTopShelfItem(next, backdropUrl), subject.subjectInfo.nsfw)
            }
        }
    }

    /**
     * 保存条目会使候选的条目变化, 从而重新观察所有条目. 此时不能取消正在进行的加载, 否则只保存了条目而没有保存剧集.
     */
    private fun observeSubject(subjectId: Int): Flow<SubjectCollectionInfo?> = subjects.getOrPut(subjectId) {
        loadSubject(subjectId).shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 30_000), replay = 1)
    }

    /** 加载失败或者 10 秒内没有加载完时先为 `null`, 不影响其他条目. 失败后会重试, 间隔从 30 秒逐渐增加到 10 分钟. */
    private fun loadSubject(subjectId: Int): Flow<SubjectCollectionInfo?> = merge(
        koin.get<SubjectCollectionRepository>().subjectCollectionFlow(subjectId)
            // 首次加载时先得到条目, 然后才有剧集
            .filter { it.episodes.isNotEmpty() }
            .map<SubjectCollectionInfo, SubjectCollectionInfo?> { it }
            .retryWhen { cause, attempt ->
                logger.warn(cause) { "Failed to load subject $subjectId" }
                emit(null)
                delay(minOf(30 * (attempt + 1), 600).seconds)
                true
            },
        flow {
            delay(10.seconds)
            emit(null)
        },
    ).runningReduce { previous, current -> current ?: previous }.distinctUntilChanged()

    private fun List<EpisodeHistory>.ofSubject(subject: SubjectCollectionInfo): Map<Int, EpisodeHistory> {
        val episodeIds = subject.episodes.mapTo(mutableSetOf()) { it.episodeId }
        return filter { it.episodeId in episodeIds }.associateBy { it.episodeId }
    }

    private companion object {
        const val MAX_COUNT = 10

        /** 播放过的和在看的条目各自的数量. 其中看完的条目不显示, 因此需要多于 [MAX_COUNT] */
        const val MAX_CANDIDATES = 20
        val logger = logger<TvTopShelfObserver>()
    }
}
