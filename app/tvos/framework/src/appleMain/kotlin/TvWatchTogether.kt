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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.data.network.WatchTogetherJoinException
import me.him188.ani.app.data.network.WatchTogetherJoinFailure
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.data.repository.user.UserRepository
import me.him188.ani.app.domain.session.SessionState
import me.him188.ani.app.domain.session.SessionStateProvider
import me.him188.ani.app.domain.watchtogether.RoomSession
import me.him188.ani.app.domain.watchtogether.SyncAction
import me.him188.ani.app.domain.watchtogether.WatchTogetherConnectionState
import me.him188.ani.app.domain.watchtogether.WatchTogetherEffect
import me.him188.ani.app.domain.watchtogether.WatchTogetherManager
import me.him188.ani.app.domain.watchtogether.WatchTogetherRoomEndReason
import me.him188.ani.app.domain.watchtogether.WatchTogetherState
import me.him188.ani.app.domain.watchtogether.positionAt
import me.him188.ani.client.models.AniWatchTogetherMember
import me.him188.ani.client.models.AniWatchTogetherMemberState
import me.him188.ani.client.models.AniWatchTogetherWatchingInfo
import me.him188.ani.utils.coroutines.childScope
import kotlin.time.Duration.Companion.seconds

enum class TvTogetherPlaybackStatus { LOADING, BUFFERING, PAUSED, PLAYING }

/** 房主正在播放的剧集 */
class TvTogetherPlayback(
    val subjectName: String,
    /** 例如 `第 03 话 · 剧集名称` */
    val episodeTitle: String,
    val status: TvTogetherPlaybackStatus,
    val positionMillis: Long,
    /** 还没有加载完成时为 0 */
    val durationMillis: Long,
)

class TvTogetherMember(
    val userId: String,
    val name: String,
    val avatarUrl: String?,
    val isHost: Boolean,
    val isSelf: Boolean,
    val isDisconnected: Boolean,
    /** 例如 `观看中 · 第 03 话 剧集名称` */
    val status: String,
)

class TvTogetherRoom(
    val name: String,
    /** 不能实时同步时的说明, 正常时为 `null` */
    val connectionMessage: String?,
    /** 自己是否为房主 */
    val isHost: Boolean,
    /** 自己不是房主时, 是否跟随房主播放 */
    val isFollowing: Boolean,
    val playback: TvTogetherPlayback?,
    val members: List<TvTogetherMember>,
)

class TvTogetherState(
    val requiresLogin: Boolean,
    val isJoining: Boolean,
    /** 没有加入房间时为 `null` */
    val room: TvTogetherRoom?,
    /** 上次加入的房间的名称 */
    val lastRoomName: String,
    /** 没有加入房间, 或离开房间的原因 */
    val error: String?,
)

/**
 * 一起看: 加入房间, 与其他成员同步播放. 由上游的 [WatchTogetherManager] 实现, 播放由 [TvEpisodePlayback] 同步.
 *
 * 同一时间只能有一个, 否则会错过 [onNavigate]. 必须在主线程使用, 回调也在主线程执行. 不再使用时必须 [close], 不会离开房间.
 *
 * @param onState 在房间中时每秒调用
 * @param onNavigate 跟随房主打开剧集时调用, 参数为条目 ID 和剧集 ID. 可能正在播放其他条目
 */
class TvWatchTogether(
    application: TvApplication,
    onState: (TvTogetherState) -> Unit,
    onNavigate: (Int, Int) -> Unit,
) {
    private val koin = application.koin
    private val manager = koin.get<WatchTogetherManager>()
    private val settings = koin.get<SettingsRepository>().watchTogetherSettings
    private val applicationScope = application.scope
    private val scope: CoroutineScope = application.scope.childScope()
    private val error = MutableStateFlow<String?>(null)
    private var joinJob: Job? = null

    init {
        scope.launch(Dispatchers.Main) {
            @OptIn(ExperimentalCoroutinesApi::class)
            val room = manager.state.flatMapLatest { state ->
                if (state is WatchTogetherState.InRoom) observeRoom(state.session) else flowOf(null)
            }
            combine(
                koin.get<SessionStateProvider>().stateFlow.map { it !is SessionState.Valid },
                manager.state.map { it is WatchTogetherState.Joining },
                room,
                settings.flow.map { it.lastRoomName },
                error,
                ::TvTogetherState,
            ).collect { onState(it) }
        }
        scope.launch(Dispatchers.Main) {
            manager.effects.collect { effect ->
                when (effect) {
                    is WatchTogetherEffect.Navigate -> when (val action = effect.action) {
                        is SyncAction.PushEpisode -> onNavigate(action.subjectId, action.episodeId)
                        is SyncAction.PopThenPushEpisode -> onNavigate(action.subjectId, action.episodeId)
                        // 由 WatchTogetherPlayerExtension 处理
                        is SyncAction.SwitchEpisodeInPlace, is SyncAction.SeekOnly -> {}
                    }

                    is WatchTogetherEffect.RoomEnded -> error.value = when (effect.reason) {
                        WatchTogetherRoomEndReason.ROOM_CLOSED -> "房主已解散房间"
                        WatchTogetherRoomEndReason.SESSION_REPLACED -> "此房间已在另一台设备上打开"
                    }

                    WatchTogetherEffect.RejoinFailed -> error.value = "无法恢复上次的一起看房间"
                    WatchTogetherEffect.Rejoined -> error.value = null
                    is WatchTogetherEffect.ResyncedWithHost -> {}
                }
            }
        }
    }

    /** 加入房间. 房间不存在时创建, 自己成为房主. */
    fun join(roomName: String, password: String) {
        if (joinJob?.isActive == true) return
        error.value = null
        joinJob = scope.launch(Dispatchers.Main) {
            try {
                val result = withTimeoutOrNull(30.seconds) {
                    settings.update { copy(enabled = true) }
                    manager.state.first { it !is WatchTogetherState.Disabled }
                    manager.join(roomName, password)
                }
                if (result == null) {
                    error.value = "加入超时，请稍后再试"
                } else {
                    result.onFailure {
                        if (it is CancellationException) throw it
                        error.value = joinErrorMessage((it as? WatchTogetherJoinException)?.failure)
                    }
                }
            } finally {
                // 取消后 manager 会停留在 Joining
                if (manager.state.value is WatchTogetherState.Joining) {
                    withContext(NonCancellable) { withTimeoutOrNull(5.seconds) { manager.leave() } }
                }
            }
        }
    }

    /** 取消正在进行的加入. 启动 App 后自动恢复上次的房间时也可以取消. */
    fun cancelJoin() {
        val job = joinJob
        if (job?.isActive == true) job.cancel() else leave()
    }

    /** 离开房间. 自己是房主时解散房间. */
    fun leave() {
        error.value = null
        // 立即关闭界面时也需要离开
        applicationScope.launch(Dispatchers.Default) { manager.leave() }
    }

    fun setFollowing(following: Boolean) {
        applicationScope.launch(Dispatchers.Default) { manager.setFollowing(following) }
    }

    /** 不在前台时停止接收房间的变化. */
    fun setForeground(foreground: Boolean) = manager.setAppForeground(foreground)

    fun close() = scope.cancel()

    private fun observeRoom(session: RoomSession): Flow<TvTogetherRoom> = combine(
        session.snapshot,
        session.connection,
        session.following,
        koin.get<UserRepository>().selfInfoFlow.map { it?.id?.toString() }.onStart { emit(null) },
        // 更新播放进度
        flow {
            while (true) {
                emit(Unit)
                delay(1.seconds)
            }
        },
    ) { snapshot, connection, following, selfUserId, _ ->
        val now = session.serverClock.now()
        TvTogetherRoom(
            name = session.roomName,
            connectionMessage = when (connection) {
                WatchTogetherConnectionState.ConnectedSse -> null
                WatchTogetherConnectionState.Reconnecting -> "正在重连…"
                WatchTogetherConnectionState.DegradedPolling -> "已通过轮询连接"
            },
            isHost = session.isHost,
            isFollowing = following,
            playback = snapshot.playback?.info?.toTogetherPlayback(now),
            members = snapshot.members.sortedByDescending { it.isHost }.map { it.toTogetherMember(now, selfUserId) },
        )
    }
}

internal fun AniWatchTogetherWatchingInfo.toTogetherPlayback(nowMillis: Long) = TvTogetherPlayback(
    subjectName = subjectName,
    episodeTitle = "第 $episodeSort 话" + if (episodeName.isBlank()) "" else " · $episodeName",
    status = when {
        loading -> TvTogetherPlaybackStatus.LOADING
        buffering -> TvTogetherPlaybackStatus.BUFFERING
        paused -> TvTogetherPlaybackStatus.PAUSED
        else -> TvTogetherPlaybackStatus.PLAYING
    },
    positionMillis = positionAt(nowMillis),
    durationMillis = durationMillis,
)

internal fun AniWatchTogetherMember.toTogetherMember(nowMillis: Long, selfUserId: String?): TvTogetherMember {
    val watching = watching
    return TvTogetherMember(
        userId = userId,
        name = nickname,
        avatarUrl = avatarUrl,
        isHost = isHost,
        isSelf = userId == selfUserId,
        isDisconnected = state == AniWatchTogetherMemberState.DISCONNECTED,
        status = when (state) {
            AniWatchTogetherMemberState.DISCONNECTED ->
                "已掉线 · ${((nowMillis - lastSeenAt) / 60_000).coerceAtLeast(0)} 分钟前"

            AniWatchTogetherMemberState.WATCHING ->
                if (watching == null) "观看中" else "观看中 · 第 ${watching.episodeSort} 话 ${watching.episodeName}".trimEnd()

            AniWatchTogetherMemberState.IDLE -> "空闲"
        } + if (isHost || following) "" else " · 自由观看",
    )
}

private fun joinErrorMessage(failure: WatchTogetherJoinFailure?): String = when (failure) {
    WatchTogetherJoinFailure.WRONG_PASSWORD -> "房间密码错误"
    WatchTogetherJoinFailure.ROOM_FULL -> "房间人数已满"
    WatchTogetherJoinFailure.ROOM_CLOSED -> "房间已经关闭"
    WatchTogetherJoinFailure.INVALID_NAME -> "房间名需为 1 至 32 个字符"
    WatchTogetherJoinFailure.INVALID_PASSWORD -> "密码需为 1 至 64 个字符"
    WatchTogetherJoinFailure.RATE_LIMITED -> "尝试次数过多，请稍后再试"
    WatchTogetherJoinFailure.TEMPORARY, null -> "服务暂时不可用，请稍后再试"
}
