/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 通知界面播放器读取视频时等待过久.
 *
 * 系统播放界面读取一个预览画面超过 2 秒时, 会在这次播放中关闭拖动进度条时的预览, 并且不通知 App.
 * 因此由提供视频的本机服务判断是否可能发生.
 */
class SlowReadMonitor {
    private val _slowReads = MutableSharedFlow<SlowRead>(
        extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val slowReads: SharedFlow<SlowRead> = _slowReads.asSharedFlow()

    internal fun report(read: SlowRead) {
        _slowReads.tryEmit(read)
    }
}

/** @param isOpeningPreviewPending 播放器是否还没有读完打开视频时需要的预览画面, 见 [ParallelRangeCache] */
class SlowRead(val isOpeningPreviewPending: Boolean)

/** 统计最近 [WINDOW] 内有读取在等待的总时间. 同时等待的多个读取只计算一次. 时间由调用方提供. */
internal class ReadWaits {
    private var waiting = 0
    private var startedAt = Duration.ZERO
    private val ended = ArrayDeque<ClosedRange<Duration>>()

    fun begin(now: Duration) {
        if (waiting++ == 0) startedAt = now
    }

    fun end(now: Duration) {
        if (--waiting == 0) ended.addLast(startedAt..now)
        while (ended.isNotEmpty() && ended.first().endInclusive <= now - WINDOW) ended.removeFirst()
    }

    /** 预览画面是否可能超时 */
    fun isSlow(now: Duration): Boolean {
        val current = if (waiting > 0) startedAt..now else null
        val total = (ended + listOfNotNull(current)).fold(Duration.ZERO) { sum, wait ->
            sum + (wait.endInclusive - maxOf(wait.start, now - WINDOW)).coerceAtLeast(Duration.ZERO)
        }
        return total >= SLOW_WAIT
    }

    companion object {
        /** 系统读取一个预览画面的时间限制 */
        val WINDOW = 2.seconds

        /** 略短于系统的限制, 因为其中还包括解码的时间 */
        val SLOW_WAIT = 1.8.seconds
    }
}
