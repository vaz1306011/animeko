/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.media.resolver.MediaSourceOpenException
import me.him188.ani.app.domain.media.resolver.OpenFailures
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import org.openani.mediamp.source.UriMediaData
import kotlin.time.Duration.Companion.seconds

/**
 * 通过本机服务播放 MP4, 由 [ParallelRangeCache] 同时用多个连接下载并缓存, 以加快首次加载和跳转.
 *
 * 数据源的服务器通常限制每个连接的速度, 只比视频的码率略高, 而播放器只用一个连接下载.
 *
 * 其他格式, 本地文件和不支持 Range 的服务器使用 [delegate] 的结果. 播放器无法解码视频时抛出 [MediaSourceOpenException].
 */
class CachedVideoPlaybackPreparer(
    private val delegate: HlsPlaybackPreparer,
    private val httpClientProvider: HttpClientProvider,
    private val slowReadMonitor: SlowReadMonitor,
) : HlsPlaybackPreparer {
    override suspend fun prepare(
        data: UriMediaData,
        options: HlsPlaybackOptions,
        startPositionHintMillis: Long?,
    ): HlsPlaybackPreparerResult {
        val prepared = delegate.prepare(data, options, startPositionHintMillis)
        val uri = prepared.data.uri
        if (prepared.session != null || !uri.startsWith("http", ignoreCase = true) ||
            uri.hasM3u8Path()
        ) return prepared

        return prepareCached(prepared, startPositionHintMillis ?: 0)
    }

    /** 失败或不支持缓存时返回 [prepared]. */
    private suspend fun prepareCached(
        prepared: HlsPlaybackPreparerResult,
        startPositionMillis: Long,
    ): HlsPlaybackPreparerResult {
        val cache = ParallelRangeCache(httpClientProvider, prepared.data.uri, prepared.data.headers, slowReadMonitor)
        var server: HlsProxyServer? = null
        val size: Long?
        try {
            size = withTimeout(TIMEOUT) { cache.open(startPositionMillis) }
            if (size == null) {
                cache.close()
                return prepared
            }
            // 索引下载得太慢时先开始播放
            if (withTimeoutOrNull(CHECK_TIMEOUT) { cache.isVideoDecodable() } == false) {
                throw MediaSourceOpenException(OpenFailures.UNSUPPORTED_VIDEO_SOURCE, "No HEVC parameter sets in index")
            }
            // 播放器打开视频后 2 秒内需要这个画面, 否则没有拖动进度条时的预览
            withTimeoutOrNull(PREVIEW_TIMEOUT) { cache.awaitMiddlePreview() }
            server = PlatformHlsProxyServerFactory.create()
            server.start { request, sink -> serve(cache, size, request, sink) }
        } catch (e: Exception) {
            server?.close()
            cache.close()
            // 超时也是 CancellationException, 但此时可以直接播放
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            if (e is MediaSourceOpenException) throw e
            logger.warn(e) { "Failed to cache video" }
            return prepared
        }
        logger.info { "Caching video, size=$size" }
        return HlsPlaybackPreparerResult(
            data = UriMediaData(
                "http://127.0.0.1:${server.port}/video.mp4",
                prepared.data.headers, prepared.data.extraFiles, prepared.data.options,
            ),
            session = object : PreloadableSession {
                override suspend fun preload(startPositionMillis: Long) {
                    // 还不知道时间对应的位置. 续播时只使用打开时已经下载的索引
                    if (startPositionMillis == 0L) cache.read(0..<minOf(PRELOAD_SIZE, size), isBackground = true) { _, _, _ -> }
                }

                override fun close() {
                    server.close()
                    cache.close()
                }
            },
        )
    }

    private suspend fun serve(
        cache: ParallelRangeCache,
        size: Long,
        request: HlsProxyRequest,
        sink: HlsProxyResponseSink,
    ) {
        val rangeHeader = request.headers["range"]
        val range = if (rangeHeader == null) 0..<size else parseRange(rangeHeader, size)
        if (range == null) {
            sink.write(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .encodeToByteArray(),
            )
            return
        }
        val header = listOfNotNull(
            if (rangeHeader == null) "HTTP/1.1 200 OK" else "HTTP/1.1 206 Partial Content",
            if (rangeHeader == null) null else "Content-Range: bytes ${range.first}-${range.last}/$size",
            "Content-Type: video/mp4",
            "Content-Length: ${range.last - range.first + 1}",
            "Accept-Ranges: bytes",
            "Cache-Control: no-store",
            "Connection: close",
        ).joinToString("\r\n", postfix = "\r\n\r\n")
        sink.write(header.encodeToByteArray())
        val isBackground = request.headers["priority"] == BACKGROUND_PRIORITY
        cache.read(range, isBackground) { bytes, offset, length -> sink.write(bytes, offset, length) }
    }

    private companion object {
        private val logger = logger<CachedVideoPlaybackPreparer>()
        private val TIMEOUT = 8.seconds
        private val CHECK_TIMEOUT = 3.seconds
        private val PREVIEW_TIMEOUT = 1.5.seconds

        /** 码率为 2 Mbps 时约 16 秒 */
        private const val PRELOAD_SIZE = 4L * 1024 * 1024
    }
}

/** `Priority` 请求头的值, 表示播放不依赖这个请求. 是 RFC 9218 中最低的优先级 */
internal const val BACKGROUND_PRIORITY = "u=7"

/** 解析 `bytes=1-2`, `bytes=1-` 或 `bytes=-2`. 无效或超出 [size] 时返回 `null`. */
internal fun parseRange(header: String, size: Long): LongRange? {
    val match = rangeRegex.matchEntire(header.trim()) ?: return null
    val start = match.groupValues[1].toLongOrNull()
    val end = match.groupValues[2].toLongOrNull()
    val range = when {
        start != null -> start..minOf(end ?: Long.MAX_VALUE, size - 1)
        end != null -> maxOf(size - end, 0)..<size
        else -> return null
    }
    return range.takeUnless { it.isEmpty() }
}

private val rangeRegex = Regex("""bytes=(\d*)-(\d*)""")
