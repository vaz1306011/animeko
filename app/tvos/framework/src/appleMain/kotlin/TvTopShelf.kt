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
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.launch
import me.him188.ani.app.data.models.player.EpisodeHistory
import me.him188.ani.app.data.models.preference.NsfwMode
import me.him188.ani.app.data.models.subject.SubjectCollectionInfo
import me.him188.ani.app.data.repository.player.EpisodePlayHistoryRepository
import me.him188.ani.app.data.repository.subject.SubjectCollectionRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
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
 * 观察主屏幕 Top Shelf 显示的内容: 最近播放并且还有剧集可以继续看的条目. 不再使用时必须 [close]. 回调在主线程执行.
 *
 * 与 App 内的列表相同, 只在用户选择直接显示时才包含 NSFW 条目.
 */
class TvTopShelfObserver(
    application: TvApplication,
    onUpdate: (List<TvTopShelfItem>) -> Unit,
) {
    private val koin = application.koin
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            combine(
                @OptIn(ExperimentalCoroutinesApi::class)
                koin.get<EpisodePlayHistoryRepository>().flow.flatMapLatest { observeItems(it) },
                koin.get<SettingsRepository>().nsfwModeFlow,
            ) { items, nsfwMode ->
                // 无法确认是否为 NSFW 时也不显示
                items.filter { nsfwMode == NsfwMode.DISPLAY || it.isNsfw == false }.take(MAX_COUNT).map { it.item }
            }.collect { onUpdate(it) }
        }
    }

    fun close() = scope.cancel()

    /** @property isNsfw 条目加载失败时为 `null` */
    private class Candidate(val item: TvTopShelfItem, val isNsfw: Boolean?)

    private fun observeItems(histories: List<EpisodeHistory>): Flow<List<Candidate>> {
        val recent = histories.toRecentHistories(MAX_CANDIDATES)
        if (recent.isEmpty()) return flowOf(emptyList())
        return combine(recent.map { observeSubject(it.subject.id) }) { subjects ->
            recent.zip(subjects.asList()).mapNotNull { (latest, subject) ->
                if (subject == null) return@mapNotNull Candidate(TvTopShelfItem(latest, null), isNsfw = null)
                val next = subject.findContinueWatching(latest, histories.ofSubject(subject))
                    ?: return@mapNotNull null
                val backdropUrl = subject.subjectInfo.tmdbArt?.primaryBackdrop?.large
                Candidate(TvTopShelfItem(next, backdropUrl), subject.subjectInfo.nsfw)
            }
        }
    }

    /** 加载失败或者 10 秒内没有加载完时先为 `null`, 不影响其他条目. */
    private fun observeSubject(subjectId: Int): Flow<SubjectCollectionInfo?> = merge(
        koin.get<SubjectCollectionRepository>().subjectCollectionFlow(subjectId)
            // 首次加载时先得到条目, 然后才有剧集
            .filter { it.episodes.isNotEmpty() }
            .map<SubjectCollectionInfo, SubjectCollectionInfo?> { it }
            .catch {
                logger.warn(it) { "Failed to load subject $subjectId" }
                emit(null)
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

        /** 其中看完的条目不显示, 因此需要多于 [MAX_COUNT] */
        const val MAX_CANDIDATES = 20
        val logger = logger<TvTopShelfObserver>()
    }
}
