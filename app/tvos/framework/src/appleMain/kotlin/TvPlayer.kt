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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.PlaybackEvent
import org.openani.mediamp.PlaybackException
import org.openani.mediamp.avkit.AVKitMediampPlayer
import org.openani.mediamp.errorOrNull
import org.openani.mediamp.playUri
import platform.AVFoundation.AVPlayer

enum class TvPlaybackStatus {
    IDLE, OPENING, BUFFERING, PLAYING, PAUSED, ENDED, ERROR, RELEASED
}

class TvPlaybackSnapshot(
    val status: TvPlaybackStatus,
    val positionMillis: Long,
    /** 未知时为 -1 */
    val durationMillis: Long,
    val errorMessage: String?,
)

/**
 * 供 Swift 使用的播放器. 将 mediamp 的 Flow 转为回调, 并提供 [avPlayer] 供界面显示画面.
 *
 * 所有方法都必须在主线程调用, 回调也都在主线程执行.
 *
 * @param onSnapshot 播放状态或进度变化时调用
 * @param onEvent 发生 [PlaybackEvent] 时调用, 参数为事件的描述
 */
class TvPlayer(
    onSnapshot: (TvPlaybackSnapshot) -> Unit,
    onEvent: (String) -> Unit,
) {
    private val player = AVKitMediampPlayer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val avPlayer: AVPlayer get() = player.impl

    internal val mediampPlayer: MediampPlayer get() = player

    init {
        scope.launch {
            combine(
                player.state,
                player.currentPositionMillis,
                player.mediaProperties,
            ) { state, position, properties ->
                TvPlaybackSnapshot(
                    status = when (state.mediaStatus) {
                        MediaStatus.Idle -> TvPlaybackStatus.IDLE
                        MediaStatus.Opening -> TvPlaybackStatus.OPENING
                        MediaStatus.Ready -> when {
                            !state.playWhenReady -> TvPlaybackStatus.PAUSED
                            state.isBuffering -> TvPlaybackStatus.BUFFERING
                            else -> TvPlaybackStatus.PLAYING
                        }

                        MediaStatus.Ended -> TvPlaybackStatus.ENDED
                        is MediaStatus.Error -> TvPlaybackStatus.ERROR
                        MediaStatus.Released -> TvPlaybackStatus.RELEASED
                    },
                    positionMillis = position,
                    durationMillis = properties?.durationMillis ?: -1L,
                    errorMessage = state.errorOrNull?.message,
                )
            }.collect { onSnapshot(it) }
        }
        scope.launch {
            player.events.collect { event ->
                onEvent(
                    when (event) {
                        is PlaybackEvent.MediaEnded -> "MediaEnded(${event.finalPositionMillis})"
                        is PlaybackEvent.ErrorOccurred -> "ErrorOccurred(${event.error.message})"
                        is PlaybackEvent.ExternalPlayWhenReadyChanged -> "ExternalPlayWhenReadyChanged(${event.value})"
                        is PlaybackEvent.SeekCompleted -> "SeekCompleted(${event.positionMillis})"
                    },
                )
            }
        }
    }

    /** 加载并播放 [uri], 替换当前媒体. 加载失败时状态变为 [TvPlaybackStatus.ERROR]. */
    fun open(uri: String) {
        scope.launch {
            try {
                player.playUri(uri)
            } catch (_: PlaybackException) {
                // 错误已经体现在 player.state 中
            }
        }
    }

    fun close() {
        player.close()
        scope.cancel()
    }
}
