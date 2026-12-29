/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.selector

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.data.models.episode.EpisodeInfo
import me.him188.ani.app.data.models.preference.MediaPreference.Companion.ANY_FILTER
import me.him188.ani.app.data.models.preference.MediaSelectorSettings
import me.him188.ani.app.data.repository.media.EpisodePreferencesRepository
import me.him188.ani.app.data.repository.player.EpisodePlayHistoryRepository
import me.him188.ani.app.domain.media.fetch.MediaFetchSession
import me.him188.ani.app.domain.media.fetch.MediaSourceFetchState
import me.him188.ani.app.domain.media.fetch.isFinal
import me.him188.ani.app.domain.media.resolver.PlaybackPreparation
import me.him188.ani.app.domain.media.resolver.PreparedPlayback
import me.him188.ani.app.domain.media.resolver.toEpisodeMetadata
import me.him188.ani.app.domain.media.selector.MatchMetadata.SubjectMatchKind
import me.him188.ani.app.domain.mediasource.GetMediaSelectorSourceTiersUseCase
import me.him188.ani.app.domain.settings.GetMediaSelectorSettingsFlowUseCase
import me.him188.ani.datasources.api.Media
import me.him188.ani.app.domain.mediasource.codec.MediaSourceTier
import me.him188.ani.datasources.api.source.MediaSourceKind
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** 一个数据源中的线路 */
data class SourceChannel(
    val mediaSourceId: String,
    /** 线路或字幕组. `null` 表示任意 */
    val alliance: String?,
)

/** @param wait 等待它的最长时间. 之后与其他数据源一起比较速度 */
internal class PreferredChannel(val channel: SourceChannel, val wait: Duration)

private val Media.channel get() = SourceChannel(mediaSourceId, properties.alliance)

/** 用户为各个番剧手动选择的数据源, 一直有效, 直到 [clear]. */
class ManualSourceStore(
    private val repository: EpisodePreferencesRepository,
    /** [repository] 保存 `MediaPreference` 的位置 */
    private val store: DataStore<Preferences>,
) {
    /** 没有手动选择时为 `null` */
    fun flow(subjectId: Int): Flow<SourceChannel?> = repository.mediaPreferenceFlow(subjectId).map { preference ->
        preference.mediaSourceId?.takeIf { it != ANY_FILTER }?.let { sourceId ->
            SourceChannel(sourceId, preference.alliance?.takeIf { it != ANY_FILTER })
        }
    }

    /** 保存用户手动选择的 [media]. */
    suspend fun set(subjectId: Int, media: Media) {
        val preference = repository.mediaPreferenceFlow(subjectId).first()
        repository.setMediaPreference(
            subjectId, preference.copy(mediaSourceId = media.mediaSourceId, alliance = media.properties.alliance),
        )
        repository.setPreferredWebMediaSource(subjectId, media.mediaSourceId)
    }

    /** 恢复自动选源. */
    suspend fun clear(subjectId: Int) {
        store.edit { it.remove(stringPreferencesKey(subjectId.toString())) }
        repository.removePreferredWebMediaSource(subjectId)
    }
}

/**
 * tvOS 的自动选源规则, 按顺序:
 *
 * 1. 用户为番剧手动选择过的数据源, 见 [ManualSourceStore].
 * 2. 同一轮播放中, 上一次播放的数据源. 打开播放界面时开始新的一轮, 见 [startRound] 和 [endRound].
 * 3. 最先可以播放的资源. 各个数据源一有精确匹配的资源就开始解析, 不等待其他数据源.
 *    得到第一个结果后, 再等待优先级更高的数据源片刻, 使用其中优先级最高的.
 *
 * 都没有结果, 或关闭了快速选源时, 由上游的 [MediaAutoSelector] 代替第 3 步. 选中的资源由 [preparation] 直接交给播放器.
 */
class FastestMediaAutoSelectUseCase(
    private val manualSources: ManualSourceStore,
    private val preparation: PlaybackPreparation,
    private val playHistory: EpisodePlayHistoryRepository,
    private val getSettings: GetMediaSelectorSettingsFlowUseCase,
    private val getSourceTiers: GetMediaSelectorSourceTiersUseCase,
) : MediaSelectorAutoSelectUseCase {
    /**
     * @param selector 从中得到最后播放的资源, 包括手动选择和出错后更换的
     * @param earlier [selector] 没有选择任何资源时使用
     */
    internal class Previous(val selector: MediaSelector, val earlier: SourceChannel?) {
        val channel get() = selector.selected.value?.channel ?: earlier
    }

    /** 选源时优先的数据源. 两次选源相同时, 结果也相同 */
    internal data class Preference(val manual: SourceChannel?, val previous: SourceChannel?)

    internal class Preloaded(val playback: PreparedPlayback, val preference: Preference) {
        private val time = TimeSource.Monotonic.markNow()
        val isExpired get() = time.elapsedNow() >= PRELOAD_EXPIRY
    }

    /** 一轮播放, 由 [startRound] 创建 */
    class Round internal constructor() {
        /** 本轮的上一次选择 */
        internal var previous: Previous? = null
        internal var preloaded: Preloaded? = null
    }

    /** 保护 [currentRound], 其中的状态, 以及对 [preparation] 的写入, 使结束一轮后不会再写入它的结果 */
    private val lock = SynchronizedObject()
    private var currentRound: Round? = null

    /** 结束之前的一轮并开始新的一轮播放, 不沿用之前播放的数据源. 播放结束时必须 [endRound]. */
    fun startRound(): Round = Round().also { replaceRound(it) }

    /**
     * 结束播放, 并释放准备好的资源. 还在进行的选源和预载之后得到的结果会直接关闭.
     *
     * 新的播放界面可能在旧的关闭之前打开, 因此 [round] 已经被新的一轮代替时不做任何事.
     */
    fun endRound(round: Round) {
        replaceRound(null) { it === round }
    }

    private inline fun replaceRound(new: Round?, condition: (current: Round?) -> Boolean = { true }) {
        val preloaded = synchronized(lock) {
            val current = currentRound
            if (!condition(current)) return
            currentRound = new
            _finishedSelector.value = null
            preparation.clear()
            current?.preloaded
        }
        preloaded?.playback?.close()
    }

    private val _finishedSelector = MutableStateFlow<MediaSelector?>(null)

    /** 最近一次完成自动选源的 [MediaSelector]. 查询完毕后仍可能在准备资源, 完成后没有选择资源才表示没有可以播放的. */
    val finishedSelector: StateFlow<MediaSelector?> = _finishedSelector.asStateFlow()

    override suspend fun invoke(session: MediaFetchSession, mediaSelector: MediaSelector): MediaAutoSelectOutcome =
        try {
            select(session, mediaSelector)
        } finally {
            _finishedSelector.value = mediaSelector
        }

    private suspend fun select(session: MediaFetchSession, mediaSelector: MediaSelector): MediaAutoSelectOutcome {
        var previous: SourceChannel? = null
        val round = synchronized(lock) {
            currentRound?.also {
                previous = it.previous?.channel
                it.previous = Previous(mediaSelector, previous)
            }
        } ?: return MediaAutoSelectOutcome.Exhausted(MediaAutoSelectExhaustCause.PREEMPTED)
        if (mediaSelector.selected.value != null) {
            return MediaAutoSelectOutcome.Exhausted(MediaAutoSelectExhaustCause.PRECONDITION_SELECTED)
        }

        val start = TimeSource.Monotonic.markNow()
        val settings = getSettings().first()
        val manual = getManualSource(session)
        val unresolvable = MutableStateFlow(emptySet<String>())
        val result = selectPreloaded(round, Preference(manual, previous), session, mediaSelector)
            ?: race(session, mediaSelector, settings, manual, previous) { media, episode ->
                try {
                    takePreloaded(round, media) ?: prepare(media, episode)
                } catch (_: PreparedPlayback.UnresolvableException) {
                    unresolvable.update { it + media.mediaId }
                    null
                }
            }
        // 必须先于其他挂起操作, 否则取消时没有人关闭结果
        if (result is MediaRace.Result.Won && !handOff(round, result.playback)) {
            return MediaAutoSelectOutcome.Exhausted(MediaAutoSelectExhaustCause.PREEMPTED)
        }
        val tiers = getSourceTiers().first()
        return when (result) {
            is MediaRace.Result.Won -> {
                val media = result.candidate.result
                val isPreferred = media.mediaSourceId == manual?.mediaSourceId || media.mediaSourceId == previous?.mediaSourceId
                logger.info {
                    "Selected: source=${media.mediaSourceId}, media=${media.mediaId}, preferred=$isPreferred, ${start.elapsedNow()}"
                }
                val reason = if (isPreferred) MediaAutoSelectReason.PREFERRED_SOURCE else MediaAutoSelectReason.WEB_INSTANT
                if (mediaSelector.selectAutomatically(media, expectedSelection = null, SelectTrigger.AUTO_STARTUP) == null) {
                    MediaAutoSelectOutcome.Rejected(media, reason)
                } else {
                    MediaAutoSelectOutcome.Selected(
                        media, reason,
                        if (isPreferred) MediaAutoSelectStage.PREFERRED_SOURCE else MediaAutoSelectStage.INSTANT,
                        result.candidate.metadata.subjectMatchKind,
                        tiers.get(media.mediaSourceId, media.properties.alliance),
                    )
                }
            }

            MediaRace.Result.Preempted -> MediaAutoSelectOutcome.Exhausted(MediaAutoSelectExhaustCause.PREEMPTED)
            MediaRace.Result.NoneAvailable -> {
                logger.info { "No media is available after ${start.elapsedNow()}, unresolvable: ${unresolvable.value.size}" }
                MediaAutoSelector(mediaSelector).select(
                    session,
                    MediaAutoSelector.Config(
                        blacklist = unresolvable.value,
                        web = MediaAutoSelector.Web(
                            sourceTiers = tiers,
                            fastSelect = settings.fastSelectWebKind,
                            exactMatchAfter = Duration.ZERO,
                            fuzzyMatchAfter = (FUZZY_MATCH_AFTER - start.elapsedNow()).coerceAtLeast(Duration.ZERO),
                        ),
                        fallbackToOtherKinds = true,
                    ),
                )
            }
        }
    }

    /**
     * 按相同的规则为 [mediaSelector] 的剧集选择并准备资源, 但不写入选择. 之后为该剧集选源时直接使用.
     *
     * 只保留最近一次的结果. 优先的数据源无法播放时才尝试其他数据源, 以减少请求.
     *
     * @return 是否已经准备好资源. 没有可以播放的资源, 或这一轮播放已经结束时为 `false`
     */
    suspend fun preload(session: MediaFetchSession, mediaSelector: MediaSelector): Boolean {
        val (round, previous) = synchronized(lock) { currentRound?.let { it to it.previous?.channel } } ?: return false
        val manual = getManualSource(session)
        val result = race(
            session, mediaSelector, getSettings().first(), manual, previous, preferredFirst = true,
        ) { media, episode ->
            try {
                prepare(media, episode)
            } catch (_: PreparedPlayback.UnresolvableException) {
                null
            }
        }
        if (result !is MediaRace.Result.Won) return false
        val preloaded = Preloaded(result.playback, Preference(manual, previous))
        val replaced = synchronized(lock) {
            if (currentRound === round) round.preloaded.also { round.preloaded = preloaded } else preloaded
        }
        replaced?.playback?.close()
        if (replaced?.playback === result.playback) return false
        logger.info { "Preloading: source=${result.playback.media.mediaSourceId}, media=${result.playback.media.mediaId}" }
        result.playback.preload()
        return true
    }

    private suspend fun getManualSource(session: MediaFetchSession): SourceChannel? =
        session.request.first().subjectId.toIntOrNull()?.let { manualSources.flow(it).first() }

    private suspend fun race(
        session: MediaFetchSession,
        mediaSelector: MediaSelector,
        settings: MediaSelectorSettings,
        manual: SourceChannel?,
        previous: SourceChannel?,
        preferredFirst: Boolean = false,
        prepare: suspend (Media, EpisodeInfo) -> PreparedPlayback?,
    ): MediaRace.Result<PreparedPlayback> {
        if (manual != null && settings.autoEnableLastSelected) {
            session.mediaSourceResults.firstOrNull { it.mediaSourceId == manual.mediaSourceId }?.enable()
        }
        return MediaRace(
            preferred = listOfNotNull(
                manual?.let { PreferredChannel(it, FUZZY_MATCH_AFTER) },
                previous?.let {
                    val wait = settings.fastSelectWebLowTierToleranceDuration.coerceAtLeast(MIN_PREVIOUS_SOURCE_WAIT)
                    PreferredChannel(it, wait)
                },
            ).distinctBy { it.channel.mediaSourceId },
            includeOthers = settings.fastSelectWebKind,
            timeout = FUZZY_MATCH_AFTER,
            sourceTiers = getSourceTiers().first(),
            preferredFirst = preferredFirst,
            prepare = prepare,
        ).run(mediaSelector.autoSelectSnapshots(sourceSnapshots(session)), mediaSelector.selected)
    }

    private suspend fun prepare(media: Media, episode: EpisodeInfo): PreparedPlayback? {
        val startPosition = playHistory.getResumePositionMillisByEpisodeId(episode.episodeId) ?: 0
        return preparation.prepare(media, episode.toEpisodeMetadata(), startPosition)
    }

    /** @return 这一轮已经结束时为 `false`, 此时已经关闭 [playback] */
    private fun handOff(round: Round, playback: PreparedPlayback): Boolean {
        val isCurrent = synchronized(lock) {
            (currentRound === round).also { if (it) preparation.handOff(playback) }
        }
        if (!isCurrent) playback.close()
        return isCurrent
    }

    /**
     * 直接使用 [preload] 的结果, 不再向其他数据源发起请求.
     *
     * @return 没有为这一集准备, 或之后更换了优先的数据源时为 `null`
     */
    private suspend fun selectPreloaded(
        round: Round,
        preference: Preference,
        session: MediaFetchSession,
        mediaSelector: MediaSelector,
    ): MediaRace.Result.Won<PreparedPlayback>? {
        val mediaId = synchronized(lock) {
            round.preloaded?.takeIf { it.preference == preference && !it.isExpired }?.playback?.media?.mediaId
        } ?: return null
        // 条目信息加载后才能判断资源是否属于这一集
        val snapshot = withTimeoutOrNull(MIN_PREVIOUS_SOURCE_WAIT) {
            mediaSelector.autoSelectSnapshots(sourceSnapshots(session)).first { it.context.allFieldsLoaded() }
        }
        val candidate = snapshot?.candidates?.find { it.result.mediaId == mediaId } ?: return null
        return takePreloaded(round, candidate.result)?.let { MediaRace.Result.Won(candidate, it) }
    }

    private fun takePreloaded(round: Round, media: Media): PreparedPlayback? {
        val current = synchronized(lock) {
            round.preloaded?.takeIf { currentRound === round && it.playback.media.mediaId == media.mediaId }
                ?.also { round.preloaded = null }
        } ?: return null
        if (!current.isExpired) return current.playback
        current.playback.close()
        return null
    }

    private fun sourceSnapshots(session: MediaFetchSession): Flow<List<MediaSourceSelectionSnapshot>> {
        if (session.mediaSourceResults.isEmpty()) return flowOf(emptyList())
        return combine(
            session.mediaSourceResults.map { source ->
                combine(source.state, source.results) { state, results ->
                    // 结束状态可能先于对应的结果到达, 此时读取已经发布的最终结果
                    val currentResults = if (state.isFinal) source.results.first() else results
                    MediaSourceSelectionSnapshot(
                        source.mediaSourceId, source.kind,
                        if (source.state.value == state) state else MediaSourceFetchState.Working,
                        currentResults,
                    )
                }
            },
        ) { it.toList() }
    }

    private companion object {
        private val logger = logger<FastestMediaAutoSelectUseCase>()

        /** 与上游相同, 超过此时间后允许模糊匹配 */
        private val FUZZY_MATCH_AFTER = 15.seconds
        private val MIN_PREVIOUS_SOURCE_WAIT = 3.seconds

        /** 视频地址可能有时效 */
        private val PRELOAD_EXPIRY = 20.minutes
    }
}

/**
 * 同时尝试各个 Web 数据源中的资源, 得到 [preferred] 中的, 或最先可以播放的.
 *
 * 有资源可以播放后, 再等待优先级更高的数据源 [HIGHER_TIER_WAIT], 使用其中优先级最高的. 优先级相同时使用最先完成的.
 *
 * 同一数据源的资源按偏好逐个尝试, 因此对每个网站最多同时发起一个请求.
 *
 * @param preferred 依次等待的数据源. 其中没有精确匹配的资源时, 也使用模糊匹配的
 * @param includeOthers 是否也尝试其他数据源, 只使用其中精确匹配的资源
 * @param timeout 从开始尝试其他数据源起, 等待它们的时间
 * @param sourceTiers 数据源的优先级, 只用于比较 [preferred] 以外的结果
 * @param preferredFirst 是否依次尝试 [preferred], 都没有结果后才开始尝试其他数据源. 为 `false` 时同时开始
 * @param prepare 准备播放资源, 无法播放时返回 `null`. 没有被选中的结果会关闭
 */
internal class MediaRace<T : AutoCloseable>(
    private val preferred: List<PreferredChannel>,
    private val includeOthers: Boolean,
    private val timeout: Duration,
    private val sourceTiers: MediaSelectorSourceTiers,
    private val preferredFirst: Boolean = false,
    private val prepare: suspend (Media, EpisodeInfo) -> T?,
) {
    sealed interface Result<out T> {
        class Won<T>(val candidate: MaybeExcludedMedia.Included, val playback: T) : Result<T>

        /** 没有可以播放的资源, 或已经超时 */
        data object NoneAvailable : Result<Nothing>

        /** 等待期间用户选择了资源 */
        data object Preempted : Result<Nothing>
    }

    suspend fun run(snapshots: Flow<MediaAutoSelectSnapshot>, selected: Flow<Media?>): Result<T> {
        val prepared = MutableStateFlow(emptyList<T>())
        var used: T? = null
        try {
            val result = race(snapshots, selected) { playback -> prepared.update { it + playback } }
            if (result is Result.Won) used = result.playback
            return result
        } finally {
            prepared.value.forEach { if (it !== used) it.close() }
        }
    }

    private suspend fun race(
        snapshots: Flow<MediaAutoSelectSnapshot>,
        selected: Flow<Media?>,
        onPrepared: (T) -> Unit,
    ): Result<T> = coroutineScope {
        val latest = MutableStateFlow<MediaAutoSelectSnapshot?>(null)
        val result = CompletableDeferred<Result<T>>()
        launch { snapshots.collect { latest.value = it } }
        launch {
            selected.first { it != null }
            result.complete(Result.Preempted)
        }
        launch {
            val start = if (preferredFirst) CoroutineStart.LAZY else CoroutineStart.DEFAULT
            val deadline = launch(start = start) { delay(timeout) }
            // 查询会话中的数据源是固定的
            val sourceIds = latest.filterNotNull().first().sources
                .filter { it.kind == MediaSourceKind.WEB }.map { it.mediaSourceId }
            val attempts = sourceIds.associateWith { CompletableDeferred<Result.Won<T>?>() }
                .filterKeys { id -> includeOthers || preferred.any { it.channel.mediaSourceId == id } }
            /** 已经结束的数据源, 按结束的顺序. 没有可以播放的资源时为 `null` */
            val finished = MutableStateFlow(emptyMap<String, Result.Won<T>?>())
            val jobs = attempts.mapValues { (sourceId, attempt) ->
                launch(start = start) {
                    val won = trySource(sourceId, latest.filterNotNull(), onPrepared)
                    finished.update { it + (sourceId to won) }
                    attempt.complete(won)
                }
            }

            val preferredResult = preferred.firstNotNullOfOrNull { source ->
                val sourceId = source.channel.mediaSourceId
                jobs[sourceId]?.start()
                attempts[sourceId]?.let { withTimeoutOrNull(source.wait) { it.await() } }
            }
            if (preferredResult != null) {
                result.complete(preferredResult)
                return@launch
            }
            jobs.values.forEach { it.start() }
            val higherTierDeadline = launch {
                finished.first { results -> results.values.any { it != null } }
                delay(HIGHER_TIER_WAIT)
            }
            val best = async { finished.first { it.isDecided(attempts.keys) } }
            select {
                best.onAwait {}
                higherTierDeadline.onJoin {}
                deadline.onJoin {}
            }
            val won = finished.value.values.filterNotNull().minByOrNull { it.tier }
            result.complete(won ?: Result.NoneAvailable)
        }
        result.await().also { coroutineContext.cancelChildren() }
    }

    /** 是否所有数据源都已经结束, 或剩余的数据源的优先级都不高于已有的结果 */
    private fun Map<String, Result.Won<T>?>.isDecided(sourceIds: Set<String>): Boolean {
        val pending = sourceIds - keys
        if (pending.isEmpty()) return true
        val best = values.filterNotNull().minOfOrNull { it.tier } ?: return false
        return pending.all { getHighestTier(it) >= best }
    }

    private val Result.Won<T>.tier: MediaSourceTier
        get() = candidate.result.let { sourceTiers.get(it.mediaSourceId, it.properties.alliance) }

    /** 数据源和其中各个线路的最高优先级, 数值越小优先级越高 */
    private fun getHighestTier(sourceId: String): MediaSourceTier =
        (sourceTiers.channelTiers[sourceId]?.values.orEmpty() + sourceTiers[sourceId]).min()

    private suspend fun trySource(
        sourceId: String,
        snapshots: Flow<MediaAutoSelectSnapshot>,
        onPrepared: (T) -> Unit,
    ): Result.Won<T>? {
        val channel = preferred.find { it.channel.mediaSourceId == sourceId }?.channel
        val tried = mutableSetOf<String>()
        while (true) {
            var next: MaybeExcludedMedia.Included? = null
            val current = snapshots.first { snapshot ->
                next = snapshot.findCandidate(sourceId, channel, tried)
                next != null || snapshot.isExhausted(sourceId)
            }
            val candidate = next ?: return null
            tried += candidate.result.mediaId
            // 有候选时条目信息已经加载. 不能使用查询会话中的剧集, 因为各集共用一个会话
            val episode = current.context.episodeInfo ?: return null
            prepare(candidate.result, episode)?.let {
                onPrepared(it)
                return Result.Won(candidate, it)
            }
        }
    }

    private fun MediaAutoSelectSnapshot.isExhausted(sourceId: String): Boolean {
        val source = sources.first { it.mediaSourceId == sourceId }
        // 有资源时, 需要条目信息才能判断是否匹配
        return source.state.isFinal && (source.results.isEmpty() || context.allFieldsLoaded())
    }

    private fun MediaAutoSelectSnapshot.findCandidate(
        sourceId: String,
        preferredChannel: SourceChannel?,
        tried: Set<String>,
    ): MaybeExcludedMedia.Included? {
        if (!context.allFieldsLoaded()) return null
        val all = candidates.filter {
            it.result.mediaSourceId == sourceId && it.result.kind == MediaSourceKind.WEB && it.result.mediaId !in tried
        }
        val matched = all.filter { it.metadata.subjectMatchKind == SubjectMatchKind.EXACT }.ifEmpty {
            // 查询结束前可能还会有精确匹配的资源
            if (preferredChannel != null && sources.first { it.mediaSourceId == sourceId }.state.isFinal) all else emptyList()
        }
        if (matched.isEmpty()) return null
        val sameChannel = matched.filter { it.result.properties.alliance == preferredChannel?.alliance }
        val eligible = sameChannel.ifEmpty { matched }
        val media = MediaSelectionDecider.findByPreference(
            eligible, preference.copy(alliance = ANY_FILTER, mediaSourceId = ANY_FILTER), availableAlliances, context, settings,
        )
        return eligible.find { it.result == media }
    }

    companion object {
        /** 得到第一个可以播放的资源后, 等待优先级更高的数据源的时间 */
        val HIGHER_TIER_WAIT = 1.seconds
    }
}
