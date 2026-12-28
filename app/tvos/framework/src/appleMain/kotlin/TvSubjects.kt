/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import androidx.paging.PagingData
import androidx.paging.filter
import androidx.paging.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import me.him188.ani.app.data.models.episode.displayName
import me.him188.ani.app.data.models.player.EpisodeHistory
import me.him188.ani.app.data.models.player.playProgress
import me.him188.ani.app.data.models.preference.NsfwMode
import me.him188.ani.app.data.models.subject.ContinueWatchingStatus
import me.him188.ani.app.data.models.subject.RelatedSubjectInfo
import me.him188.ani.app.data.models.subject.SubjectCollectionCounts
import me.him188.ani.app.data.models.subject.SubjectCollectionInfo
import me.him188.ani.app.data.models.subject.SubjectInfo
import me.him188.ani.app.data.models.subject.SubjectProgressInfo
import me.him188.ani.app.data.models.subject.SubjectRelation
import me.him188.ani.app.data.models.subject.subjectInfo
import me.him188.ani.app.data.network.BangumiRelatedPeopleService
import me.him188.ani.app.data.network.TrendsRepository
import me.him188.ani.app.data.persistent.database.AniDatabase
import me.him188.ani.app.data.repository.episode.EpisodeCollectionRepository
import me.him188.ani.app.data.repository.episode.setEpisodeWatched
import me.him188.ani.app.data.repository.episode.toEpisodeCollectionInfo
import me.him188.ani.app.data.repository.player.EpisodePlayHistoryRepository
import me.him188.ani.app.data.repository.player.PlaybackHistorySyncer
import me.him188.ani.app.data.repository.subject.CollectionsFilterQuery
import me.him188.ani.app.data.repository.subject.FollowedSubjectsRepository
import me.him188.ani.app.data.repository.subject.SubjectCollectionRepository
import me.him188.ani.app.data.repository.subject.SubjectSearchRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.episode.EpisodeCompletionContext.isKnownCompleted
import me.him188.ani.app.domain.episode.EpisodeCompletionContext.isKnownOnAir
import me.him188.ani.app.domain.episode.findNeighborEpisode
import me.him188.ani.app.domain.search.SubjectSearchQuery
import me.him188.ani.app.domain.search.withNsfwFilter
import me.him188.ani.app.tools.WeekFormatter
import me.him188.ani.datasources.api.EpisodeSort
import me.him188.ani.datasources.api.PackedDate
import me.him188.ani.datasources.api.toLocalDateOrNull
import me.him188.ani.datasources.api.topic.UnifiedCollectionType
import me.him188.ani.datasources.api.topic.isDoneOrDropped
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class TvSubject(
    val id: Int,
    val name: String,
    val imageUrl: String,
    /** 观看进度, 例如 `继续观看 03`. 只有 [TvSubjectCatalog.followed] 提供 */
    val progressText: String? = null,
)

/** 播放过或将要播放的剧集, 包含从其他设备同步来的记录. */
class TvPlayHistory(
    val subject: TvSubject,
    val episodeId: Int,
    /** 例如 `03` */
    val episodeSort: String,
    val episodeName: String,
    /** `0..1` */
    val progress: Float,
)

/** 探索, 追番和搜索的条目列表. 各方法返回的 [TvSubjectPager] 由调用方关闭. */
class TvSubjectCatalog(private val application: TvApplication) {
    private val koin = application.koin
    private val nsfwMode: Flow<NsfwMode> = koin.get<SettingsRepository>().nsfwModeFlow

    /** Bangumi 热度排行 */
    fun trending(onUpdate: (TvSubjectPage) -> Unit): TvSubjectPager =
        pager("trending", onUpdate) { mode ->
            koin.get<TrendsRepository>().trendingRankingPager().map { page ->
                page.map { it.subject.subjectInfo }.filter { it.isVisible(mode) }.map { it.toTvSubject() }
            }
        }

    /** 收藏为在看的条目, 有新剧集可看的在前. 需要登录. */
    fun followed(onUpdate: (TvSubjectPage) -> Unit): TvSubjectPager =
        pager("followed", onUpdate) { mode ->
            koin.get<FollowedSubjectsRepository>().followedSubjectsPager().map { page ->
                page.filter { it.subjectInfo.isVisible(mode) }.map {
                    it.subjectInfo.toTvSubject(it.subjectProgressInfo.continueWatchingStatus.toProgressText())
                }
            }
        }

    /** 用户收藏的条目, 最近更新的在前. 需要登录. */
    fun collection(type: TvCollectionType, onUpdate: (TvSubjectPage) -> Unit): TvSubjectPager {
        val window = SubjectPagingWindow()
        val collections = koin.get<SubjectCollectionRepository>()
        val query = CollectionsFilterQuery(type.toUnified())
        return pager("collection $type", onUpdate, window) { mode ->
            window.pages { config -> collections.subjectCollectionsPager(query, config) }.map { page ->
                page.map { it.subjectInfo }.filter { it.isVisible(mode) }.map { it.toTvSubject() }
            }
        }
    }

    fun search(keywords: String, onUpdate: (TvSubjectPage) -> Unit): TvSubjectPager =
        pager("search", onUpdate) { mode ->
            val query = SubjectSearchQuery(keywords).normalized().withNsfwFilter(mode)
            koin.get<SubjectSearchRepository>().searchSubjects(query).map { page ->
                page.map { it.subjectInfo }.filter { it.isVisible(mode) }.map { it.toTvSubject() }
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun pager(
        name: String,
        onUpdate: (TvSubjectPage) -> Unit,
        window: SubjectPagingWindow? = null,
        pages: (NsfwMode) -> Flow<PagingData<TvSubject>>,
    ) = TvSubjectPager(application.scope, name, nsfwMode.flatMapLatest { pages(it) }, window, onUpdate)

    /** 界面没有模糊封面的功能, 因此只在用户选择直接显示时才列出 NSFW 条目. */
    private fun SubjectInfo.isVisible(mode: NsfwMode) = !nsfw || mode == NsfwMode.DISPLAY
}

internal val SettingsRepository.nsfwModeFlow: Flow<NsfwMode>
    get() = uiSettings.flow.map { it.searchSettings.nsfwMode }.distinctUntilChanged()

/** 观察各收藏状态的条目数量. 需要登录. 不再使用时必须 [close]. 回调在主线程执行. */
class TvCollectionCountsObserver(
    application: TvApplication,
    onUpdate: (TvCollectionCounts) -> Unit,
) {
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            application.koin.get<SubjectCollectionRepository>().subjectCollectionCountsFlow()
                .catch { logger.warn(it) { "Failed to load collection counts" } }
                .filterNotNull()
                .collect { onUpdate(TvCollectionCounts(it)) }
        }
    }

    fun close() = scope.cancel()

    private companion object {
        val logger = logger<TvCollectionCountsObserver>()
    }
}

class TvCollectionCounts internal constructor(private val counts: SubjectCollectionCounts) {
    fun get(type: TvCollectionType): Int = counts.getCount(type.toUnified())
}

/** 每个条目最近播放的一集, 最近的在前. */
internal fun List<EpisodeHistory>.toRecentHistories(maxCount: Int): List<TvPlayHistory> =
    sortedByDescending { it.updatedAtMillis }
        .distinctBy { it.subjectId }
        .mapNotNull { it.toTvPlayHistory() }
        .take(maxCount)

/** @return 不知道所属的条目时为 `null` */
internal fun EpisodeHistory.toTvPlayHistory(): TvPlayHistory? {
    return TvPlayHistory(
        subject = TvSubject(subjectId ?: return null, subjectName.orEmpty(), subjectImageUrl.orEmpty()),
        episodeId = episodeId,
        episodeSort = episodeSort?.formatEpisodeSort().orEmpty(),
        episodeName = episodeName.orEmpty(),
        progress = playProgress ?: 0f,
    )
}

private fun Float.formatEpisodeSort(): String =
    if (this == toInt().toFloat()) toInt().toString().padStart(2, '0') else toString()

enum class TvCollectionType {
    NOT_COLLECTED, WISH, DOING, DONE, ON_HOLD, DROPPED;

    internal fun toUnified(): UnifiedCollectionType = UnifiedCollectionType.valueOf(name)

    internal companion object {
        fun from(type: UnifiedCollectionType): TvCollectionType = valueOf(type.name)
    }
}

class TvEpisode(
    val id: Int,
    /** 例如 `03` */
    val sort: String,
    val name: String,
    /** 剧照, 没有时为 `null` */
    val imageUrl: String?,
    /** 标记为看过或抛弃 */
    val isWatched: Boolean,
    /** 还没有播出 */
    val isUpcoming: Boolean,
    /** 上次播放到的位置, `0..1`. 没有播放过时为 0 */
    val progress: Float,
    /** 播放过但没有看完 */
    val isInProgress: Boolean,
)

/** 与上游的 [SubjectRelation] 一一对应 */
enum class TvSubjectRelation {
    SEQUEL, PREQUEL, DERIVED, SPECIAL, MAIN_STORY, COMPILATION;

    internal companion object {
        fun from(relation: SubjectRelation): TvSubjectRelation = valueOf(relation.name)
    }
}

class TvRelatedSubject(
    val subject: TvSubject,
    /** 其他关系为 `null` */
    val relation: TvSubjectRelation?,
)

class TvSubjectDetails(
    val subject: TvSubject,
    val originalName: String,
    val summary: String,
    val backdropUrl: String?,
    /** 例如 `2023-09-29`, 未知时为空 */
    val airDate: String,
    /** 例如 `8.8`, 没有评分时为空 */
    val score: String,
    val tags: List<String>,
    val collectionType: TvCollectionType,
    val episodes: List<TvEpisode>,
    /** 继续观看的剧集. 没有可以播放的剧集时为 -1 */
    val nextEpisodeId: Int,
    /** 已看到最新一集或已看完, 播放 [nextEpisodeId] 只是重看时的状态, 例如 `周六更新`. 其他情况为 `null` */
    val caughtUpText: String?,
    /** 没有可以播放的剧集时的原因, 例如 `周六开播`. 有时为 `null` */
    val unplayableText: String?,
    /** 正在从服务器重新加载, 完成前其他属性仍为本机缓存的数据 */
    val isRefreshing: Boolean,
)

/** 使单个条目的缓存过期. 上游的 [SubjectCollectionRepository.invalidateAllCaches] 会使所有条目和收藏列表一起过期. */
internal class TvSubjectCache(database: AniDatabase) {
    private val subjectDao = database.subjectCollection()
    private val episodeDao = database.episodeCollection()

    /** 正在观察此条目的 [SubjectCollectionRepository.subjectCollectionFlow] 会从服务器重新加载. 没有缓存时不做任何事. */
    suspend fun invalidate(subjectId: Int) {
        val subject = subjectDao.getById(subjectId) ?: return
        subjectDao.upsert(subject.copy(lastFetched = 0))
    }

    /**
     * 缓存中有条目但没有剧集时, 使条目过期. 没有缓存时等待加载条目. 每次加载最多调用一次, 因为条目可能真的没有剧集.
     *
     * 上游先保存条目再保存剧集, 不在同一个事务中. 如果在两者之间取消, 例如离开了收藏页, 条目在缓存过期前会一直没有剧集.
     */
    suspend fun refetchMissingEpisodes(subjectId: Int) {
        subjectDao.findById(subjectId).filterNotNull().first()
        delay(500.milliseconds) // 条目可能刚刚保存, 等待保存剧集
        if (episodeDao.listIdBySubjectId(subjectId).first().isNotEmpty()) return
        logger.warn { "Subject $subjectId is cached without episodes, refetching" }
        invalidate(subjectId)
    }

    private companion object {
        private val logger = logger<TvSubjectCache>()
    }
}

/**
 * 加载并观察条目详情, 观看进度. 不再使用时必须 [close]. 回调在主线程执行.
 *
 * @param onRelatedSubjects 加载完前传, 续集等关联条目时调用
 * @param onError 加载失败时调用, 可以用 [retry] 重试
 */
class TvSubjectDetailsLoader(
    private val application: TvApplication,
    private val subjectId: Int,
    private val onUpdate: (TvSubjectDetails) -> Unit,
    private val onRelatedSubjects: (List<TvRelatedSubject>) -> Unit,
    private val onError: (TvLoadError) -> Unit,
) {
    private val koin = application.koin
    private val collections = koin.get<SubjectCollectionRepository>()
    private val histories = koin.get<EpisodePlayHistoryRepository>()
    private val subjectDao = koin.get<AniDatabase>().subjectCollection()
    private val episodeDao = koin.get<AniDatabase>().episodeCollection()
    private val cache = TvSubjectCache(koin.get())
    private val scope: CoroutineScope = application.scope.childScope() + Dispatchers.Main
    private var loadJob: Job? = null

    init {
        // 取得其他设备的最新进度
        koin.get<PlaybackHistorySyncer>().requestSync()
        retry()
    }

    fun retry() = load(invalidateCache = false)

    /** 从服务器重新加载条目, 剧集和其他设备的观看进度. */
    fun refresh() {
        koin.get<PlaybackHistorySyncer>().requestSync()
        load(invalidateCache = true)
    }

    private fun load(invalidateCache: Boolean) {
        loadJob?.cancel()
        loadJob = scope.launch {
            launch { loadRelatedSubjects() }
            launch { cache.refetchMissingEpisodes(subjectId) }
            var cached: SubjectCollectionInfo? = null
            try {
                // 缓存过期后, observeDetails 会从服务器重新加载
                if (invalidateCache) cache.invalidate(subjectId)
                coroutineScope {
                    launch { failWhenNotFetched() }
                    observeDetails(collections.subjectCollectionFlow(subjectId).onEach { cached = it })
                        .collect { onUpdate(it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Failed to load subject $subjectId" }
                onError(TvLoadError.from(e))
            }
            // 上游的 flow 加载失败后会结束, 而本机的修改和播放进度仍需要显示
            cached?.let { info -> observeCachedDetails(info).collect { onUpdate(it) } }
        }
    }

    /** 服务器没有此条目时, 上游既不保存也不抛出异常, 因此等待太久时视为失败. */
    private suspend fun failWhenNotFetched() {
        isFetching().collectLatest { isFetching ->
            if (!isFetching) return@collectLatest
            delay(FETCH_TIMEOUT)
            throw NoSuchElementException("Subject $subjectId is not available from server")
        }
    }

    /** 关联条目不影响播放, 因此加载失败时不提示. */
    private suspend fun loadRelatedSubjects() {
        try {
            koin.get<BangumiRelatedPeopleService>().relatedSubjectsFlow(subjectId).collect { list ->
                onRelatedSubjects(list.map { it.toTvRelatedSubject() })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Failed to load related subjects of $subjectId" }
        }
    }

    /** 修改收藏类型. 需要登录. 成功后会通过 `onUpdate` 更新, 失败时调用 `onError`. */
    fun setCollectionType(type: TvCollectionType) {
        // 即使离开了页面也要完成
        application.scope.launch(Dispatchers.Main) {
            try {
                collections.setSubjectCollectionTypeOrDelete(
                    subjectId,
                    type.toUnified().takeIf { it != UnifiedCollectionType.NOT_COLLECTED },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Failed to set collection type of subject $subjectId" }
                onError(TvLoadError.from(e))
            }
        }
    }

    /**
     * 标记剧集为看过或取消看过. 先保存到本机, 再由上游的 `EpisodeCollectionSyncer` 上传, 因此没有网络时也能使用.
     * 服务器会拒绝没有收藏的条目, 因此只应在收藏后调用.
     */
    fun setEpisodeWatched(episodeId: Int, isWatched: Boolean) {
        // 即使离开了页面也要完成
        application.scope.launch(Dispatchers.Main) {
            try {
                koin.get<EpisodeCollectionRepository>().setEpisodeWatched(subjectId, episodeId, isWatched)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Failed to set watched state of episode $episodeId" }
                onError(TvLoadError.from(e))
            }
        }
    }

    fun close() = scope.cancel()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeDetails(subject: Flow<SubjectCollectionInfo>): Flow<TvSubjectDetails> =
        subject.flatMapLatest { info ->
            combine(
                histories.flowByEpisodeIds(info.episodes.map { it.episodeId }),
                isFetching(),
            ) { histories, isRefreshing ->
                info.toTvSubjectDetails(histories.associateBy { it.episodeId }, isRefreshing)
            }
        }

    /** 只观察本机保存的收藏, 观看状态和播放进度, 不请求服务器. 条目的其他信息使用 [info]. */
    private fun observeCachedDetails(info: SubjectCollectionInfo): Flow<TvSubjectDetails> =
        combine(
            subjectDao.findById(subjectId).map { it?.collectionType ?: info.collectionType },
            episodeDao.filterBySubjectId(subjectId),
            histories.flowByEpisodeIds(info.episodes.map { it.episodeId }),
        ) { collectionType, episodes, histories ->
            val current = episodes.associateBy { it.episodeId }
            val updated = info.episodes.map { current[it.episodeId]?.toEpisodeCollectionInfo() ?: it }
            info.copy(
                collectionType = collectionType,
                episodes = updated,
                progressInfo = SubjectProgressInfo.compute(
                    info.subjectInfo, updated, PackedDate.now(), info.recurrence,
                ),
            ).toTvSubjectDetails(histories.associateBy { it.episodeId }, isRefreshing = false)
        }

    /** 没有缓存, 或缓存失效 (`lastFetched` 为 0). 从服务器加载后为加载的时间. */
    private fun isFetching(): Flow<Boolean> =
        subjectDao.findById(subjectId).map { it == null || it.lastFetched == 0L }.distinctUntilChanged()

    private companion object {
        private val logger = logger<TvSubjectDetailsLoader>()
        private val FETCH_TIMEOUT = 30.seconds
    }
}

private fun SubjectInfo.toTvSubject(progressText: String? = null) =
    TvSubject(subjectId, displayName, imageLarge, progressText)

/** 文字与其他平台的 `SubjectProgressState.buttonText` 相同. */
private fun ContinueWatchingStatus.toProgressText(): String = when (this) {
    ContinueWatchingStatus.Start -> "开始观看"
    is ContinueWatchingStatus.Continue -> "继续观看 ${renderEpAndSort(episodeEp, episodeSort)}"
    is ContinueWatchingStatus.Watched ->
        nextEpisodeAirDate.toLocalDateOrNull()?.let { "${WeekFormatter.System.format(it)}更新" }
            ?: "看过 ${renderEpAndSort(episodeEp, episodeSort)}"

    is ContinueWatchingStatus.NotOnAir ->
        airDate.toLocalDateOrNull()?.let { "${WeekFormatter.System.format(it)}开播" } ?: "还未开播"

    ContinueWatchingStatus.Done -> "已看完"
}

private fun renderEpAndSort(ep: EpisodeSort?, sort: EpisodeSort?): String = when {
    ep == null -> sort.toString()
    sort == null -> ep.toString()
    ep.number == 0f || ep == sort -> sort.toString() // 有些 SP 只有 sort, ep 为 0
    else -> "$ep ($sort)"
}

private fun RelatedSubjectInfo.toTvRelatedSubject() = TvRelatedSubject(
    TvSubject(subjectId, displayName, image.orEmpty()),
    relation?.let { TvSubjectRelation.from(it) },
)

private fun SubjectCollectionInfo.toTvSubjectDetails(
    histories: Map<Int, EpisodeHistory>,
    isRefreshing: Boolean,
): TvSubjectDetails {
    val resumeEpisodeId = findResumeEpisodeId(histories)
    val nextEpisodeId = resumeEpisodeId ?: findNextEpisodeIdByCollection()
    return TvSubjectDetails(
        subject = subjectInfo.toTvSubject(),
        originalName = subjectInfo.name,
        summary = subjectInfo.summary,
        backdropUrl = subjectInfo.tmdbArt?.primaryBackdrop?.large,
        airDate = subjectInfo.airDate.takeIf { it != PackedDate.Invalid }?.toString().orEmpty(),
        score = subjectInfo.ratingInfo.score.takeIf { subjectInfo.ratingInfo.scoreFloat > 0f }.orEmpty(),
        tags = subjectInfo.tags.sortedByDescending { it.count }.take(6).map { it.name },
        collectionType = TvCollectionType.from(collectionType),
        episodes = episodes.map { episode ->
            val history = histories[episode.episodeId]
            val progress = history?.playProgress ?: 0f
            TvEpisode(
                id = episode.episodeId,
                sort = episode.episodeInfo.sort.toString(),
                name = episode.episodeInfo.displayName,
                imageUrl = episode.episodeInfo.imageMedium,
                isWatched = episode.collectionType.isDoneOrDropped(),
                isUpcoming = episode.episodeInfo.isKnownOnAir(recurrence),
                progress = progress,
                isInProgress = history != null && progress > 0f && !isFinished(history),
            )
        },
        nextEpisodeId = nextEpisodeId ?: -1,
        caughtUpText = progressInfo.continueWatchingStatus
            .takeIf { it is ContinueWatchingStatus.Watched || it == ContinueWatchingStatus.Done }
            ?.takeIf { resumeEpisodeId == null && nextEpisodeId == progressInfo.nextEpisodeIdToPlay }
            ?.toProgressText(),
        unplayableText = when {
            nextEpisodeId != null -> null
            episodes.isEmpty() && isRefreshing -> "正在加载剧集"
            else -> progressInfo.continueWatchingStatus
                .takeIf { it is ContinueWatchingStatus.NotOnAir }
                ?.toProgressText()
                ?: "暂无可播放的剧集"
        },
        isRefreshing = isRefreshing,
    )
}

private fun SubjectCollectionInfo.canPlay(episodeId: Int): Boolean = episodes.any {
    it.episodeId == episodeId && !it.episodeInfo.isKnownOnAir(recurrence)
}

/** 播放到结尾, 或者已标记看过并且播放到 `MarkAsWatchedExtension` 自动标记看过的位置. */
private fun SubjectCollectionInfo.isFinished(history: EpisodeHistory): Boolean {
    if (history.isFinished) return true
    val duration = history.durationMillis ?: return false
    val isWatched = episodes.any { it.episodeId == history.episodeId && it.collectionType.isDoneOrDropped() }
    return isWatched && history.positionMillis >= min((duration * 0.9f).toLong(), duration - 100_000)
}

/**
 * 在 Top Shelf 继续观看条目时要播放的剧集, 有剧集可以继续看时与详情页的播放按钮相同.
 *
 * 条目已标记看过或抛弃, 全部看完, 或者正在等待更新时为 `null`.
 *
 * @param histories 条目的播放记录. 没有时根据收藏进度决定
 */
internal fun SubjectCollectionInfo.findContinueWatching(histories: Map<Int, EpisodeHistory>): TvPlayHistory? {
    if (collectionType.isDoneOrDropped()) return null
    val status = progressInfo.continueWatchingStatus
    val canContinueByCollection = status is ContinueWatchingStatus.Continue ||
            // 播放过但没有标记看过时, 不能从第一集重新开始
            (status == ContinueWatchingStatus.Start && histories.isEmpty())
    val nextEpisodeId = findResumeEpisodeId(histories)
        ?: findNextEpisodeIdByCollection().takeIf { canContinueByCollection }
    val next = episodes.find { it.episodeId == nextEpisodeId } ?: return null
    return TvPlayHistory(
        subject = subjectInfo.toTvSubject(),
        episodeId = next.episodeId,
        episodeSort = next.episodeInfo.sort.toString(),
        episodeName = next.episodeInfo.displayName,
        progress = histories[next.episodeId]?.takeIf { !isFinished(it) }?.playProgress ?: 0f,
    )
}

/**
 * 最近播放的一集没有看完时继续看它, 看完了则看下一集. 没有播放记录或下一集还没有播出时为 `null`.
 *
 * 与自动连播相同, 不知道播出时间的下一集视为还没有播出, 除非播放过.
 *
 * 下一集已标记看过但没有播放记录时也为 `null`: 它是在其他地方看的, 播放记录不能代表观看进度.
 */
private fun SubjectCollectionInfo.findResumeEpisodeId(histories: Map<Int, EpisodeHistory>): Int? {
    val latest = histories.values.maxByOrNull { it.updatedAtMillis } ?: return null
    if (!isFinished(latest)) return latest.episodeId
    val next = episodes.findNeighborEpisode(latest.episodeId, offset = 1) ?: return null
    if (next.episodeId in histories) return next.episodeId
    val isWatchedElsewhere = next.collectionType.isDoneOrDropped()
    return next.episodeId.takeIf { !isWatchedElsewhere && next.episodeInfo.isKnownCompleted(recurrence) }
}

/** 根据收藏进度决定要播放的剧集. */
private fun SubjectCollectionInfo.findNextEpisodeIdByCollection(): Int? =
    progressInfo.nextEpisodeIdToPlay?.takeIf { canPlay(it) }
        ?: episodes.firstOrNull { canPlay(it.episodeId) }?.episodeId
