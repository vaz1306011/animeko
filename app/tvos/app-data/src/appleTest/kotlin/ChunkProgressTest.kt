/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ChunkProgressTest {
    @Test
    fun `downloads from origin to end and then the beginning`() {
        var progress = ChunkProgress(origin = 60)
        assertEquals(60..<100, progress.nextPart(100))
        progress = progress.advance(60, 10)
        assertEquals(70..<100, progress.nextPart(100))
        progress = progress.advance(70, 30)
        assertEquals(0..<60, progress.nextPart(100))
        progress = progress.advance(0, 60)
        assertNull(progress.nextPart(100))
    }

    @Test
    fun `reads only downloaded parts`() {
        var progress = ChunkProgress(origin = 60).advance(60, 10)
        assertEquals(70, progress.availableEnd(60))
        assertEquals(0, progress.availableEnd(20))
        progress = progress.advance(70, 30).advance(0, 40)
        assertEquals(40, progress.availableEnd(20))
        assertEquals(40, progress.availableEnd(50))
        assertEquals(100, progress.availableEnd(60))
    }

    @Test
    fun `reads across origin after everything is downloaded`() {
        val progress = ChunkProgress(origin = 60).advance(60, 40).advance(0, 60)
        assertEquals(100, progress.availableEnd(20))
    }

    @Test
    fun `downloads sequentially when origin is the beginning`() {
        val progress = ChunkProgress(origin = 0).advance(0, 30)
        assertEquals(30..<100, progress.nextPart(100))
        assertEquals(30, progress.availableEnd(0))
        assertNull(progress.advance(30, 70).nextPart(100))
    }

    @Test
    fun `keeps progress when a slower connection writes the same part`() {
        val progress = ChunkProgress(origin = 60).advance(60, 30).advance(60, 10)
        assertEquals(90, progress.availableEnd(60))
    }
}
