/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.resolver

import io.ktor.client.plugins.contentnegotiation.exclude
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLDecodeException
import io.ktor.http.decodeURLPart
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.getForVideo
import me.him188.ani.app.domain.foundation.videoHeaders
import me.him188.ani.datasources.api.Media
import me.him188.ani.datasources.api.matcher.MediaSourceWebVideoMatcherLoader
import me.him188.ani.datasources.api.matcher.WebVideo
import me.him188.ani.datasources.api.matcher.WebVideoMatcher
import me.him188.ani.datasources.api.matcher.WebVideoMatcherContext
import me.him188.ani.datasources.api.matcher.WebViewConfig
import me.him188.ani.datasources.api.topic.ResourceLocation
import me.him188.ani.utils.ktor.UrlHelpers
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import org.openani.mediamp.source.MediaData
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds

/**
 * 不使用浏览器解析网页视频: 下载播放页, 把其中出现的链接交给数据源的 [WebVideoMatcher].
 *
 * 只有把视频地址直接写在页面里的站点, 以及 [SitePlayer] 支持的站点可以解析. 由脚本计算地址的站点会以
 * [ResolutionFailures.NO_MATCHING_RESOURCE] 失败, 之后由自动换源选择其他资源.
 */
class PageSourceMediaResolver(
    private val matcherLoader: MediaSourceWebVideoMatcherLoader,
    private val httpClientProvider: HttpClientProvider,
) : MediaResolver {
    override fun supports(media: Media): Boolean {
        // API 签发地址的网页视频由 ApiVideoMediaResolver 解析
        return (media.download as? ResourceLocation.WebVideo)?.isResolvedByApi == false
    }

    override suspend fun resolve(media: Media, episode: EpisodeMetadata): HttpStreamingMediaDataProvider {
        if (!supports(media)) throw UnsupportedMediaException(media)

        val matchers = matcherLoader.loadMatchers(media.mediaSourceId)
        val video = try {
            withContext(Dispatchers.Default) {
                withTimeout(TIMEOUT) {
                    Extraction(matchers, WebVideoMatcherContext(media)).run(media.download.uri)
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw MediaResolutionException(ResolutionFailures.FETCH_TIMEOUT, e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw MediaResolutionException(ResolutionFailures.NETWORK_ERROR, e)
        } ?: throw MediaResolutionException(ResolutionFailures.NO_MATCHING_RESOURCE)

        logger.info { "Resolved ${media.mediaId} to ${video.m3u8Url}" }
        return HttpStreamingMediaDataProvider(
            video.m3u8Url,
            media.originalTitle,
            video.headers,
            media.extraFiles.toMediampMediaExtraFiles(),
        )
    }

    private inner class Extraction(
        private val matchers: List<WebVideoMatcher>,
        private val context: WebVideoMatcherContext,
    ) {
        private val config = matchers.fold(WebViewConfig.Empty) { acc, matcher -> matcher.patchConfig(acc) }
        private val visitedPages = mutableSetOf<String>()

        suspend fun run(pageUrl: String): WebVideo? {
            // 播放页的地址本身可能就是视频
            (match(pageUrl) as? WebVideoMatcher.MatchResult.Matched)?.let { return it.video }
            return visit(pageUrl, referer = null)
        }

        private suspend fun visit(pageUrl: String, referer: String?): WebVideo? {
            if (visitedPages.size >= MAX_PAGES || !visitedPages.add(pageUrl)) return null

            val (finalUrl, html) = request(pageUrl, referer) { response ->
                response.request.url.toString() to response.bodyAsText()
            } ?: return null

            SitePlayer.videoUrls(html) { url ->
                val absoluteUrl = UrlHelpers.computeAbsoluteUrlOrNull(finalUrl, url) ?: return@videoUrls null
                request(absoluteUrl, finalUrl) { it.bodyAsText() }
            }?.let { return findAvailable(it) }

            val nestedPages = mutableListOf<String>()
            for (candidate in extractCandidateUrls(html)) {
                val url = UrlHelpers.computeAbsoluteUrlOrNull(finalUrl, candidate) ?: continue
                when (val result = match(url)) {
                    is WebVideoMatcher.MatchResult.Matched -> return result.video
                    WebVideoMatcher.MatchResult.LoadPage -> nestedPages.add(url)
                    else -> {}
                }
            }
            // 部分页面无法加载时, 其他页面仍可能有视频
            var failure: Exception? = null
            for (page in nestedPages) {
                try {
                    visit(page, referer = finalUrl)?.let { return it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (failure == null) failure = e
                }
            }
            failure?.let { throw it }
            return null
        }

        /** 线路经常失效, 因此返回第一个服务器可以提供的视频. */
        private suspend fun findAvailable(urls: Flow<String>): WebVideo? =
            urls.mapNotNull { (match(it) as? WebVideoMatcher.MatchResult.Matched)?.video }.firstOrNull { video ->
                try {
                    withTimeoutOrNull(CHECK_TIMEOUT) {
                        httpClientProvider.getForVideo().use {
                            prepareGet(video.m3u8Url) { videoHeaders(video.headers) }.execute { it.status.isSuccess() }
                        }
                    } == true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.info { "Skipping unavailable video ${video.m3u8Url}: $e" }
                    false
                }
            }

        /** @return 服务器返回错误时为 `null` */
        private suspend fun <T : Any> request(
            url: String,
            referer: String?,
            transform: suspend (HttpResponse) -> T,
        ): T? {
            val requestHeaders = buildMap {
                config.userAgent?.let { put(HttpHeaders.UserAgent, it) }
                referer?.let { put(HttpHeaders.Referrer, it) }
                val cookies = config.cookies.map { it.substringBefore(';').trim() }.filter { it.isNotEmpty() }
                if (cookies.isNotEmpty()) put(HttpHeaders.Cookie, cookies.joinToString("; "))
            }
            return httpClientProvider.getForVideo().use {
                val response: HttpResponse = get(url) {
                    accept(ContentType.Text.Html)
                    // client 会自动在 Accept 中加入 JSON, 部分网站会因此把页面作为 JSON 字符串返回
                    exclude(ContentType.Application.Json)
                    videoHeaders(requestHeaders)
                }
                if (response.status.isSuccess()) transform(response) else null
            }
        }

        private fun match(url: String): WebVideoMatcher.MatchResult? = matchers.asSequence()
            .map { it.match(url, context) }
            .firstOrNull { it !is WebVideoMatcher.MatchResult.Continue }
    }

    private companion object {
        private val logger = logger<PageSourceMediaResolver>()
        private val TIMEOUT = 15.seconds
        private val CHECK_TIMEOUT = 4.seconds

        /** 包括播放页和嵌套的播放器页面 */
        private const val MAX_PAGES = 4
    }
}

private val commentRegex = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
internal val playerConfigRegex = Regex("""player_\w+\s*=\s*(\{.*?\})\s*(?:</script>|;)""", RegexOption.DOT_MATCHES_ALL)
internal val playerUrlRegex = Regex(""""url"\s*:\s*"([^"]+)"""")
private val playerEncryptRegex = Regex(""""encrypt"\s*:\s*"?(\d)""")
private val mediaElementRegex = Regex("""<(?:iframe|video|source)\b[^>]*?\ssrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
private val absoluteUrlRegex = Regex("""https?://[^\s"'<>\\]+""")

/**
 * 网页中可能是视频或播放器页面的链接: 播放器配置, 媒体元素和内嵌页面.
 *
 * 只有页面没有播放器配置时才使用其他绝对链接. 有配置但无法解码时, 其他链接通常是广告等无关的视频.
 */
internal fun extractCandidateUrls(page: String): Sequence<String> = sequence {
    val html = page.replace(commentRegex, "")
    val configs = playerConfigRegex.findAll(html).map { it.groupValues[1] }.toList()
    for (json in configs) {
        val url = playerUrlRegex.find(json)?.groupValues?.get(1)?.unescapeJson() ?: continue
        decodePlayerUrl(url, playerEncryptRegex.find(json)?.groupValues?.get(1))?.let { yield(it) }
    }
    mediaElementRegex.findAll(html).forEach { yield(it.groupValues[1].unescapeHtml()) }
    if (configs.isEmpty()) absoluteUrlRegex.findAll(html.unescapeJson()).forEach { yield(it.value.unescapeHtml()) }
}.distinct()

/**
 * 解码苹果 CMS 播放器配置中的地址. `encrypt` 为 1 时是 URL 编码, 为 2 时是 Base64 后的 URL 编码.
 * 站点自定义的编码和无效的内容返回 `null`.
 */
private fun decodePlayerUrl(url: String, encrypt: String?): String? = try {
    when (encrypt) {
        null, "0" -> url
        "1" -> url.decodeJsEscape()
        "2" -> Base64.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL).decode(url).decodeToString().decodeJsEscape()
        else -> null
    }
} catch (_: IllegalArgumentException) {
    null
} catch (_: URLDecodeException) {
    null
}

private val jsEscapeRegex = Regex("""%u([0-9a-fA-F]{4})""")

/** URL 解码, 也支持 JavaScript 的 `escape()` 为非 ASCII 字符生成的 `%uXXXX`. */
private fun String.decodeJsEscape(): String =
    replace(jsEscapeRegex) { it.groupValues[1].toInt(16).toChar().toString() }.decodeURLPart()

private val unicodeEscapeRegex = Regex("""\\u([0-9a-fA-F]{4})""")

internal fun String.unescapeJson(): String =
    replace(unicodeEscapeRegex) { it.groupValues[1].toInt(16).toChar().toString() }.replace("\\/", "/")

private fun String.unescapeHtml(): String = replace("&amp;", "&")
