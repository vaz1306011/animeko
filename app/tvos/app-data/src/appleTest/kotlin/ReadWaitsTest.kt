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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ReadWaitsTest {
    private val waits = ReadWaits()

    @Test
    fun `one long wait is slow`() {
        waits.begin(1.seconds)
        assertFalse(waits.isSlow(2.5.seconds))
        assertTrue(waits.isSlow(2.8.seconds))
    }

    @Test
    fun `consecutive waits are added`() {
        waits.begin(1.seconds)
        waits.end(1.8.seconds)
        waits.begin(1.9.seconds)
        assertFalse(waits.isSlow(2.5.seconds))
        assertTrue(waits.isSlow(3.seconds))
    }

    @Test
    fun `simultaneous waits are counted once`() {
        waits.begin(1.seconds)
        waits.begin(1.seconds)
        waits.end(2.seconds)
        assertFalse(waits.isSlow(2.seconds))
        waits.end(2.2.seconds)
        assertFalse(waits.isSlow(2.2.seconds))
    }

    @Test
    fun `old waits are ignored`() {
        waits.begin(1.seconds)
        waits.end(2.4.seconds)
        waits.begin(4.seconds)
        waits.end(5.seconds)
        assertFalse(waits.isSlow(5.seconds))
    }
}
