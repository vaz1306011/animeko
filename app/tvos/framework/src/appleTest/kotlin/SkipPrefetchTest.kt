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

class SkipPrefetchTest {
    private val segments = listOf(TvSkipSegment(60_000, 145_000, isEnding = false))

    @Test
    fun `prefetches the content after the segment`() {
        assertNull(findSkipPrefetch(segments, 29_000))
        val request = assertNotNull(findSkipPrefetch(segments, 31_000))
        assertEquals(145_000, request.range.startMillis)
        assertEquals(175_000, request.range.endMillis)
        assertEquals(60_000, request.requireBufferedUntilMillis)
        assertNotNull(findSkipPrefetch(segments, 100_000))
        assertNull(findSkipPrefetch(segments, 145_000))
    }
}
