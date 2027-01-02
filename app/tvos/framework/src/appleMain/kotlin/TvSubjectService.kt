/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.him188.ani.app.data.network.SubjectService
import me.him188.ani.client.models.AniCollectionType
import me.him188.ani.client.models.AniSubjectCollection

/** 收藏列表使用 [CollectionPageLoader] 加载, 其余请求不变. */
internal class TvSubjectService(private val delegate: SubjectService) : SubjectService by delegate {
    private val loaders = AniCollectionType.entries.associateWith { type ->
        CollectionPageLoader(AniSubjectCollection::id) { offset, limit ->
            delegate.getSubjectCollections(type, offset, limit)
        }
    }

    /** 下次刷新 [type] 时一次加载 [count] 个条目 */
    fun prepareRefresh(type: AniCollectionType, count: Int) = loaders.getValue(type).prepareRefresh(count)

    override suspend fun getSubjectCollections(
        type: AniCollectionType?,
        offset: Int,
        limit: Int,
    ): List<AniSubjectCollection> {
        val loader = loaders[type]
        if (loader == null || limit != CollectionPageLoader.PAGE_SIZE) {
            return delegate.getSubjectCollections(type, offset, limit)
        }
        return loader.load(offset)
    }
}

/**
 * 从服务器加载收藏列表的一页. 返回的条目可能多于 [PAGE_SIZE], 只有到达末尾时才会少于 [PAGE_SIZE].
 *
 * 上游以数据库中的条目数量作为下一页的位置. 单独取得的条目, 例如打开过详情的条目, 也会计入,
 * 此时直接使用这个位置会漏掉条目, 因此总是从 [PAGE_SIZE] 的整数倍开始加载.
 *
 * 条目的更新时间相同时, 服务器翻页的顺序不固定, 一整页可能都是已经保存的条目. 此时数据库中的数量不变, 会再次请求相同的位置,
 * 因此每次多加载一页, 直到有新的条目或到达末尾.
 */
internal class CollectionPageLoader<T>(
    private val getId: (T) -> Any,
    private val fetch: suspend (offset: Int, limit: Int) -> List<T>,
) {
    private val refreshCount = MutableStateFlow(0)

    /**
     * 一次完成的加载. 再次请求相同的 [offset] 说明其中没有新的条目
     *
     * @param extraPages 在 [offset] 所在的页之后多加载的页数
     */
    private class Loaded(val offset: Int, val extraPages: Int, val isEnd: Boolean)

    private val lastLoaded = MutableStateFlow<Loaded?>(null)
    private val semaphore = Semaphore(MAX_CONCURRENT_REQUESTS)

    /** 下次从第一个条目开始加载时, 一次加载 [count] 个条目 */
    fun prepareRefresh(count: Int) {
        refreshCount.value = count
    }

    suspend fun load(offset: Int): List<T> {
        if (offset == 0) {
            lastLoaded.value = null
            return fetchPages(0, maxOf(refreshCount.getAndUpdate { 0 }, PAGE_SIZE)).flatten().distinctBy(getId)
        }
        val previous = lastLoaded.value?.takeIf { it.offset == offset }
        val extraPages = when {
            previous == null -> 0
            previous.isEnd -> previous.extraPages
            else -> previous.extraPages + 1
        }
        val start = offset - offset % PAGE_SIZE
        val end = if (start == offset) offset + PAGE_SIZE else start + PAGE_SIZE * 2
        val pages = fetchPages(start, end + extraPages * PAGE_SIZE)
        val isEnd = pages.last().size < PAGE_SIZE
        lastLoaded.value = Loaded(offset, extraPages, isEnd)
        if (isEnd && previous?.isEnd == true) return emptyList()
        // 去除重复的条目后可能少于 [PAGE_SIZE], 但还没有到达末尾
        if (!isEnd) return pages.flatten()
        return pages.flatten().distinctBy(getId)
    }

    private suspend fun fetchPages(start: Int, end: Int): List<List<T>> = coroutineScope {
        (start until end step PAGE_SIZE)
            .map { offset -> async { semaphore.withPermit { fetch(offset, PAGE_SIZE) } } }
            .awaitAll()
    }

    companion object {
        const val PAGE_SIZE = 30
        private const val MAX_CONCURRENT_REQUESTS = 4
    }
}
