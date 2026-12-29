/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import androidx.paging.CombinedLoadStates
import androidx.paging.LoadState
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import me.him188.ani.app.domain.foundation.LoadError
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** 加载失败的原因, 供界面选择提示文字. */
enum class TvLoadError {
    NETWORK, SERVICE_UNAVAILABLE, RATE_LIMITED, REQUIRES_LOGIN, UNKNOWN;

    internal companion object {
        fun from(error: LoadError): TvLoadError = when (error) {
            LoadError.NetworkError -> NETWORK
            LoadError.ServiceUnavailable -> SERVICE_UNAVAILABLE
            LoadError.RateLimited -> RATE_LIMITED
            LoadError.RequiresLogin -> REQUIRES_LOGIN
            LoadError.NoResults, is LoadError.RequestError, is LoadError.UnknownError -> UNKNOWN
        }

        fun from(exception: Throwable): TvLoadError = from(LoadError.fromException(exception))
    }
}

class TvSubjectPage(
    /** 目前已经加载的全部条目 */
    val items: List<TvSubject>,
    val isLoading: Boolean,
    /** 正在从第一页重新加载, 重新加载到之前显示的位置前 [items] 仍为之前的条目 */
    val isRefreshing: Boolean,
    val error: TvLoadError?,
)

/**
 * 把列表各个加载阶段的耗时写入日志, 用于查找加载缓慢的原因. 必须在主线程使用.
 *
 * @param name 列表的名称, 例如 `collection DONE`
 */
private class SubjectLoadLog(private val name: String, private val scope: CoroutineScope) {
    private val created = TimeSource.Monotonic.markNow()
    private var loadingSince: TimeSource.Monotonic.ValueTimeMark? = created
    private var hasReceivedPages = false
    private var hasItems = false

    /** 已经读取设置和登录状态, 开始加载条目 */
    fun onPagesReceived() {
        if (hasReceivedPages) return
        hasReceivedPages = true
        log("pages received")
    }

    fun onUpdate(page: TvSubjectPage) {
        if (!hasItems && page.items.isNotEmpty()) {
            hasItems = true
            log("first ${page.items.size} items")
            logMainThreadDelay()
        }
        val since = loadingSince
        if (page.isLoading) {
            if (since == null) loadingSince = TimeSource.Monotonic.markNow()
        } else if (since != null) {
            loadingSince = null
            log("loaded in ${since.elapsedNow()}, ${page.items.size} items, error=${page.error}")
        }
    }

    fun onClose() {
        loadingSince?.let { log("closed while loading for ${it.elapsedNow()}, hasItems=$hasItems") }
    }

    /** 界面在主线程显示条目, 期间主线程不会执行其他任务, 因此延迟就是界面的耗时. */
    private fun logMainThreadDelay() {
        val start = TimeSource.Monotonic.markNow()
        scope.launch {
            delay(MAIN_THREAD_CHECK_DELAY)
            log("main thread was blocked for ${start.elapsedNow() - MAIN_THREAD_CHECK_DELAY} after first items")
        }
    }

    private fun log(message: String) = logger.info { "[$name] ${created.elapsedNow()}: $message" }

    private companion object {
        private val logger = logger<TvSubjectPager>()
        private val MAIN_THREAD_CHECK_DELAY = 50.milliseconds
    }
}

/**
 * 数据库中的列表需要读取的数量, 总是从第一个条目开始.
 *
 * 数据库变化时, 例如保存每一页后, 分页器只重新读取 [PagingConfig.initialLoadSize] 个条目, 其余的变为占位符. 列表不显示占位符,
 * 因此这个数量必须包含所有显示过的条目, 否则向上滚动时会缺少前面的条目.
 *
 * 也不能总是读取全部条目: 数据库中的条目都已经读取时, 分页器会立即从服务器加载下一页, 直到加载完整个列表.
 */
internal class SubjectPagingWindow {
    private data class State(val size: Int, val generation: Int)

    private val state = MutableStateFlow(State(INITIAL_SIZE, generation = 0))

    /** 使用 [createPager] 创建分页器. 数量增加时重新创建, 已经保存到数据库的条目不会再次请求. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun <T : Any> pages(createPager: (PagingConfig) -> Flow<PagingData<T>>): Flow<PagingData<T>> =
        state.flatMapLatest {
            createPager(PagingConfig(PAGE_SIZE, prefetchDistance = PAGE_SIZE, initialLoadSize = it.size))
        }

    fun grow() = state.update { it.copy(size = it.size + STEP) }

    /** 以相同的数量重新创建分页器 */
    fun reload() = state.update { it.copy(generation = it.generation + 1) }

    private companion object {
        private const val PAGE_SIZE = CollectionPageLoader.PAGE_SIZE
        private const val INITIAL_SIZE = 90
        private const val STEP = 60
    }
}

/**
 * 分页加载的条目列表. 不再使用时必须 [close].
 *
 * 必须在主线程使用, 回调也在主线程执行.
 *
 * @param onRefresh 刷新前以需要重新加载的数量调用
 * @param window [pages] 由数据库提供时, 从第一个条目开始读取的数量. 接近末尾时增加, 见 [SubjectPagingWindow]
 */
class TvSubjectPager internal constructor(
    parentScope: CoroutineScope,
    name: String,
    private val pages: Flow<PagingData<TvSubject>>,
    private val window: SubjectPagingWindow? = null,
    private val onRefresh: (count: Int) -> Unit = {},
    private val onUpdate: (TvSubjectPage) -> Unit,
) {
    private val scope: CoroutineScope = parentScope.childScope() + Dispatchers.Main
    private val loadLog = SubjectLoadLog(name, scope)

    private val presenter = object : PagingDataPresenter<TvSubject>(Dispatchers.Main) {
        override suspend fun presentPagingDataEvent(event: PagingDataEvent<TvSubject>) {}
    }

    private var items: List<TvSubject> = emptyList()

    /** [window] 重新创建分页器后还没有得到新的条目. 同一行的条目会同时显示, 只需要增加一次 */
    private var isPagerChanging = false

    /** 得到新的条目后刷新. 重新创建分页器期间, 刷新请求会发送给之前的分页器而丢失 */
    private var isRefreshPending = false

    /** 最近显示的条目在 [items] 中的位置 */
    private var shownIndex = 0

    /** 从第一页重新加载后, 至少加载到这个数量才替换 [items], 使正在显示的条目不会消失. 不需要等待时为 0 */
    private var minReloadedCount = 0

    /** 刷新后等待数据库的变化, 见 [REFRESH_SETTLE_TIME] */
    private var settleJob: Job? = null

    /** 等待确认分页器停止加载, 见 [recoverIfStalled] */
    private var stallJob: Job? = null

    /** [pages] 自身的错误, 此时已经停止收集. 分页加载的错误由 [presenter] 提供 */
    private var pagesError: TvLoadError? = null

    init {
        // 此时加载状态也已经更新
        presenter.addOnPagesUpdatedListener {
            isPagerChanging = false
            notifyUpdate()
            if (isRefreshPending) {
                isRefreshPending = false
                presenter.refresh()
            }
        }
        collectPages()
        scope.launch { presenter.loadStateFlow.filterNotNull().collect { notifyUpdate() } }
    }

    private fun collectPages() {
        pagesError = null
        scope.launch {
            try {
                pages.collectLatest {
                    loadLog.onPagesReceived()
                    presenter.collectFrom(it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Failed to load subjects" }
                pagesError = TvLoadError.from(e)
                notifyUpdate()
            }
        }
    }

    /** 条目显示在屏幕上时调用. 接近末尾时加载下一页 */
    fun onItemShown(subjectId: Int) {
        val index = items.indexOfFirst { it.id == subjectId }
        if (index == -1) return
        shownIndex = index
        if (index + PREFETCH_DISTANCE >= items.size) loadMore()
    }

    /** 列表即将滚动到末尾时调用 */
    fun loadMore() {
        if (window == null) {
            if (presenter.size > 0) presenter[presenter.size - 1]
            return
        }
        val states = presenter.loadStateFlow.value ?: return
        // 还没有读取到 window 的数量时, 分页器会自动从服务器加载
        if (isPagerChanging || states.isReloading() || states.source.append.endOfPaginationReached) return
        isPagerChanging = true
        window.grow()
    }

    fun retry() = if (pagesError != null) restart() else presenter.retry()

    fun refresh() {
        // 服务器翻页时可能有重复的条目, 因此多加载一页
        onRefresh(reloadCount() + CollectionPageLoader.PAGE_SIZE)
        when {
            pagesError != null -> restart()
            isPagerChanging -> isRefreshPending = true
            else -> presenter.refresh()
        }
    }

    /** 刷新时为了保留正在显示的条目, 需要重新加载的数量 */
    private fun reloadCount() = minOf(shownIndex + 1 + RELOAD_MARGIN, items.size)

    private fun restart() {
        collectPages()
        notifyUpdate()
    }

    fun close() {
        loadLog.onClose()
        scope.cancel()
    }

    private fun notifyUpdate() {
        val states = presenter.loadStateFlow.value
        val error = pagesError
        val isReloading = error == null && states?.isReloading() == true
        val isRefreshing = error == null && states?.isRefreshing() == true
        val pageError = error ?: states?.firstError()?.let(TvLoadError::from)
        // 服务器翻页时排序可能变化, 同一条目会出现两次
        val loadedItems = presenter.snapshot().items.distinctBy { it.id }

        if (isRefreshing) minReloadedCount = reloadCount()
        val canLoadMore = isReloading || states != null && when (window) {
            null -> !states.append.endOfPaginationReached
            // 数据库中的条目比 window 多时, 分页器不再自动加载
            else -> states.source.append.endOfPaginationReached && !states.append.endOfPaginationReached
        }
        // 刷新后只有第一页. 继续加载到正在显示的位置, 期间保留之前的条目, 避免界面失去焦点
        val isCatchingUp = loadedItems.size < minReloadedCount && canLoadMore
        // 收藏刷新时会先清空数据库再写入, 期间同样保留之前的条目
        if (!isCatchingUp && (loadedItems.isNotEmpty() || !isReloading)) {
            items = loadedItems
        }
        // 正在收集数据时不能请求下一页
        if (isCatchingUp && window == null && !isReloading && pageError == null) scope.launch { loadMore() }

        if (isReloading || isCatchingUp) {
            settleJob?.cancel()
            settleJob = null
        } else if (pageError != null) {
            minReloadedCount = 0
        } else if (minReloadedCount > 0 && settleJob == null) {
            settleJob = scope.launch {
                delay(REFRESH_SETTLE_TIME)
                minReloadedCount = 0
                notifyUpdate()
            }
        }
        recoverIfStalled(states.takeIf { pageError == null && !isReloading })
        val isShowingRefresh = isRefreshing || minReloadedCount > 0 && pageError == null
        val page = TvSubjectPage(
            items = items,
            isLoading = error == null &&
                    (states == null || isShowingRefresh || isReloading && items.isEmpty() || states.append is LoadState.Loading),
            isRefreshing = isShowingRefresh,
            error = pageError,
        )
        loadLog.onUpdate(page)
        onUpdate(page)
    }

    /**
     * 保存一页会使分页器重新读取数据库, 如果此时上一次加载还没有结束, 分页器会忽略下一页的请求, 之后不会再加载.
     * 停止加载但没有到达末尾时, 重新创建分页器以继续加载.
     */
    private fun recoverIfStalled(states: CombinedLoadStates?) {
        val isStalled = window != null && states != null && states.source.append.endOfPaginationReached &&
                states.append.let { it is LoadState.NotLoading && !it.endOfPaginationReached }
        if (!isStalled) {
            stallJob?.cancel()
            stallJob = null
        } else if (stallJob == null) {
            stallJob = scope.launch {
                delay(STALL_TIMEOUT)
                stallJob = null
                isPagerChanging = true
                window.reload()
            }
        }
    }

    /**
     * 正在从第一页重新加载. 有 [CombinedLoadStates.mediator] 时, 数据库每次变化都会使 [CombinedLoadStates.source] 重新读取,
     * 例如保存每一页时, 这不是刷新.
     */
    private fun CombinedLoadStates.isRefreshing(): Boolean = (mediator ?: source).refresh is LoadState.Loading

    /** 正在刷新或重新读取数据库 */
    private fun CombinedLoadStates.isReloading(): Boolean =
        source.refresh is LoadState.Loading || mediator?.refresh is LoadState.Loading

    private fun CombinedLoadStates.firstError(): Throwable? =
        (refresh as? LoadState.Error)?.error ?: (append as? LoadState.Error)?.error

    private companion object {
        private val logger = logger<TvSubjectPager>()

        /** 屏幕上在 [shownIndex] 之后的条目, 以及刷新后排序变化的余量 */
        private const val RELOAD_MARGIN = 30

        /** 刷新完成后, 数据库的变化可能稍后才会读取, 在此之前仍为刷新前的条目. 这段时间内没有变化才算完成 */
        private val REFRESH_SETTLE_TIME = 300.milliseconds

        /** 正常情况下会立即开始加载下一页 */
        private val STALL_TIMEOUT = 300.milliseconds

        /** 剩余的条目少于此数量时加载更多, 约 5 行 */
        private const val PREFETCH_DISTANCE = 30
    }
}
