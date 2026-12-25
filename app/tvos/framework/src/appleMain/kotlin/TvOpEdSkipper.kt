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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import me.him188.ani.app.data.network.AutoSkipRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** 一段可以跳过的片头或片尾 */
data class TvSkipSegment(
    val startMillis: Long,
    /** 不超过视频长度 */
    val endMillis: Long,
    /** 是片尾而不是片头 */
    val isEnding: Boolean,
)

/**
 * 在播放进度位于片头或片尾时通知界面, 由用户决定是否 [skip]. 不再使用时必须 [close].
 *
 * 片头和片尾的位置来自服务器的规则, 长度与上游相同. 设置中关闭时不会通知.
 * 必须在主线程使用, 回调也在主线程执行.
 *
 * @param onSegment 进入片头或片尾时调用, 离开时参数为 `null`
 */
class TvOpEdSkipper(
    application: TvApplication,
    private val player: TvPlayer,
    episodeId: Int,
    onSegment: (TvSkipSegment?) -> Unit,
) {
    private val settings = application.koin.get<SettingsRepository>()
    private val repository = application.koin.get<AutoSkipRepository>()
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            @OptIn(ExperimentalCoroutinesApi::class)
            settings.videoScaffoldConfig.flow.map { it.autoSkipOpEd }.distinctUntilChanged()
                .flatMapLatest { enabled -> if (enabled) currentSegment(episodeId) else flowOf(null) }
                .distinctUntilChanged()
                .collect { onSegment(it) }
        }
    }

    private fun currentSegment(episodeId: Int): Flow<TvSkipSegment?> {
        val segments = combine(
            repository.rulesFlow(episodeId).catch {
                logger.warn(it) { "Failed to fetch OP/ED rules, episodeId=$episodeId" }
                emit(emptyList())
            },
            player.mediampPlayer.mediaProperties.mapNotNull { it?.durationMillis?.milliseconds },
            settings.videoScaffoldConfig.flow.map { it.opEdSkipDuration }.distinctUntilChanged(),
        ) { startTimes, videoLength, skipDuration -> createSkipSegments(startTimes, videoLength, skipDuration) }
        return combine(segments, player.mediampPlayer.currentPositionMillis) { list, position ->
            list.firstOrNull { position in it.startMillis..<it.endMillis }
        }
    }

    /** 跳到 [segment] 的结尾 */
    fun skip(segment: TvSkipSegment) = player.mediampPlayer.seekTo(segment.endMillis)

    fun close() = scope.cancel()

    private companion object {
        private val logger = logger<TvOpEdSkipper>()
    }
}

/**
 * 规则由用户跳过时的位置得出. 刚开始播放就跳过时会得到接近 0 的位置, 与片头无关.
 * 片头确实在开头时, 用户看到后才会跳过, 位置通常超过 1 秒.
 */
private const val MIN_START_MILLIS = 1000L

private fun createSkipSegments(
    startTimes: List<Long>,
    videoLength: Duration,
    skipDuration: Duration,
): List<TvSkipSegment> {
    val length = when {
        videoLength > 20.minutes -> skipDuration
        videoLength > 10.minutes -> 55.seconds
        else -> return emptyList()
    }
    return startTimes.filter { it >= MIN_START_MILLIS }.map { start ->
        TvSkipSegment(
            startMillis = start,
            endMillis = (start + length.inWholeMilliseconds).coerceAtMost(videoLength.inWholeMilliseconds),
            isEnding = start > videoLength.inWholeMilliseconds / 2,
        )
    }
}
