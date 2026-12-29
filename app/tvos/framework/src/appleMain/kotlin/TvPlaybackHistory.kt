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
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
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

class TvPlaybackHistoryItem(
    val history: TvPlayHistory,
    val updatedAtMillis: Long,
    /** 剧照, 没有时为条目的横幅或封面. [TvPlaybackHistoryObserver.loadImage] 完成前为 `null` */
    val imageUrl: String?,
    val isImageBlurred: Boolean,
)

/**
 * 观察当前账号的播放记录, 每集一条, 最近播放的在前. 不再使用时必须 [close]. 所有方法和回调都在主线程执行.
 *
 * 播放记录不包含剧照和是否为 NSFW, 需要对显示的条目调用 [loadImage]. 与其他列表相同,
 * 按设置隐藏 NSFW 条目或模糊图片; 尚未确认的条目只有文字, 没有图片.
 */
class TvPlaybackHistoryObserver(
    application: TvApplication,
    onUpdate: (List<TvPlaybackHistoryItem>) -> Unit,
) {
    private val histories = application.koin.get<EpisodePlayHistoryRepository>()
    private val collections = application.koin.get<SubjectCollectionRepository>()
    private val cache = TvSubjectCache(application.koin.get())
    private val scope: CoroutineScope = application.scope.childScope()

    private val subjects = MutableStateFlow(emptyMap<Int, SubjectCollectionInfo>())
    private val loadingSubjectIds = mutableSetOf<Int>()

    init {
        scope.launch(Dispatchers.Main) {
            combine(
                histories.flow,
                application.koin.get<SettingsRepository>().nsfwModeFlow,
                subjects,
            ) { histories, nsfwMode, subjects ->
                histories.sortedByDescending { it.updatedAtMillis }.mapNotNull { history ->
                    val subject = subjects[history.subjectId]
                    val isNsfw = subject?.subjectInfo?.nsfw == true
                    if (isNsfw && nsfwMode == NsfwMode.HIDE) return@mapNotNull null
                    history.toItem(subject, isImageBlurred = isNsfw && nsfwMode == NsfwMode.BLUR)
                }
            }.collect { onUpdate(it) }
        }
    }

    /** 加载条目的图片, 已经加载时不做任何事. 失败后可以再次调用. */
    fun loadImage(subjectId: Int) {
        if (subjectId in subjects.value || !loadingSubjectIds.add(subjectId)) return
        scope.launch(Dispatchers.Main) {
            try {
                val subject = withTimeout(LOAD_TIMEOUT) {
                    // 之前的加载可能在保存剧集前取消, 例如超时或离开了页面
                    val refetch = launch { cache.refetchMissingEpisodes(subjectId) }
                    // 首次加载时先得到条目, 然后才有剧集
                    collections.subjectCollectionFlow(subjectId).first { it.episodes.isNotEmpty() }
                        .also { refetch.cancel() }
                }
                subjects.update { it + (subjectId to subject) }
            } catch (e: Exception) {
                // 超时也是 CancellationException
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                logger.warn(e) { "Failed to load subject $subjectId" }
            } finally {
                loadingSubjectIds.remove(subjectId)
            }
        }
    }

    /** 删除一集的播放记录, 登录后会同步到其他设备. */
    fun remove(episodeId: Int) {
        scope.launch { histories.remove(episodeId) }
    }

    fun close() = scope.cancel()

    private fun EpisodeHistory.toItem(subject: SubjectCollectionInfo?, isImageBlurred: Boolean): TvPlaybackHistoryItem? {
        val history = toTvPlayHistory() ?: return null
        return TvPlaybackHistoryItem(
            history = history,
            updatedAtMillis = updatedAtMillis,
            imageUrl = subject?.let {
                it.episodes.find { episode -> episode.episodeId == episodeId }?.episodeInfo?.imageMedium
                    ?: it.subjectInfo.tmdbArt?.primaryBackdrop?.large
                    ?: it.subjectInfo.imageLarge
            },
            isImageBlurred = isImageBlurred,
        )
    }

    private companion object {
        val logger = logger<TvPlaybackHistoryObserver>()

        /** 网络较慢时也需要能够完成, 否则每次都会从头加载 */
        val LOAD_TIMEOUT = 30.seconds
    }
}
