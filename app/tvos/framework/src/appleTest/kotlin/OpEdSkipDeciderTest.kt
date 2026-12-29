/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class OpEdSkipDeciderTest {
    private val opening = TvSkipSegment(60_000, 145_000, isEnding = false)
    private val decider = OpEdSkipDecider()

    private fun update(position: Long, isPlaying: Boolean = true, isAutomatic: Boolean = true) =
        decider.update(listOf(opening), position, isPlaying, isAutomatic)

    @Test
    fun `prompts before the segment and then skips once`() {
        assertNull(update(54_000).state)
        assertEquals(TvSkipState(opening, isUpcoming = true, isPrompted = true), update(56_000).state)
        assertNull(update(59_900).skipTo)
        assertEquals(145_000, update(60_300).skipTo)
        // 跳转完成前可能仍是之前的进度
        assertNull(update(60_400).skipTo)
        assertNull(update(145_000).state)
        assertNull(update(56_000).state)
        assertEquals(TvSkipState(opening, isUpcoming = false, isPrompted = false), update(61_000).state)
    }

    @Test
    fun `does not skip after canceled`() {
        update(56_000)
        decider.cancel()
        assertNull(update(57_000).state)
        val inside = update(60_100)
        assertNull(inside.skipTo)
        assertEquals(TvSkipState(opening, isUpcoming = false, isPrompted = false), inside.state)
    }

    @Test
    fun `does not skip when seeking into the segment`() {
        update(56_000)
        val inside = update(70_000)
        assertNull(inside.skipTo)
        assertEquals(TvSkipState(opening, isUpcoming = false, isPrompted = true), inside.state)
    }

    @Test
    fun `only prompts inside the segment when not automatic`() {
        assertNull(update(56_000, isAutomatic = false).state)
        val inside = update(60_100, isAutomatic = false)
        assertNull(inside.skipTo)
        assertEquals(TvSkipState(opening, isUpcoming = false, isPrompted = true), inside.state)
    }

    @Test
    fun `does not skip while paused`() {
        assertNull(update(56_000, isPlaying = false).state)
        assertNull(update(60_100, isPlaying = false).skipTo)
    }

    @Test
    fun `prefetches the content after the segment`() {
        assertNull(update(29_000).prefetch)
        val request = assertNotNull(update(31_000).prefetch)
        assertEquals(145_000, request.range.startMillis)
        assertEquals(60_000, request.requireBufferedUntilMillis)
        update(56_000)
        decider.cancel()
        assertNull(update(57_000).prefetch)
    }
}
