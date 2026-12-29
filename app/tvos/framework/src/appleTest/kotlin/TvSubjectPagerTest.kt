/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import androidx.paging.ExperimentalPagingApi
import androidx.paging.InvalidatingPagingSourceFactory
import androidx.paging.LoadType
import androidx.paging.Pager
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.paging.RemoteMediator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** 用内存中的列表代替数据库和服务器, 行为与上游的收藏分页相同: 刷新时先清空, 再每次保存一页. */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class, ExperimentalPagingApi::class)
class TvSubjectPagerTest {
    private var server = (1..300).toList()
    private var database = emptyList<Int>()
    private var isOffline = false

    /** 保存一页之后, 加载结束之前的时间 */
    private var finishDelay = 0.milliseconds
    private val sources = InvalidatingPagingSourceFactory { Source(database) }
    private val updates = mutableListOf<TvSubjectPage>()

    private class Source(private val ids: List<Int>) : PagingSource<Int, TvSubject>() {
        override fun getRefreshKey(state: PagingState<Int, TvSubject>): Int? =
            state.anchorPosition?.let { (it - state.config.initialLoadSize / 2).coerceAtLeast(0) }

        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, TvSubject> {
            delay(2.milliseconds)
            val start = params.key ?: 0
            val end = minOf(start + params.loadSize, ids.size)
            return LoadResult.Page(
                data = ids.subList(start, end).map { TvSubject(it, "$it", "") },
                prevKey = null,
                nextKey = end.takeIf { it < ids.size },
                itemsBefore = start,
                itemsAfter = ids.size - end,
            )
        }
    }

    private inner class Mediator : RemoteMediator<Int, TvSubject>() {
        override suspend fun initialize() =
            if (database.isEmpty()) InitializeAction.LAUNCH_INITIAL_REFRESH else InitializeAction.SKIP_INITIAL_REFRESH

        override suspend fun load(loadType: LoadType, state: PagingState<Int, TvSubject>): MediatorResult {
            if (loadType == LoadType.PREPEND) return MediatorResult.Success(endOfPaginationReached = true)
            delay(10.milliseconds)
            if (isOffline) return MediatorResult.Error(IllegalStateException("offline"))
            val offset = if (loadType == LoadType.REFRESH) 0 else state.pages.sumOf { it.data.size }
            if (loadType == LoadType.REFRESH) save(emptyList())
            delay(5.milliseconds)
            val page = server.drop(offset).take(state.config.pageSize)
            save((database + page).distinct())
            delay(finishDelay)
            return MediatorResult.Success(endOfPaginationReached = page.size < state.config.pageSize)
        }
    }

    private fun save(ids: List<Int>) {
        database = ids
        sources.invalidate()
    }

    private fun runPagerTest(block: suspend (TvSubjectPager) -> Unit) {
        val main = newSingleThreadContext("main")
        Dispatchers.setMain(main)
        val scope = CoroutineScope(Job())
        try {
            runBlocking {
                withContext(Dispatchers.Main) {
                    val window = SubjectPagingWindow()
                    val pages = window.pages { Pager(it, 0, Mediator(), sources).flow }
                    val pager = TvSubjectPager(scope, "test", pages, window) { updates.add(it) }
                    withTimeout(30.seconds) { block(pager) }
                    pager.close()
                }
            }
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
            main.close()
        }
    }

    private val ids get() = updates.last().items.map { it.id }

    private suspend fun awaitIdle() {
        do {
            val count = updates.size
            delay(100.milliseconds)
        } while (updates.size != count || updates.last().isLoading)
    }

    /** 像界面一样显示到第 [count] 个条目 */
    private suspend fun TvSubjectPager.scrollTo(count: Int) {
        awaitIdle()
        while (ids.size < count) {
            onItemShown(ids.last())
            delay(50.milliseconds)
            awaitIdle()
        }
        onItemShown(ids[count - 1])
        awaitIdle()
    }

    private fun refreshingPeriods() =
        updates.zipWithNext().count { (previous, next) -> !previous.isRefreshing && next.isRefreshing }

    @Test
    fun `loading more keeps the first items`() = runPagerTest { pager ->
        pager.scrollTo(300)
        updates.clear()
        save(database)
        delay(50.milliseconds)
        awaitIdle()
        assertEquals((1..300).toList(), ids)
        assertTrue(updates.none { it.isRefreshing })
    }

    @Test
    fun `only loads the pages near the shown items`() = runPagerTest { pager ->
        pager.scrollTo(10)
        assertTrue(database.size <= 120, "${database.size}")
        pager.scrollTo(150)
        assertTrue(database.size <= 270, "${database.size}")
        assertEquals((1..ids.size).toList(), ids)
    }

    @Test
    fun `refresh keeps the shown items`() = runPagerTest { pager ->
        pager.scrollTo(200)
        val before = updates.size
        server = listOf(1000) + server
        pager.refresh()
        delay(50.milliseconds)
        awaitIdle()

        assertTrue(updates.drop(before).all { page -> page.items.any { it.id == 200 } })
        assertEquals(1000, ids.first())
        assertTrue(ids.size in 230..300, "${ids.size}")
        updates.subList(0, before - 1).clear()
        assertEquals(1, refreshingPeriods())
    }

    @Test
    fun `keeps loading when the database is read before the page finishes`() = runPagerTest { pager ->
        finishDelay = 20.milliseconds
        pager.scrollTo(200)
        pager.refresh()
        delay(50.milliseconds)
        awaitIdle()
        assertTrue(ids.size >= 200, "${ids.size}")
    }

    @Test
    fun `refresh shows a list that became shorter`() = runPagerTest { pager ->
        pager.scrollTo(200)
        server = (1..40).toList()
        pager.refresh()
        delay(50.milliseconds)
        awaitIdle()
        assertEquals(server, ids)
    }

    @Test
    fun `failed refresh keeps the items`() = runPagerTest { pager ->
        pager.scrollTo(200)
        val before = ids
        isOffline = true
        pager.refresh()
        delay(50.milliseconds)
        awaitIdle()
        assertEquals(before, ids)
        assertTrue(updates.last().error != null)
    }

    @Test
    fun `removed item disappears after refresh`() = runPagerTest { pager ->
        pager.scrollTo(200)
        pager.refresh()
        delay(50.milliseconds)
        awaitIdle()
        save(database - 5)
        delay(50.milliseconds)
        awaitIdle()
        assertTrue(5 !in ids)
        assertTrue(200 in ids)
    }
}
