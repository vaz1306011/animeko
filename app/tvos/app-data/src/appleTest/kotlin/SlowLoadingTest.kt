/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.player.extension

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.PlayerState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class SlowLoadingTest {
    private val player = MutableStateFlow(state(MediaStatus.Opening))
    private var count = 0

    private fun state(status: MediaStatus, isBuffering: Boolean = false) =
        PlayerState(mediaStatus = status, playWhenReady = true, isBuffering = isBuffering)

    private fun TestScope.start() {
        backgroundScope.launch { repeatUntilPlaying(player) { count++ } }
        runCurrent()
    }

    private fun TestScope.advance(seconds: Int) {
        advanceTimeBy(seconds.seconds)
        runCurrent()
    }

    @Test
    fun `repeats while the video cannot start`() = runTest {
        start()
        advance(SLOW_LOADING_SECONDS - 1)
        assertEquals(0, count)
        player.value = state(MediaStatus.Ready, isBuffering = true)
        advance(1)
        assertEquals(1, count)
        advance(SLOW_LOADING_SECONDS)
        assertEquals(2, count)
    }

    @Test
    fun `buffering after playback started is ignored`() = runTest {
        start()
        player.value = state(MediaStatus.Ready)
        advance(2)
        player.value = state(MediaStatus.Ready, isBuffering = true)
        advance(60)
        assertEquals(0, count)
    }

    @Test
    fun `playing briefly before buffering is still loading`() = runTest {
        start()
        player.value = state(MediaStatus.Ready)
        advanceTimeBy(100.milliseconds)
        player.value = state(MediaStatus.Ready, isBuffering = true)
        advance(SLOW_LOADING_SECONDS)
        assertEquals(1, count)
    }
}
