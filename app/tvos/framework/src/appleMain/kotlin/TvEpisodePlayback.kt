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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.data.models.episode.displayName
import me.him188.ani.app.data.repository.media.SelectorMediaSourceEpisodeCacheRepository
import me.him188.ani.app.data.repository.subject.SubjectCollectionRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.episode.EpisodeCompletionContext.isKnownCompleted
import me.him188.ani.app.domain.episode.EpisodeFetchSelectPlayState
import me.him188.ani.app.domain.episode.EpisodeSession
import me.him188.ani.app.domain.episode.MediaFetchSelectBundle
import me.him188.ani.app.domain.episode.SubjectEpisodeInfoBundle
import me.him188.ani.app.domain.episode.findNeighborEpisode
import me.him188.ani.app.domain.foundation.LoadError
import me.him188.ani.app.domain.media.fetch.MediaSourceFetchResult
import me.him188.ani.app.domain.media.fetch.MediaSourceFetchState
import me.him188.ani.app.domain.media.hls.SlowRead
import me.him188.ani.app.domain.media.hls.SlowReadMonitor
import me.him188.ani.app.domain.media.player.prefetch.MediaPrefetchController
import me.him188.ani.app.domain.media.resolver.MediaResolver
import me.him188.ani.app.domain.media.selector.FastestMediaAutoSelectUseCase
import me.him188.ani.app.domain.media.selector.ManualSourceStore
import me.him188.ani.app.domain.media.selector.MaybeExcludedMedia
import me.him188.ani.app.domain.player.VideoLoadingState
import me.him188.ani.app.domain.player.extension.AutoSelectExtension
import me.him188.ani.app.domain.player.extension.MarkAsWatchedExtension
import me.him188.ani.app.domain.player.extension.ObserveWebMediaSourcePreferenceExtension
import me.him188.ani.app.domain.player.extension.PlaybackSpeedExtension
import me.him188.ani.app.domain.player.extension.RememberPlayProgressExtension
import me.him188.ani.app.domain.player.extension.SaveMediaPreferenceExtension
import me.him188.ani.app.domain.player.extension.SwitchMediaOnNoPictureExtension
import me.him188.ani.app.domain.player.extension.SwitchMediaOnPlayerErrorExtension
import me.him188.ani.app.domain.player.extension.SwitchNextEpisodeExtension
import me.him188.ani.app.domain.player.extension.WatchTogetherPlayerExtension
import me.him188.ani.datasources.api.Media
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.features.PlaybackSpeed
import platform.AVFoundation.defaultRate
import kotlin.time.Duration.Companion.seconds

enum class TvVideoState {
    /** 正在加载剧集信息 */
    LOADING_EPISODE,

    /** 正在查询数据源, 还没有选择资源 */
    SEARCHING,

    /** 所有数据源都已查询完毕, 但没有可以播放的资源 */
    NO_MEDIA,

    /** 已选择资源, 正在取得视频地址 */
    RESOLVING,

    /** 视频已交给播放器 */
    LOADED,

    /** 所选资源无法播放. 稍后可能会自动换源 */
    FAILED,

    /** 剧集信息加载失败 */
    EPISODE_ERROR,
}

/** 一个可以选择的资源 */
class TvMediaOption(
    val id: String,
    val sourceName: String,
    /** 线路或字幕组 */
    val alliance: String,
    val resolution: String,
    val title: String,
    internal val media: Media,
)

class TvEpisodePlaybackState(
    val episodeId: Int,
    val subjectName: String,
    /** 条目封面. 还没有加载到时为空 */
    val subjectImageUrl: String,
    /** 例如 `03` */
    val episodeSort: String,
    val episodeName: String,
    /** 剧集简介. 剧集没有简介时为条目简介 */
    val summary: String,
    val videoState: TvVideoState,
    val options: List<TvMediaOption>,
    /** 没有选择时为 `null` */
    val selectedOptionId: String?,
    /** 为这部番剧手动选择的数据源的名称, 播放时总是优先使用它. 自动选源时为 `null` */
    val manualSourceName: String?,
    /** 正在等待的手动选择过的数据源的名称. 它没有资源时为 `null`, 此时使用其他数据源 */
    val pendingManualSourceName: String?,
    /** 选择的资源是否来自手动选择过的数据源 */
    val isManualSourceSelected: Boolean,
    /** 已经查询完毕的数据源数量 */
    val completedSourceCount: Int,
    val totalSourceCount: Int,
)

/**
 * 播放一个条目的剧集: 查询数据源, 自动选源, 出错时换源, 从上次的进度继续播放, 保存进度, 标记看过和自动连播.
 *
 * 同一个对象播放的剧集为一轮, 自动选源时优先使用本轮上一次播放的数据源, 规则见 [FastestMediaAutoSelectUseCase].
 *
 * 由上游的 [EpisodeFetchSelectPlayState] 实现. 必须在主线程使用, 回调也在主线程执行. 不再使用时必须 [close].
 *
 * @param player 由此对象管理, [close] 时会一并关闭
 * @param onState 剧集, 加载状态或可选资源变化时调用
 * @param onSpeed 倍速变化时调用, 参数为当前倍速和可以选择的倍速
 * @param onNextEpisode 下一集变化时调用, 参数为剧集 ID. 没有下一集或下一集还没有播出时为 `null`
 * @param onVideoEnhancement 开始播放时调用一次, 参数为设置的画质增强档位
 * @param onSlowRead 播放器读取视频等待过久时调用, 参数为 [SlowRead.isOpeningPreviewPending]
 */
class TvEpisodePlayback(
    private val application: TvApplication,
    private val player: TvPlayer,
    private val subjectId: Int,
    episodeId: Int,
    private val onState: (TvEpisodePlaybackState) -> Unit,
    onSpeed: (Float, List<Float>) -> Unit,
    onNextEpisode: (Int?) -> Unit,
    onVideoEnhancement: (TvVideoEnhancement) -> Unit,
    onSlowRead: (Boolean) -> Unit,
) {
    private val koin = application.koin
    private val backgroundScope: CoroutineScope = application.scope.childScope()
    private val resolver = koin.get<MediaResolver>()

    private val settings = koin.get<SettingsRepository>()
    private val manualSources = koin.get<ManualSourceStore>()

    /** 本次播放中选择的倍速, 切换剧集后仍然有效 */
    private val selectedSpeed = MutableStateFlow<Float?>(null)
    private val speed: Flow<Float> = combine(settings.videoScaffoldConfig.flow, selectedSpeed) { config, selected ->
        selected ?: config.playbackSpeed
    }.distinctUntilChanged()

    /** 只有声音而没有画面, 因此已经停止播放的资源. 开始加载资源后为 `null` */
    private val noPictureMediaId = MutableStateFlow<String?>(null)

    private val playState = EpisodeFetchSelectPlayState(
        subjectId = subjectId,
        initialEpisodeId = episodeId,
        player = player.mediampPlayer,
        backgroundScope = backgroundScope,
        extensions = listOf(
            PlaybackSpeedExtension.Factory(speed),
            RememberPlayProgressExtension,
            WatchTogetherPlayerExtension,
            MarkAsWatchedExtension,
            SwitchNextEpisodeExtension.Factory { nextEpisodeFlow(subjectId, it).first() },
            SwitchMediaOnPlayerErrorExtension,
            SwitchMediaOnNoPictureExtension.Factory(noPictureMediaId),
            AutoSelectExtension,
            SaveMediaPreferenceExtension,
            ObserveWebMediaSourcePreferenceExtension,
        ),
        koin = koin,
        sharingStarted = SharingStarted.WhileSubscribed(5_000),
    )

    /** 提前下载正在播放的视频中的一段 */
    internal val prefetchController: MediaPrefetchController get() = playState.playerSession.prefetchController

    /** 当前剧集选择的资源 */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val selectedMedia: Flow<Media?> = playState.episodeSessionFlow
        .flatMapLatest { it.fetchSelectFlow }
        .flatMapLatest { it?.mediaSelector?.selected ?: flowOf(null) }

    private val callbackJob: Job
    private val preloadJob: Job

    private val autoSelect = koin.get<FastestMediaAutoSelectUseCase>()
    private val round = autoSelect.startRound()

    init {
        callbackJob = backgroundScope.launch(Dispatchers.Main) {
            awaitMediaSources()
            playState.onUIReady()
            @OptIn(ExperimentalCoroutinesApi::class)
            playState.episodeSessionFlow.flatMapLatest { observeState(it) }.collect { onState(it) }
        }
        preloadJob = backgroundScope.launch(Dispatchers.Default) {
            TvNextEpisodePreloader(koin, playState) { nextEpisodeFlow(subjectId, it) }.run()
        }
        backgroundScope.launch(Dispatchers.Main) {
            player.mediampPlayer.state.collect { if (it.mediaStatus == MediaStatus.Opening) noPictureMediaId.value = null }
        }
        backgroundScope.launch(Dispatchers.Main) {
            onVideoEnhancement(settings.videoScaffoldConfig.flow.first().defaultVideoEnhancement)
        }
        backgroundScope.launch(Dispatchers.Main) {
            koin.get<SlowReadMonitor>().slowReads.collect { onSlowRead(it.isOpeningPreviewPending) }
        }
        backgroundScope.launch(Dispatchers.Main) {
            // 一起看时使用房主的倍速, 因此以播放器的倍速为准
            player.mediampPlayer.features.getOrFail(PlaybackSpeed).valueFlow.distinctUntilChanged().collect { speed ->
                // 系统播放界面继续播放时使用 defaultRate
                player.avPlayer.defaultRate = speed
                onSpeed(speed, settings.videoScaffoldConfig.flow.first().speedOptions())
            }
        }
        backgroundScope.launch(Dispatchers.Main) {
            @OptIn(ExperimentalCoroutinesApi::class)
            playState.episodeSessionFlow.flatMapLatest { session ->
                nextEpisodeFlow(subjectId, session.episodeId)
                    .catch { logger.warn(it) { "Failed to find next episode, episodeId=${session.episodeId}" } }
                    // 切换剧集后, 在找到新的下一集前不能使用上一次的结果
                    .onStart { emit(null) }
            }.distinctUntilChanged().collect { onNextEpisode(it) }
        }
    }

    /**
     * 首次启动 App 时数据源订阅还没有下载完, 而查询会话只使用创建时已有的数据源, 因此需要先等待.
     * 超时后仍然继续, 由界面显示没有资源.
     */
    private suspend fun awaitMediaSources() {
        withTimeoutOrNull(15.seconds) { application.isMediaSourcesReady.first { it } }
    }

    fun switchEpisode(episodeId: Int) {
        backgroundScope.launch { playState.switchEpisode(episodeId) }
    }

    /** 从头播放当前剧集. 暂停时也会开始播放. */
    fun restart() {
        player.mediampPlayer.seekTo(0)
        player.mediampPlayer.play()
    }

    /** 选择资源, 从当前进度继续播放. 会记住此选择, 之后总是优先使用相同的数据源, 直到 [clearManualSource]. */
    fun selectOption(option: TvMediaOption) {
        backgroundScope.launch {
            val selector = playState.episodeSessionFlow.value.fetchSelectFlow.first()?.mediaSelector ?: return@launch
            selector.select(option.media)
        }
        // 上游在 1 秒后才保存, 并且只在选择的资源变化时保存. 立即关闭播放界面或切换剧集时也需要保存
        application.scope.launch(Dispatchers.Default) { manualSources.set(subjectId, option.media) }
    }

    /** 恢复自动选源, 不影响正在播放的资源. */
    fun clearManualSource() {
        // 立即关闭播放界面时也需要保存
        application.scope.launch(Dispatchers.Default) { manualSources.clear(subjectId) }
    }

    /** 正在播放的资源只有声音而没有画面时调用. 停止播放, 并与播放失败一样自动换源. */
    fun reportNoPicture() {
        backgroundScope.launch(Dispatchers.Main) {
            val media = playState.episodeSessionFlow.value.fetchSelectFlow.first()?.mediaSelector?.selected?.value
                ?: return@launch
            // 等待期间可能已经开始加载其他资源
            if (player.mediampPlayer.state.value.mediaStatus != MediaStatus.Ready) return@launch
            logger.warn { "No picture, mediaId=${media.mediaId}" }
            playState.playerSession.stopPlayback()
            noPictureMediaId.value = media.mediaId
        }
    }

    /** 设置本次播放的倍速. 开启了记住倍速时也用于之后的播放. */
    fun selectSpeed(speed: Float) {
        selectedSpeed.value = speed
        application.scope.launch(Dispatchers.Main) {
            settings.videoScaffoldConfig.update { if (rememberPlaybackSpeed) copy(playbackSpeed = speed) else this }
        }
    }

    /** 重新加载剧集信息, 或重新查询数据源. 查询会话中没有任何数据源时需要重新创建此对象. */
    fun retry() {
        val session = playState.episodeSessionFlow.value
        backgroundScope.launch {
            // 使用过期的缓存时, 加载失败后仍有剧集信息, 此时也需要重新查询数据源
            if (session.infoLoadErrorStateFlow.value != null && session.infoBundleFlow.first() == null) {
                session.restartLoad()
                return@launch
            }
            // 否则会得到缓存中相同的播放页, 其中的链接可能已经失效
            koin.get<SelectorMediaSourceEpisodeCacheRepository>().clearByRequestedSubject(subjectId)
            session.fetchSelectFlow.first()?.mediaFetchSession?.mediaSourceResults
                // restart 会启用已停用的数据源
                ?.filter { it.state.value !is MediaSourceFetchState.Disabled }
                ?.forEach { it.restart() }
            // 重新加载剧集信息并开始自动选源
            playState.switchEpisode(session.episodeId)
        }
    }

    /** 保存进度并停止播放. */
    fun close() {
        callbackJob.cancel()
        preloadJob.cancel()
        // 立即释放, 而不是在下面的协程中, 否则会清除下一轮播放的状态
        autoSelect.endRound(round)
        application.scope.launch(Dispatchers.Main) {
            try {
                withContext(Dispatchers.Default) { playState.onClose() }
            } catch (e: Exception) {
                logger.warn(e) { "Failed to close playback" }
            } finally {
                backgroundScope.cancel()
                player.close()
            }
        }
    }

    /** 自动连播和界面的「下一集」都使用此结果 */
    private fun nextEpisodeFlow(subjectId: Int, episodeId: Int): Flow<Int?> =
        koin.get<SubjectCollectionRepository>().subjectCollectionFlow(subjectId).map { subject ->
            subject.episodes.findNeighborEpisode(episodeId, offset = 1)
                ?.takeIf { it.episodeInfo.isKnownCompleted(subject.recurrence) }
                ?.episodeId
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeState(session: EpisodeSession): Flow<TvEpisodePlaybackState> = combine(
        session.infoBundleFlow.onStart { emit(null) },
        session.infoLoadErrorStateFlow,
        session.fetchSelectFlow.onStart { emit(null) }.flatMapLatest { observeMedia(it) },
        playState.playerSession.videoLoadingState,
        combine(
            player.mediampPlayer.state.map { it.mediaStatus == MediaStatus.Idle }.distinctUntilChanged(),
            noPictureMediaId,
            ::Pair,
        ),
    ) { info, error, media, loadingState, (isPlayerIdle, noPictureMediaId) ->
        val hasNoPicture = media.selectedId != null && media.selectedId == noPictureMediaId
        buildState(session.episodeId, info, error, media, loadingState, isPlayerIdle, hasNoPicture)
    }

    private class MediaState(
        val options: List<TvMediaOption>,
        val selectedId: String?,
        val completedSourceCount: Int,
        val totalSourceCount: Int,
        /** 是否已经查询完毕, 并且自动选源已经结束 */
        val isCompleted: Boolean,
        val manualSourceName: String?,
        val pendingManualSourceName: String?,
        val isManualSourceSelected: Boolean,
    )

    /** 手动选择过的数据源, 以及它在查询会话中的状态. 会话中没有它时 [state] 为 `null` */
    private class ManualSource(val id: String, val state: MediaSourceFetchState?)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeManualSource(sources: List<MediaSourceFetchResult>): Flow<ManualSource?> =
        manualSources.flow(subjectId).map { it?.mediaSourceId }.distinctUntilChanged().flatMapLatest { id ->
            if (id == null) return@flatMapLatest flowOf(null)
            val states = sources.find { it.mediaSourceId == id }?.state ?: flowOf(null)
            states.map { ManualSource(id, it) }
        }

    private fun observeMedia(bundle: MediaFetchSelectBundle?): Flow<MediaState> {
        if (bundle == null) {
            return observeManualSource(emptyList()).map { manual ->
                MediaState(
                    emptyList(), null, 0, 0, isCompleted = false,
                    manualSourceName = manual?.id, pendingManualSourceName = null, isManualSourceSelected = false,
                )
            }
        }
        val sources = bundle.mediaFetchSession.mediaSourceResults
        val sourceNames = sources.associate { it.mediaSourceId to it.sourceInfo.displayName }
        val completedCount: Flow<Int> =
            if (sources.isEmpty()) flowOf(0) else combine(sources.map { it.state }) { states ->
                states.count { it is MediaSourceFetchState.Completed || it is MediaSourceFetchState.Disabled }
            }
        return combine(
            bundle.mediaSelector.filteredCandidates.onStart { emit(emptyList()) },
            bundle.mediaSelector.selected,
            completedCount,
            autoSelect.finishedSelector.map { it === bundle.mediaSelector }.distinctUntilChanged(),
            observeManualSource(sources),
        ) { candidates, selected, completed, isAutoSelectFinished, manual ->
            val isManualSourcePending = when (manual?.state) {
                null, MediaSourceFetchState.Disabled -> false
                is MediaSourceFetchState.Completed ->
                    candidates.any { it is MaybeExcludedMedia.Included && it.result.mediaSourceId == manual.id }

                else -> true
            }
            MediaState(
                options = candidates.filterIsInstance<MaybeExcludedMedia.Included>()
                    .map { it.result }
                    .filter { media -> resolver.supports(media) }
                    .map { media ->
                        TvMediaOption(
                            id = media.mediaId,
                            sourceName = sourceNames[media.mediaSourceId] ?: media.mediaSourceId,
                            alliance = media.properties.alliance,
                            resolution = media.properties.resolution,
                            title = media.originalTitle,
                            media = media,
                        )
                    },
                selectedId = selected?.mediaId,
                completedSourceCount = completed,
                totalSourceCount = sources.size,
                isCompleted = sources.isEmpty() || (completed == sources.size && isAutoSelectFinished),
                // 数据源已经删除时没有名称
                manualSourceName = manual?.let { sourceNames[it.id] ?: it.id },
                pendingManualSourceName = if (isManualSourcePending) manual?.let { sourceNames[it.id] } else null,
                isManualSourceSelected = manual != null && selected?.mediaSourceId == manual.id,
            )
        }
    }

    private fun buildState(
        episodeId: Int,
        info: SubjectEpisodeInfoBundle?,
        error: LoadError?,
        media: MediaState,
        loadingState: VideoLoadingState,
        isPlayerIdle: Boolean,
        hasNoPicture: Boolean,
    ) = TvEpisodePlaybackState(
        episodeId = episodeId,
        subjectName = info?.subjectInfo?.displayName.orEmpty(),
        subjectImageUrl = info?.subjectInfo?.imageLarge.orEmpty(),
        episodeSort = info?.episodeInfo?.sort?.toString().orEmpty(),
        episodeName = info?.episodeInfo?.displayName.orEmpty(),
        summary = info?.run { episodeInfo.desc.ifBlank { subjectInfo.summary } }.orEmpty().trim(),
        videoState = when {
            info == null -> if (error != null) TvVideoState.EPISODE_ERROR else TvVideoState.LOADING_EPISODE
            media.selectedId == null ->
                if (media.isCompleted) {
                    TvVideoState.NO_MEDIA
                } else {
                    TvVideoState.SEARCHING
                }

            loadingState is VideoLoadingState.Failed || hasNoPicture -> TvVideoState.FAILED
            // 切换剧集后, 在开始加载新的资源前 loadingState 仍是上一集的状态
            loadingState is VideoLoadingState.Succeed && !isPlayerIdle -> TvVideoState.LOADED
            else -> TvVideoState.RESOLVING
        },
        options = media.options,
        selectedOptionId = media.selectedId,
        manualSourceName = media.manualSourceName,
        pendingManualSourceName = media.pendingManualSourceName,
        isManualSourceSelected = media.isManualSourceSelected,
        completedSourceCount = media.completedSourceCount,
        totalSourceCount = media.totalSourceCount,
    )

    private companion object {
        private val logger = logger<TvEpisodePlayback>()
    }
}
