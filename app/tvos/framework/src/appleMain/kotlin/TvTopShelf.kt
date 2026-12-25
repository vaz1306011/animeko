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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.data.repository.player.EpisodePlayHistoryRepository
import me.him188.ani.app.data.repository.subject.SubjectCollectionRepository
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
 */
class TvTopShelfObserver(
    application: TvApplication,
    onUpdate: (List<TvTopShelfItem>) -> Unit,
) {
    private val koin = application.koin
    private val scope: CoroutineScope = application.scope.childScope()

    // 只包含成功取得的, 失败的在下次更新时重试
    private val backdropUrls = mutableMapOf<Int, String?>()

    init {
        scope.launch(Dispatchers.Main) {
            koin.get<EpisodePlayHistoryRepository>().flow
                .map { it.toRecentHistories(MAX_COUNT) }
                .collectLatest { histories ->
                    val items = coroutineScope {
                        histories.map { async { TvTopShelfItem(it, getBackdropUrl(it.subject.id)) } }.awaitAll()
                    }
                    onUpdate(items)
                }
        }
    }

    fun close() = scope.cancel()

    private suspend fun getBackdropUrl(subjectId: Int): String? {
        if (subjectId in backdropUrls) return backdropUrls[subjectId]
        return try {
            withTimeoutOrNull(10.seconds) {
                koin.get<SubjectCollectionRepository>().subjectCollectionFlow(subjectId).first()
                    .subjectInfo.tmdbArt?.primaryBackdrop?.large
                    .also { backdropUrls[subjectId] = it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Failed to load backdrop of subject $subjectId" }
            null
        }
    }

    private companion object {
        const val MAX_COUNT = 10
        val logger = logger<TvTopShelfObserver>()
    }
}
