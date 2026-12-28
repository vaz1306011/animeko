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
import androidx.paging.PagingData
import androidx.paging.PagingDataEvent
import androidx.paging.PagingDataPresenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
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
    /** 正在从第一页重新加载, 完成前 [items] 仍为之前的条目 */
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
 * 分页加载的条目列表. 不再使用时必须 [close].
 *
 * 必须在主线程使用, 回调也在主线程执行.
 */
class TvSubjectPager internal constructor(
    application: TvApplication,
    name: String,
    private val pages: Flow<PagingData<TvSubject>>,
    private val onUpdate: (TvSubjectPage) -> Unit,
) {
    private val scope: CoroutineScope = application.scope.childScope() + Dispatchers.Main
    private val loadLog = SubjectLoadLog(name, scope)

    private val presenter = object : PagingDataPresenter<TvSubject>(Dispatchers.Main) {
        override suspend fun presentPagingDataEvent(event: PagingDataEvent<TvSubject>) = notifyUpdate()
    }

    private var items: List<TvSubject> = emptyList()

    /** [pages] 自身的错误, 此时已经停止收集. 分页加载的错误由 [presenter] 提供 */
    private var pagesError: TvLoadError? = null

    init {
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

    /** 列表即将滚动到末尾时调用 */
    fun loadMore() {
        if (presenter.size > 0) presenter[presenter.size - 1]
    }

    fun retry() = if (pagesError != null) restart() else presenter.retry()

    fun refresh() = if (pagesError != null) restart() else presenter.refresh()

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
        // 服务器翻页时排序可能变化, 同一条目会出现两次
        val loadedItems = presenter.snapshot().items.distinctBy { it.id }
        // 收藏刷新时会先清空数据库再写入, 期间保留之前的条目, 避免界面失去焦点
        if (loadedItems.isNotEmpty() || !isReloading) items = loadedItems
        val isRefreshing = error == null && states?.isRefreshing() == true
        val page = TvSubjectPage(
            items = items,
            isLoading = error == null &&
                    (states == null || isRefreshing || isReloading && items.isEmpty() || states.append is LoadState.Loading),
            isRefreshing = isRefreshing,
            error = error ?: states?.firstError()?.let(TvLoadError::from),
        )
        loadLog.onUpdate(page)
        onUpdate(page)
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
    }
}
