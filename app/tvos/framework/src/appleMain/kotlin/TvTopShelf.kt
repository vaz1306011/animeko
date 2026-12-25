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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.data.models.preference.NsfwMode
import me.him188.ani.app.data.repository.player.EpisodePlayHistoryRepository
import me.him188.ani.app.data.repository.subject.SubjectCollectionRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Duration.Companion.seconds

class TvTopShelfItem(
    val history: TvPlayHistory,
    /** 横幅图片. 条目没有时为 `null` */
    val backdropUrl: String?,
)

/**
 * 观察主屏幕 Top Shelf 显示的内容: 最近播放的条目. 不再使用时必须 [close]. 回调在主线程执行.
 *
 * 与 App 内的列表相同, 只在用户选择直接显示时才包含 NSFW 条目.
 */
class TvTopShelfObserver(
    application: TvApplication,
    onUpdate: (List<TvTopShelfItem>) -> Unit,
) {
    private val koin = application.koin
    private val scope: CoroutineScope = application.scope.childScope()

    // 只包含成功取得的, 失败的在下次更新时重试
    private val subjects = mutableMapOf<Int, Subject>()

    private class Subject(val backdropUrl: String?, val isNsfw: Boolean)

    init {
        scope.launch(Dispatchers.Main) {
            combine(
                koin.get<EpisodePlayHistoryRepository>().flow.map { it.toRecentHistories(MAX_COUNT) },
                koin.get<SettingsRepository>().nsfwModeFlow,
                ::Pair,
            ).collectLatest { (histories, nsfwMode) ->
                val items = coroutineScope {
                    histories.map { history ->
                        async {
                            val subject = getSubject(history.subject.id)
                            // 无法确认是否为 NSFW 时也不显示
                            val isVisible = nsfwMode == NsfwMode.DISPLAY || subject?.isNsfw == false
                            if (isVisible) TvTopShelfItem(history, subject?.backdropUrl) else null
                        }
                    }.awaitAll().filterNotNull()
                }
                onUpdate(items)
            }
        }
    }

    fun close() = scope.cancel()

    /** @return 加载失败时为 `null` */
    private suspend fun getSubject(subjectId: Int): Subject? {
        subjects[subjectId]?.let { return it }
        return try {
            withTimeoutOrNull(10.seconds) {
                koin.get<SubjectCollectionRepository>().subjectCollectionFlow(subjectId).first().subjectInfo
                    .let { Subject(it.tmdbArt?.primaryBackdrop?.large, it.nsfw) }
                    .also { subjects[subjectId] = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Failed to load subject $subjectId" }
            null
        }
    }

    private companion object {
        const val MAX_COUNT = 10
        val logger = logger<TvTopShelfObserver>()
    }
}
