/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.resolver

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SitePlayersTest {
    private suspend fun videoUrls(html: String, responses: Map<String, String> = emptyMap()): List<String>? =
        SitePlayer.videoUrls(html) { responses[it] }?.toList()

    @Test
    fun `ignores other sites`() = runTest {
        assertNull(videoUrls("""<script>var player_aaaa={"url":"https://example.com/a.m3u8","encrypt":0}</script>"""))
    }

    @Test
    fun `reads all lines of senfun`() = runTest {
        val html = """<script>$.ajax({ url:"/_senfun_plays/1/ep1" })</script>"""
        assertEquals(
            listOf("https://a.com/1.m3u8", "https://b.com/1.m3u8"),
            videoUrls(
                html,
                mapOf("/_senfun_plays/1/ep1" to """{"video_plays":[{"play_data":"https://a.com/1.m3u8"},{},{"play_data":"https://b.com/1.m3u8"}]}"""),
            ),
        )
        assertEquals(emptyList(), videoUrls(html))
        assertEquals(emptyList(), videoUrls(html, mapOf("/_senfun_plays/1/ep1" to "<html>")))
    }

    @Test
    fun `requests lines of dilidili by id`() = runTest {
        assertEquals(
            listOf("https://a.com/3.m3u8"),
            videoUrls(
                """<button play_id="1"><button play_id="2"><button play_id="3"><script>$.get('/_get_play?id='+id)</script>""",
                mapOf(
                    "/_get_play?id=1" to """{"error":{"message":"a"}}""",
                    "/_get_play?id=2" to """{"result":{"play_cfg":"mp4s","play_data":["https://a.com/2.mp4"]}}""",
                    "/_get_play?id=3" to """{"result":{"play_cfg":"m3u8","play_data":"https://a.com/3.m3u8"}}""",
                ),
            ),
        )
    }

    @Test
    fun `opens player page of mute`() = runTest {
        assertEquals(
            listOf("https://a.com/1.mp4?a=1"),
            videoUrls(
                """<script>var player_aaaa={"encrypt":3,"vod_data":{"vod_name":"a"},"url":"mute-abc","url_next":"mute-def","from":"m2","id":"8"}</script>""",
                mapOf(
                    "/addons/dp/player/dp.php?key=0&from=m2&id=8&api=&url=mute-abc&jump=" to
                            """<script>var config = { "api": "/a", "url": "https:\/\/a.com\/1.mp4?a=1" }</script>""",
                ),
            ),
        )
    }

    @Test
    fun `requests video of mifun with sign`() = runTest {
        val html = """<script>var player_aaaa={"url":"video__1","from":"a"}</script>
            <script>$('#f').attr('src','https://p.com/player/?url='+player_aaaa.url);</script>"""

        fun responses(code: Int) = mapOf(
            "https://p.com/player/?url=video__1" to """<script>const Url = "video__1"; const Sign = "s1";</script>""",
            "https://p.com/player/api.php?url=video__1&sign=s1" to """{"code":$code,"url":"https://a.com/1.mp4"}""",
        )
        assertEquals(listOf("https://a.com/1.mp4"), videoUrls(html, responses(200)))
        assertEquals(emptyList(), videoUrls(html, responses(404)))
    }
}
