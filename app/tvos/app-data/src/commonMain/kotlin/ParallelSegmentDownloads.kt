/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import io.ktor.client.call.HttpClientCall
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.header
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.takeFrom
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.io.IOException
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.videoHeaders
import me.him188.ani.utils.ktor.ScopedHttpClient
import me.him188.ani.utils.ktor.UnsafeScopedHttpClientApi
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Duration.Companion.seconds

/**
 * 使 [PlatformHlsPlaybackPreparer] 下载 HLS 的分片时, 与 MP4 一样由 [ParallelRangeCache] 使用多个连接.
 *
 * 它在播放期间借用一个 client, 这里替换其中下载完整文件的请求, 因此提供给播放器和提前下载的分片都会加快.
 * 播放列表和指定了 `Range` 的请求不变. 服务器不支持 Range 或不能开始下载时, 使用原来的请求.
 * 开始之后失败时, 例如服务器限制连接数, 用一个连接下载剩余的部分.
 *
 * 在 `build.gradle.kts` 中用 `patchUpstreamFile` 加入上游的代码.
 */
internal fun ScopedHttpClient.withParallelDownloads(httpClientProvider: HttpClientProvider): ScopedHttpClient =
    ParallelScopedHttpClient(this, httpClientProvider)

@OptIn(UnsafeScopedHttpClientApi::class)
private class ParallelScopedHttpClient(
    private val delegate: ScopedHttpClient,
    private val httpClientProvider: HttpClientProvider,
) : ScopedHttpClient() {
    private val lock = SynchronizedObject()
    private val downloaders = mutableMapOf<Ticket, ParallelDownloader>()

    override fun borrow(): Ticket {
        val ticket = delegate.borrow()
        val downloader = ParallelDownloader(httpClientProvider)
        synchronized(lock) { downloaders[ticket] = downloader }
        // [HttpClientProvider] 每次都提供新的 client, 因此不影响其他使用者
        ticket.client.plugin(HttpSend).intercept { request ->
            downloader.download(ticket.client, request) ?: execute(request)
        }
        return ticket
    }

    override fun returnClient(ticket: Ticket) {
        synchronized(lock) { downloaders.remove(ticket) }?.close()
        delegate.returnClient(ticket)
    }
}

private typealias SegmentWriter = suspend (bytes: ByteArray, offset: Int, length: Int) -> Unit

private class ParallelDownloader(private val httpClientProvider: HttpClientProvider) : AutoCloseable {
    /** 选源时会准备多个资源, 其中大部分不会播放, 因此第一次下载分片时才创建 */
    private var connections: VideoConnections? = null
    private var isClosed = false
    private val lock = SynchronizedObject()

    /** 不支持 Range 或拒绝同时使用多个连接的服务器, 对它们只使用原来的请求. 用 [lock] 保护 */
    private val unsupportedHosts = mutableSetOf<String>()

    /** 返回 `null` 表示应当使用原来的请求 */
    suspend fun download(client: HttpClient, request: HttpRequestBuilder): HttpClientCall? {
        val uri = request.url.buildString()
        val host = request.url.host
        if (synchronized(lock) { host in unsupportedHosts } || request.method != HttpMethod.Get || uri.hasM3u8Path() ||
            HttpHeaders.Range in request.headers
        ) return null

        val connections = getConnections() ?: return null
        val headers = request.headers.build().entries().associate { (name, values) -> name to values.joinToString() }
        val cache = ParallelRangeCache(connections, uri, headers)
        val size = try {
            cache.open()
        } catch (e: Exception) {
            cache.close()
            if (e is CancellationException) throw e
            logger.warn(e) { "Failed to download with multiple connections" }
            return null
        } catch (e: Throwable) {
            cache.close()
            throw e
        }
        if (size == null) {
            cache.close()
            markUnsupported(host)
            return null
        }
        return createCall(client, request, cache, size) { position, write ->
            downloadRemaining(connections, uri, headers, position, size, write)
        }
    }

    @OptIn(InternalAPI::class)
    private fun createCall(
        client: HttpClient,
        request: HttpRequestBuilder,
        cache: ParallelRangeCache,
        size: Long,
        downloadRemaining: suspend (position: Long, write: SegmentWriter) -> Unit,
    ): HttpClientCall {
        val context = Dispatchers.Default + Job(request.executionContext)
        val writer = CoroutineScope(context).writer {
            var position = 0L
            val write: SegmentWriter = { bytes, offset, length ->
                channel.writeFully(bytes, offset, offset + length)
                channel.flush()
                position += length
            }
            try {
                cache.read(0..<size, write = write)
            } catch (e: ChunkDownloadException) {
                logger.warn(e) { "Failed to download with multiple connections, using one connection" }
                if (e.cause is UnexpectedStatusException) markUnsupported(request.url.host)
                // 服务器可能限制同时使用的连接数
                cache.closeAndJoin()
                downloadRemaining(position, write)
            }
        }
        writer.job.invokeOnCompletion { cache.close() }
        val response = HttpResponseData(
            HttpStatusCode.OK,
            GMTDate(),
            headers {
                append(HttpHeaders.ContentLength, size.toString())
                append(HttpHeaders.AcceptRanges, "bytes")
                cache.contentType?.let { append(HttpHeaders.ContentType, it) }
            },
            HttpProtocolVersion.HTTP_1_1,
            writer.channel,
            context,
        )
        // 调用方用响应的地址解析播放列表中的相对地址, 因此需要重定向后的地址
        val requestData = HttpRequestBuilder().takeFromWithExecutionContext(request)
            .apply { cache.resolvedUrl?.let { url.takeFrom(it) } }
            .build()
        return HttpClientCall(client, requestData, response)
    }

    /** 用一个连接下载从 [start] 到结尾的内容 */
    private suspend fun downloadRemaining(
        connections: VideoConnections,
        uri: String,
        headers: Map<String, String>,
        start: Long,
        size: Long,
        write: SegmentWriter,
    ) {
        var position = start
        connections.use(isUrgent = true) { connection ->
            for (attempt in 1..MAX_ATTEMPTS) {
                try {
                    connection.client.prepareGet(uri) {
                        expectSuccess = false
                        videoHeaders(headers)
                        header(HttpHeaders.Range, "bytes=$position-")
                    }.execute { response ->
                        if (response.status != HttpStatusCode.PartialContent) throw UnexpectedStatusException(response.status)
                        val channel = response.bodyAsChannel()
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (position < size) {
                            val read = channel.readAvailable(buffer, 0, minOf(size - position, BUFFER_SIZE.toLong()).toInt())
                            if (read < 0) throw IOException("Unexpected end of segment")
                            write(buffer, 0, read)
                            position += read
                        }
                    }
                    return
                } catch (e: IOException) {
                    if (attempt == MAX_ATTEMPTS) throw e
                    delay(attempt.seconds)
                }
            }
        }
    }

    private fun markUnsupported(host: String) {
        logger.info { "Multiple connections are not supported by $host" }
        synchronized(lock) { unsupportedHosts.add(host) }
    }

    private fun getConnections(): VideoConnections? = synchronized(lock) {
        if (isClosed) null else connections ?: VideoConnections(httpClientProvider).also { connections = it }
    }

    override fun close() = synchronized(lock) {
        isClosed = true
        connections?.close()
        connections = null
    }

    private companion object {
        private val logger = logger<ParallelDownloader>()
        private const val MAX_ATTEMPTS = 3
        private const val BUFFER_SIZE = 64 * 1024
    }
}

/** 地址的路径中是否有 `.m3u8`. 只在域名或参数中有时, 不能确定是播放列表. */
internal fun String.hasM3u8Path(): Boolean = substringAfter("://").substringBefore('#').substringBefore('?')
    .substringAfter('/', missingDelimiterValue = "").contains(".m3u8", ignoreCase = true)
