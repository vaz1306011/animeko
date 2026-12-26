/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.utils.ktor

import kotlin.test.Test
import kotlin.test.assertEquals

class HttpsUpgradeTest {
    @Test
    fun `upgrades public domains and keeps the rest of the address`() {
        assertEquals("https://example.com", upgradeToHttps("http://example.com"))
        assertEquals("https://example.com/a", upgradeToHttps("HTTP://example.com:80/a"))
        assertEquals(
            "https://www.example.com/%E6%B5%B7/{a}?u=http://b.com:80/#c",
            upgradeToHttps("http://www.example.com/%E6%B5%B7/{a}?u=http://b.com:80/#c"),
        )
    }

    @Test
    fun `keeps local addresses and custom ports`() {
        for (url in listOf(
            "http://127.0.0.1:8080/video.mp4", "http://192.168.1.2/a", "http://[::1]/a", "http://localhost/a",
            "http://nas/a", "http://nas.local/a", "http://example.com:8096/a", "https://example.com/a", "file:///a.mp4",
        )) assertEquals(url, upgradeToHttps(url))
    }
}
