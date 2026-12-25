/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.resolver

import kotlin.test.Test
import kotlin.test.assertEquals

class PageSourceMediaResolverTest {
    private fun page(url: String, encrypt: Int) =
        """<script>var player_aaaa={"url":"$url","encrypt":$encrypt}</script><iframe src="https://example.com/player"></iframe>"""

    @Test
    fun `decodes url encoded address`() {
        assertEquals(
            listOf("https://example.com/第1集.m3u8", "https://example.com/player"),
            extractCandidateUrls(page("https%3A%2F%2Fexample.com%2F%E7%AC%AC1%E9%9B%86.m3u8", 1)).toList(),
        )
    }

    @Test
    fun `decodes javascript escape`() {
        assertEquals(
            listOf("https://example.com/第1集.m3u8", "https://example.com/player"),
            extractCandidateUrls(page("https%3A//example.com/%u7B2C1%u96C6.m3u8", 1)).toList(),
        )
    }

    @Test
    fun `uses other links when the address cannot be decoded`() {
        for (url in listOf("https%3A//example.com/%zz.m3u8", "https%3A//example.com/%u7B.m3u8", "https%3A//example.com/%")) {
            assertEquals(listOf("https://example.com/player"), extractCandidateUrls(page(url, 1)).toList())
        }
        assertEquals(listOf("https://example.com/player"), extractCandidateUrls(page("!!!", 2)).toList())
    }
}
