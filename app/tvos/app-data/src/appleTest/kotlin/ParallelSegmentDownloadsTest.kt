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
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readByte
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.him188.ani.app.data.models.preference.ProxyConfig
import me.him188.ani.app.domain.foundation.DefaultHttpClientProvider
import me.him188.ani.app.domain.foundation.getForVideo
import me.him188.ani.app.domain.settings.ProxyProvider
import me.him188.ani.utils.ktor.ScopedHttpClient
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ParallelSegmentDownloadsTest {
    private val file = ByteArray(3 * 1024 * 1024 + 123) { (it * 31 + it / 7919).toByte() }

    private class Server(val port: Int, private val requests: List<String?>, private val lock: SynchronizedObject) {
        val uri get() = "http://127.0.0.1:$port/segment.ts"

        /** 重定向到 [uri] */
        val redirectUri get() = "http://127.0.0.1:$port/play?url=index.m3u8"
        var sentBytes = 0L

        /** 各个请求的 `Range` */
        val ranges: List<String?> get() = synchronized(lock) { requests.toList() }
    }

    /**
     * @param failures 使前几个请求在写完响应头之后断开
     * @param refuses 是否对这个 `Range` 返回 503. 第一个参数为之前的请求数
     * @param isSlow 限制每个连接的速度, 约 400 KB/s
     */
    private fun test(
        supportsRange: Boolean = true,
        failures: Int = 0,
        refuses: (count: Int, range: String?) -> Boolean = { _, _ -> false },
        isSlow: Boolean = false,
        block: suspend (Server, ScopedHttpClient) -> Unit,
    ) = runBlocking {
        val lock = SynchronizedObject()
        val requests = mutableListOf<String?>()
        var remainingFailures = failures
        val server = PlatformHlsProxyServerFactory.create()
        val state = Server(server.port, requests, lock)
        val scope = CoroutineScope(Job())
        try {
            server.start { request, sink ->
                val header = request.headers["range"]
                if (request.path.startsWith("/play")) {
                    sink.write("HTTP/1.1 302 Found\r\nLocation: ${state.uri}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray())
                    return@start
                }
                if (refuses(synchronized(lock) { requests.size }, header)) {
                    synchronized(lock) { requests.add(header) }
                    sink.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray())
                    return@start
                }
                val fails = synchronized(lock) {
                    requests.add(header)
                    header != "bytes=0-524287" && remainingFailures-- > 0
                }
                val range = header?.takeIf { supportsRange }?.let { parseRange(it, file.size.toLong()) }
                val content = if (range == null) file else file.copyOfRange(range.first.toInt(), range.last.toInt() + 1)
                val status = if (range == null) "200 OK" else
                    "206 Partial Content\r\nContent-Range: bytes ${range.first}-${range.last}/${file.size}"
                sink.write(
                    "HTTP/1.1 $status\r\nContent-Type: video/iso.segment\r\nContent-Length: ${content.size}\r\nConnection: close\r\n\r\n"
                        .encodeToByteArray(),
                )
                if (fails) return@start
                if (!isSlow) return@start sink.write(content)
                for (start in content.indices step SLOW_WRITE_SIZE) {
                    val length = minOf(SLOW_WRITE_SIZE, content.size - start)
                    sink.write(content, start, length)
                    synchronized(lock) { state.sentBytes += length }
                    delay(20)
                }
            }
            val provider = DefaultHttpClientProvider(
                object : ProxyProvider {
                    override val proxy = flowOf<ProxyConfig?>(null)
                },
                scope,
            )
            withTimeout(30.seconds) {
                block(state, provider.getForVideo().withParallelDownloads(provider))
            }
        } finally {
            scope.cancel()
            server.close()
        }
    }

    @Test
    fun `downloads a segment with multiple requests`() = test { server, client ->
        client.use {
            val response = get(server.uri)
            assertContentEquals(file, response.bodyAsBytes())
            assertEquals("video/iso.segment", response.headers[HttpHeaders.ContentType])
        }
        assertTrue(server.ranges.size >= 7)
        assertTrue(server.ranges.all { it != null })
    }

    @Test
    fun `uses the original request when range is not supported`() = test(supportsRange = false) { server, client ->
        client.use {
            repeat(2) { assertContentEquals(file, get(server.uri).bodyAsBytes()) }
        }
        // 只尝试一次
        assertEquals(1, server.ranges.count { it != null })
        assertEquals(2, server.ranges.count { it == null })
    }

    @Test
    fun `retries failed parts`() = test(failures = 2) { server, client ->
        client.use { assertContentEquals(file, get(server.uri).bodyAsBytes()) }
    }

    @Test
    fun `tries multiple requests again after an error`() = test(refuses = { count, _ -> count == 0 }) { server, client ->
        client.use {
            repeat(2) { assertContentEquals(file, get(server.uri).bodyAsBytes()) }
        }
        // 第一次使用原来的请求, 第二次使用多个连接
        assertEquals(1, server.ranges.count { it == null })
        assertTrue(server.ranges.size >= 9)
    }

    @Test
    fun `uses one connection when the server refuses more`() = test(
        refuses = { _, range -> range != null && range != "bytes=0-524287" && !range.endsWith("-") },
    ) { server, client ->
        client.use {
            assertContentEquals(file, get(server.uri).bodyAsBytes())
            assertEquals(1, server.ranges.count { it == "bytes=524288-" })
            assertContentEquals(file, get(server.uri).bodyAsBytes())
        }
        assertEquals(null, server.ranges.last())
    }

    @Test
    fun `provides the redirected address`() = test { server, client ->
        client.use {
            val response = get(server.redirectUri)
            assertContentEquals(file, response.bodyAsBytes())
            assertEquals(server.uri, response.call.request.url.toString())
        }
        assertTrue(server.ranges.all { it != null })
    }

    @Test
    fun `stops downloading when reading stops`() = test(isSlow = true) { server, client ->
        client.use {
            prepareGet(server.uri).execute { it.bodyAsChannel().readByte() }
            delay(500)
            val sent = server.sentBytes
            delay(500)
            assertEquals(sent, server.sentBytes)
        }
    }

    @Test
    fun `does not change requests with range`() = test { server, client ->
        client.use {
            val bytes = get(server.uri) { header(HttpHeaders.Range, "bytes=100-199") }.bodyAsBytes()
            assertContentEquals(file.copyOfRange(100, 200), bytes)
        }
        assertEquals(listOf<String?>("bytes=100-199"), server.ranges)
    }

    @Test
    fun `can stop reading early`() = test { server, client ->
        client.use {
            prepareGet(server.uri).execute { it.bodyAsChannel().readByte() }
            delay(200)
            assertContentEquals(file, get(server.uri).bodyAsBytes())
        }
    }

    private companion object {
        private const val SLOW_WRITE_SIZE = 8 * 1024
    }
}
