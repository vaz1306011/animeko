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

class HlsStartPositionTest {
    private val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nhttps://example.com/a.m3u8\n"

    @Test
    fun `start position is written after the header`() {
        assertEquals(
            "#EXTM3U\n#EXT-X-START:TIME-OFFSET=103.001\n#EXT-X-STREAM-INF:BANDWIDTH=1\nhttps://example.com/a.m3u8\n",
            master.withStartPosition(103_001),
        )
    }

    @Test
    fun `existing start position is replaced`() {
        val existing = master.replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-START:TIME-OFFSET=-10\n")
        assertEquals(master.withStartPosition(5_000), existing.withStartPosition(5_000))
    }

    @Test
    fun `playlist is unchanged when playing from the beginning`() {
        assertEquals(master, master.withStartPosition(0))
    }
}
