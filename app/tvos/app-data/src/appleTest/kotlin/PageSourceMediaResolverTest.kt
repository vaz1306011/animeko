/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.resolver

import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import me.him188.ani.app.domain.foundation.AniInstallIdFeature
import me.him188.ani.app.domain.foundation.ConvertSendCountExceedExceptionFeature
import me.him188.ani.app.domain.foundation.DefaultHttpClientProvider
import me.him188.ani.app.domain.foundation.DistributionChannelFeature
import me.him188.ani.app.domain.foundation.ScopedHttpClientFeatureHandler
import me.him188.ani.app.domain.foundation.ScopedHttpClientFeatureKey
import me.him188.ani.app.domain.foundation.ServerListFeature
import me.him188.ani.app.domain.foundation.SseFeature
import me.him188.ani.app.domain.foundation.UseAniTokenFeature
import me.him188.ani.app.domain.foundation.UserAgentFeatureHandler
import me.him188.ani.app.domain.foundation.VersionExpiryFeature
import me.him188.ani.app.domain.foundation.WebSourceIdentityFeatureHandler
import me.him188.ani.app.domain.media.hls.HlsProxyRequest
import me.him188.ani.app.domain.media.hls.PlatformHlsProxyServerFactory
import me.him188.ani.app.domain.settings.NoProxyProvider
import me.him188.ani.datasources.api.DefaultMedia
import me.him188.ani.datasources.api.EpisodeSort
import me.him188.ani.datasources.api.MediaProperties
import me.him188.ani.datasources.api.matcher.MediaSourceWebVideoMatcherLoader
import me.him188.ani.datasources.api.matcher.WebVideo
import me.him188.ani.datasources.api.matcher.WebVideoMatcher
import me.him188.ani.datasources.api.matcher.WebVideoMatcherContext
import me.him188.ani.datasources.api.matcher.WebVideoMatcherProvider
import me.him188.ani.datasources.api.matcher.WebViewConfig
import me.him188.ani.datasources.api.paging.SizedSource
import me.him188.ani.datasources.api.source.ConnectionStatus
import me.him188.ani.datasources.api.source.MediaFetchRequest
import me.him188.ani.datasources.api.source.MediaMatch
import me.him188.ani.datasources.api.source.MediaSource
import me.him188.ani.datasources.api.source.MediaSourceInfo
import me.him188.ani.datasources.api.source.MediaSourceKind
import me.him188.ani.datasources.api.source.MediaSourceLocation
import me.him188.ani.datasources.api.topic.EpisodeRange
import me.him188.ani.datasources.api.topic.FileSize
import me.him188.ani.datasources.api.topic.ResourceLocation
import me.him188.ani.utils.coroutines.childScope
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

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

    @Test
    fun `sends only the configured user agent`() = runTest {
        val userAgents = mutableListOf<String?>()
        withServer({ request ->
            userAgents += request.header("User-Agent")
            """<video src="/video.m3u8">"""
        }) { port ->
            assertEquals("http://127.0.0.1:$port/video.m3u8", resolve("http://127.0.0.1:$port/play", userAgent = "Custom/1.0"))
            assertEquals("http://127.0.0.1:$port/video.m3u8", resolve("http://127.0.0.1:$port/play", userAgent = null))
        }
        assertEquals("Custom/1.0", userAgents[0])
        assertContains(userAgents[1].orEmpty(), "Mozilla/5.0")
    }

    @Test
    fun `does not accept json when requesting pages`() = runTest {
        val accepts = mutableListOf<String?>()
        withServer({ request ->
            accepts += request.header("Accept")
            """<video src="/video.m3u8">"""
        }) { port -> resolve("http://127.0.0.1:$port/play", userAgent = null) }
        val accept = accepts.single().orEmpty()
        assertContains(accept, "text/html")
        assertFalse("json" in accept, accept)
    }

    @Test
    fun `skips unavailable lines`() = runTest {
        withServer({ request ->
            when (request.path) {
                "/play" -> """<script>$.ajax({ url:"/_senfun_plays/1/ep1" })</script>"""
                "/_senfun_plays/1/ep1" ->
                    """{"video_plays":[{"play_data":"http://127.0.0.1:1/a.m3u8"},{"play_data":"http://${request.header("Host")}/b.m3u8"}]}"""

                else -> "#EXTM3U"
            }
        }) { port ->
            assertEquals("http://127.0.0.1:$port/b.m3u8", resolve("http://127.0.0.1:$port/play", userAgent = null))
        }
    }

    @Test
    fun `tries the next nested page when one cannot be loaded`() = runTest {
        withServer({ request ->
            when (request.path) {
                // 端口 1 拒绝连接
                "/play" -> """<iframe src="http://127.0.0.1:1/player"></iframe><iframe src="/player"></iframe>"""
                else -> """<video src="/video.m3u8">"""
            }
        }) { port ->
            assertEquals("http://127.0.0.1:$port/video.m3u8", resolve("http://127.0.0.1:$port/play", userAgent = null))
        }
    }

    @Test
    fun `reports network error when no nested page can be loaded`() = runTest {
        withServer({ """<iframe src="http://127.0.0.1:1/player"></iframe>""" }) { port ->
            val exception = assertFailsWith<MediaResolutionException> {
                resolve("http://127.0.0.1:$port/play", userAgent = null)
            }
            assertEquals(ResolutionFailures.NETWORK_ERROR, exception.reason)
        }
    }

    private fun HlsProxyRequest.header(name: String) =
        headers.entries.find { it.key.equals(name, ignoreCase = true) }?.value

    private suspend fun withServer(respond: (HlsProxyRequest) -> String, block: suspend (port: Int) -> Unit) {
        PlatformHlsProxyServerFactory.create().use { server ->
            server.start { request, sink ->
                val body = respond(request).encodeToByteArray()
                val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                sink.write(header.encodeToByteArray() + body)
            }
            block(server.port)
        }
    }

    /** @return 视频地址 */
    private suspend fun resolve(pageUrl: String, userAgent: String?): String = coroutineScope {
        val clientScope = childScope()
        try {
            PageSourceMediaResolver(
                MediaSourceWebVideoMatcherLoader(flowOf(listOf(TestSource(userAgent)))),
                DefaultHttpClientProvider(NoProxyProvider, clientScope, featureHandlers),
            ).resolve(media(pageUrl), EpisodeMetadata("", EpisodeSort(1), EpisodeSort(1))).uri
        } finally {
            clientScope.cancel()
        }
    }

    private class TestSource(userAgent: String?) : MediaSource, WebVideoMatcherProvider {
        override val mediaSourceId get() = "test"
        override val kind get() = MediaSourceKind.WEB
        override val info = MediaSourceInfo("test")
        override val matcher = object : WebVideoMatcher {
            override fun match(url: String, context: WebVideoMatcherContext) = when {
                url.endsWith(".m3u8") -> WebVideoMatcher.MatchResult.Matched(WebVideo(url, emptyMap()))
                url.endsWith("/player") -> WebVideoMatcher.MatchResult.LoadPage
                else -> WebVideoMatcher.MatchResult.Continue
            }

            override fun patchConfig(config: WebViewConfig) = config.copy(userAgent = userAgent)
        }

        override suspend fun checkConnection() = ConnectionStatus.SUCCESS
        override suspend fun fetch(query: MediaFetchRequest): SizedSource<MediaMatch> = throw UnsupportedOperationException()
        override fun close() {}
    }

    private class NoOpHandler<V>(key: ScopedHttpClientFeatureKey<V>) : ScopedHttpClientFeatureHandler<V>(key)

    /** 只启用与请求头有关的功能 */
    private val featureHandlers = listOf(
        UserAgentFeatureHandler,
        WebSourceIdentityFeatureHandler,
        NoOpHandler(ServerListFeature),
        NoOpHandler(ConvertSendCountExceedExceptionFeature),
        NoOpHandler(UseAniTokenFeature),
        NoOpHandler(AniInstallIdFeature),
        NoOpHandler(SseFeature),
        NoOpHandler(VersionExpiryFeature),
        NoOpHandler(DistributionChannelFeature),
    )

    private fun media(url: String) = DefaultMedia(
        mediaId = "test.1",
        mediaSourceId = "test",
        originalUrl = url,
        download = ResourceLocation.WebVideo(url),
        originalTitle = "test",
        publishedTime = 0,
        properties = MediaProperties(
            subjectName = null,
            episodeName = null,
            subtitleLanguageIds = listOf("CHS"),
            resolution = "1080P",
            alliance = "test",
            size = FileSize.Unspecified,
            subtitleKind = null,
        ),
        episodeRange = EpisodeRange.single(EpisodeSort(1)),
        location = MediaSourceLocation.Online,
        kind = MediaSourceKind.WEB,
    )
}
