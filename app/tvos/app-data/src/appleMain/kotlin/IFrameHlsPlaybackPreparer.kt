/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.isSuccess
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.getForVideo
import me.him188.ani.app.domain.foundation.videoHeaders
import me.him188.ani.app.domain.media.player.prefetch.MediaTimeRange
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import org.openani.mediamp.source.UriMediaData
import kotlin.time.Duration.Companion.seconds

/** 可以在播放器打开之前下载视频内容的会话 */
internal interface PreloadableSession : HlsPlaybackProxySession {
    /** 下载从 [startPositionMillis] 开始的一段视频, 保留到播放时使用. */
    suspend fun preload(startPositionMillis: Long)
}

/**
 * 为点播 HLS 补上 I-frame 播放列表, 使系统播放界面在拖动进度条时显示预览画面.
 *
 * 系统只为 MP4 和带有 `#EXT-X-I-FRAME-STREAM-INF` 的 HLS 显示预览, 而数据源的 HLS 几乎都没有.
 * 这里由本机服务提供一个主播放列表, 视频仍使用原来的地址, I-frame 播放列表则由媒体播放列表生成:
 * 每个分片都从关键帧开始, 因此直接把整个分片当作一个 I-frame, 预览的精度为分片的长度.
 *
 * 续播时在主播放列表中写入开始的位置, 见 [withStartPosition].
 *
 * 在 [delegate] 之后处理, 因此预览与去除广告后的时间轴一致. 直播, 已有预览或处理失败时使用 [delegate] 的结果.
 */
class IFrameHlsPlaybackPreparer(
    private val delegate: HlsPlaybackPreparer,
    private val httpClientProvider: HttpClientProvider,
) : HlsPlaybackPreparer {
    override suspend fun prepare(
        data: UriMediaData,
        options: HlsPlaybackOptions,
        startPositionHintMillis: Long?,
    ): HlsPlaybackPreparerResult {
        val isHls = data.uri.contains(".m3u8", ignoreCase = true)
        // 上游只检查地址中是否有 .m3u8, 会把视频当作播放列表完整下载
        if (isHls && !data.uri.hasM3u8Path() && !isPlaylist(data)) return HlsPlaybackPreparerResult(data)
        val prepared = delegate.prepare(data, options, startPositionHintMillis)
        if (!isHls) return prepared
        return try {
            withTimeout(TIMEOUT) { addIFrames(prepared, startPositionHintMillis) }
        } catch (e: Exception) {
            // 超时也是 CancellationException, 但此时可以继续播放
            if (e is CancellationException && e !is TimeoutCancellationException) {
                prepared.session?.close()
                throw e
            }
            logger.warn(e) { "Failed to add I-frame playlist, seek preview is unavailable" }
            prepared
        }
    }

    /** 只读取开头的内容. 失败时视为不是播放列表. */
    private suspend fun isPlaylist(data: UriMediaData): Boolean = try {
        withTimeout(TIMEOUT) {
            httpClientProvider.getForVideo().use {
                prepareGet(data.uri) { videoHeaders(data.headers) }.execute { response ->
                    val start = response.bodyAsChannel().readRemaining(PLAYLIST_TAG_MAX_LENGTH).readByteArray()
                    response.status.isSuccess() && "#EXTM3U" in start.decodeToString()
                }
            }
        }
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        logger.warn(e) { "Failed to check whether the video is HLS" }
        false
    }

    private suspend fun addIFrames(
        prepared: HlsPlaybackPreparerResult,
        startPositionMillis: Long?,
    ): HlsPlaybackPreparerResult {
        val data = prepared.data
        val playlist = fetchPlaylist(data.uri, data.headers)
        val source = createIFrameSource(playlist) ?: return prepared
        val masterPlaylist = source.masterPlaylist.withStartPosition(startPositionMillis ?: 0)
        val server = PlatformHlsProxyServerFactory.create()
        server.start { request, sink ->
            val content = when (request.path) {
                MASTER_PATH -> masterPlaylist
                I_FRAMES_PATH -> try {
                    val media = source.mediaPlaylist ?: fetchPlaylist(source.mediaPlaylistUri, data.headers)
                    createIFramePlaylist(media)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(e) { "Failed to create I-frame playlist" }
                    null
                }

                else -> null
            }
            sink.write(createResponse(content))
        }
        logger.info { "Added I-frame playlist to ${data.uri}" }
        return HlsPlaybackPreparerResult(
            data = UriMediaData(
                "http://127.0.0.1:${server.port}$MASTER_PATH", data.headers, data.extraFiles, data.options,
            ),
            session = Session(prepared.session, server) { startMillis ->
                prepared.session?.setPrefetchRange(MediaTimeRange(startMillis, startMillis + PRELOAD_MILLIS))
                // 代理在提供媒体播放列表后才开始下载. 原来是主播放列表时, 需要像播放器一样再请求一次
                if (source.mediaPlaylist == null) fetchPlaylist(source.mediaPlaylistUri, data.headers)
            },
        )
    }

    private suspend fun fetchPlaylist(uri: String, headers: Map<String, String>): HlsPlaylist =
        httpClientProvider.getForVideo().use {
            val response = get(uri) { videoHeaders(headers) }
            if (!response.status.isSuccess()) throw IOException("Remote returned ${response.status} for $uri")
            HlsPlaylist(response.request.url.toString(), response.bodyAsText())
        }

    private class Session(
        private val delegate: HlsPlaybackProxySession?,
        private val server: HlsProxyServer,
        private val preload: suspend (startMillis: Long) -> Unit,
    ) : PreloadableSession {
        override suspend fun preload(startPositionMillis: Long) = preload.invoke(startPositionMillis)

        override val prefetchProgress get() = delegate?.prefetchProgress ?: super.prefetchProgress

        override fun setPrefetchRange(range: MediaTimeRange?) {
            delegate?.setPrefetchRange(range)
        }

        override fun close() {
            server.close()
            delegate?.close()
        }
    }

    private companion object {
        private val logger = logger<IFrameHlsPlaybackPreparer>()
        private val TIMEOUT = 5.seconds

        /** 不超过上游的分片缓存上限 */
        private const val PRELOAD_MILLIS = 60_000L
        private const val MASTER_PATH = "/master.m3u8"

        /** `#EXTM3U` 之前可能有 BOM */
        private const val PLAYLIST_TAG_MAX_LENGTH = 16L
    }
}

/** 地址的路径中是否有 `.m3u8`. 只在域名或参数中有时, 不能确定是播放列表. */
internal fun String.hasM3u8Path(): Boolean = substringAfter("://").substringBefore('#').substringBefore('?')
    .substringAfter('/', missingDelimiterValue = "").contains(".m3u8", ignoreCase = true)

private const val I_FRAMES_PATH = "/iframes.m3u8"

/** 主播放列表必须提供码率. 只有一个视频流时不影响选择. */
private const val UNKNOWN_BANDWIDTH = 2_000_000

/** @param uri 重定向后的地址 */
private class HlsPlaylist(val uri: String, val content: String) {
    val lines: List<String> get() = content.lines().map { it.trim() }.filter { it.isNotEmpty() }

    /** 把 [line] 中的地址转为绝对地址 */
    fun resolveUris(line: String): String =
        if (line.startsWith("#")) {
            line.replace(uriAttributeRegex) { "URI=\"${resolveHlsUri(uri, it.groupValues[1])}\"" }
        } else {
            resolveHlsUri(uri, line)
        }
}

/**
 * @param mediaPlaylistUri 用于生成 I-frame 的媒体播放列表
 * @param mediaPlaylist 已经取得的 [mediaPlaylistUri]
 */
private class IFrameSource(
    val masterPlaylist: String,
    val mediaPlaylistUri: String,
    val mediaPlaylist: HlsPlaylist?,
)

/** 返回 `null` 表示不需要或不支持添加 I-frame. */
private fun createIFrameSource(playlist: HlsPlaylist): IFrameSource? {
    val lines = playlist.lines
    if (lines.firstOrNull()?.startsWith("#EXTM3U") != true) return null
    if (lines.any { it.startsWith("#EXT-X-I-FRAME") }) return null

    val variants = lines.mapIndexedNotNull { index, line ->
        if (!line.startsWith("#EXT-X-STREAM-INF:")) return@mapIndexedNotNull null
        val uri = lines.drop(index + 1).firstOrNull { !it.startsWith("#") } ?: return@mapIndexedNotNull null
        val bandwidth = bandwidthRegex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: UNKNOWN_BANDWIDTH
        bandwidth to resolveHlsUri(playlist.uri, uri)
    }
    if (variants.isEmpty()) {
        if ("#EXT-X-ENDLIST" !in lines) return null
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=$UNKNOWN_BANDWIDTH
            ${playlist.uri}
            ${iFrameStreamTag(UNKNOWN_BANDWIDTH)}
        """.trimIndent()
        return IFrameSource(master + "\n", playlist.uri, playlist)
    }
    // 预览画面很小, 使用码率最低的视频流
    val (bandwidth, uri) = variants.minBy { it.first }
    val master = lines.map { playlist.resolveUris(it) } + iFrameStreamTag(bandwidth)
    return IFrameSource(master.joinToString("\n", postfix = "\n"), uri, mediaPlaylist = null)
}

/**
 * 使播放器从 [startMillis] 开始加载. 必须是主播放列表, 单位为播放列表的时间轴.
 *
 * AVPlayer 在准备好之后才能跳转, 没有此标签时会先下载开头的几个分片, 之后才下载续播位置的.
 */
internal fun String.withStartPosition(startMillis: Long): String {
    if (startMillis <= 0) return this
    val lines = lines().filterNot { it.startsWith("#EXT-X-START:") }
    val offset = "${startMillis / 1000}.${(startMillis % 1000).toString().padStart(3, '0')}"
    return (lines.take(1) + "#EXT-X-START:TIME-OFFSET=$offset" + lines.drop(1)).joinToString("\n")
}

private fun iFrameStreamTag(bandwidth: Int) =
    "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=$bandwidth,URI=\"$I_FRAMES_PATH\""

/** 直播返回 `null`. */
private fun createIFramePlaylist(media: HlsPlaylist): String? {
    val lines = media.lines
    if ("#EXT-X-ENDLIST" !in lines) return null
    // I-FRAMES-ONLY 需要 4, 其中的 EXT-X-MAP 需要 5
    val version = lines.firstNotNullOfOrNull { it.substringAfter("#EXT-X-VERSION:", "").toIntOrNull() } ?: 0
    return buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:${maxOf(version, 5)}")
        appendLine("#EXT-X-I-FRAMES-ONLY")
        lines.filterNot { it.startsWith("#EXTM3U") || it.startsWith("#EXT-X-VERSION:") }
            .forEach { appendLine(media.resolveUris(it)) }
    }
}

private fun createResponse(content: String?): ByteArray {
    val body = content.orEmpty().encodeToByteArray()
    val header = listOf(
        if (content != null) "HTTP/1.1 200 OK" else "HTTP/1.1 404 Not Found",
        "Content-Type: application/vnd.apple.mpegurl; charset=utf-8",
        "Content-Length: ${body.size}",
        "Cache-Control: no-store",
        "Connection: close",
    ).joinToString("\r\n", postfix = "\r\n\r\n")
    return header.encodeToByteArray() + body
}

private val uriAttributeRegex = Regex("""URI="([^"]+)"""")
private val bandwidthRegex = Regex("""[:,]\s*BANDWIDTH=(\d+)""")
