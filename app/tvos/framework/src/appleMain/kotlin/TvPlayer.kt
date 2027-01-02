/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.avkit.AVKitMediampPlayer
import org.openani.mediamp.errorOrNull
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.currentTime
import platform.AVFoundation.rate
import platform.CoreMedia.CMTimeGetSeconds
import kotlin.time.Duration.Companion.milliseconds

enum class TvPlaybackStatus {
    IDLE, OPENING, BUFFERING, PLAYING, PAUSED, ENDED, ERROR, RELEASED
}

/**
 * 供 Swift 使用的播放器. 将 mediamp 的 Flow 转为回调, 并提供 [avPlayer] 供界面显示画面.
 *
 * 所有方法都必须在主线程调用, 回调也都在主线程执行.
 *
 * @param onStatus 播放状态变化时调用, 参数为状态和错误信息
 */
class TvPlayer(
    onStatus: (TvPlaybackStatus, String?) -> Unit,
) {
    private val player = AVKitMediampPlayer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val avPlayer: AVPlayer get() = player.impl

    internal val mediampPlayer: MediampPlayer get() = player

    init {
        scope.launch {
            player.state.collect { state ->
                val status = when (state.mediaStatus) {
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
                }
                onStatus(status, state.errorOrNull?.message)
            }
        }
        scope.launch {
            player.state.map { it.mediaStatus == MediaStatus.Ended }.distinctUntilChanged().collectLatest { isEnded ->
                if (isEnded) resumeWhenPlayedExternally()
            }
        }
    }

    /**
     * 系统播放界面和 iPhone 的遥控器直接操作 [avPlayer]. 播放结束后, mediamp 忽略 [avPlayer] 的变化,
     * 因此从结尾跳转回去继续播放时, 需要让 mediamp 也恢复播放. 否则弹幕会静止, 播放进度也不更新.
     */
    @OptIn(ExperimentalForeignApi::class)
    private suspend fun resumeWhenPlayedExternally() {
        while (true) {
            delay(200.milliseconds)
            if (avPlayer.rate == 0f) continue
            val position = CMTimeGetSeconds(avPlayer.currentTime())
            val duration = player.mediaProperties.value?.durationMillis ?: continue
            // 刚结束时可能还没有停止
            if (position.isNaN() || position * 1000 >= duration - 1000) continue
            player.seekTo((position * 1000).toLong())
            player.play()
            return
        }
    }

    /** 写入 App 的日志文件, 可以从 Apple TV 下载. 系统日志不能从设备上读取 */
    fun log(message: String) = logger.info { message }

    fun close() {
        player.close()
        scope.cancel()
    }

    private companion object {
        private val logger = logger<TvPlayer>()
    }
}
