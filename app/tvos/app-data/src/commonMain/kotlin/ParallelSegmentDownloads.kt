/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headers
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.utils.ktor.ScopedHttpClient
import me.him188.ani.utils.ktor.UnsafeScopedHttpClientApi
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn

/**
 * 使 [PlatformHlsPlaybackPreparer] 下载 HLS 的分片时, 与 MP4 一样由 [ParallelRangeCache] 使用多个连接.
 *
 * 它在播放期间借用一个 client, 这里替换其中下载完整文件的请求, 因此提供给播放器和提前下载的分片都会加快.
 * 播放列表和指定了 `Range` 的请求不变. 服务器不支持 Range 或下载失败时, 使用原来的请求.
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

private class ParallelDownloader(private val httpClientProvider: HttpClientProvider) : AutoCloseable {
    /** 选源时会准备多个资源, 其中大部分不会播放, 因此第一次下载分片时才创建 */
    private var connections: VideoConnections? = null
    private var isClosed = false
    private val lock = SynchronizedObject()

    /** 服务器不支持 Range 时, 不再尝试 */
    private val isSupported = atomic(true)

    /** 返回 `null` 表示应当使用原来的请求 */
    suspend fun download(client: HttpClient, request: HttpRequestBuilder): HttpClientCall? {
        val uri = request.url.buildString()
        if (!isSupported.value || request.method != HttpMethod.Get || uri.hasM3u8Path() ||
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
            logger.info { "Multiple connections are not supported" }
            isSupported.value = false
            return null
        }
        return createCall(client, request, cache, size)
    }

    @OptIn(InternalAPI::class)
    private fun createCall(
        client: HttpClient,
        request: HttpRequestBuilder,
        cache: ParallelRangeCache,
        size: Long,
    ): HttpClientCall {
        val context = Dispatchers.Default + Job(request.executionContext)
        val writer = CoroutineScope(context).writer {
            cache.read(0..<size) { bytes, offset, length ->
                channel.writeFully(bytes, offset, offset + length)
                channel.flush()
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
        return HttpClientCall(client, request.build(), response)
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
    }
}

/** 地址的路径中是否有 `.m3u8`. 只在域名或参数中有时, 不能确定是播放列表. */
internal fun String.hasM3u8Path(): Boolean = substringAfter("://").substringBefore('#').substringBefore('?')
    .substringAfter('/', missingDelimiterValue = "").contains(".m3u8", ignoreCase = true)
