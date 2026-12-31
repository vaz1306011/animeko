/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpHeaders
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.getForVideo
import me.him188.ani.app.domain.foundation.videoHeaders
import me.him188.ani.utils.ktor.ScopedHttpClient
import me.him188.ani.utils.ktor.UnsafeScopedHttpClientApi
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn

/**
 * 同时下载一个视频时使用的多个连接, 可以由多个 [ParallelRangeCache] 共用. 不再使用时必须 [close].
 *
 * 服务器限制的是每个连接的速度. 同一个 client 的请求会共用一个 HTTP/2 连接, 因此每个 [Connection] 使用不同的 client.
 */
@OptIn(UnsafeScopedHttpClientApi::class)
internal class VideoConnections(httpClientProvider: HttpClientProvider) : AutoCloseable {
    class Connection internal constructor(private val scopedClient: ScopedHttpClient) {
        private val ticket = scopedClient.borrow()
        val client get() = ticket.client
        internal var activeDownloads = 0

        internal fun close() = scopedClient.returnClient(ticket)
    }

    /** 保护 [Connection.activeDownloads] */
    private val lock = SynchronizedObject()

    /** [HttpClientProvider] 对相同的参数返回同一个 client, 因此使用不同的 `maxRequestsPerHost`. 它在 Apple 平台没有其他作用 */
    private val connections = List(MAX_DOWNLOADS) {
        Connection(httpClientProvider.getForVideo(maxRequestsPerHost = it + 1))
    }

    /** 只用于正在读取的内容 */
    private val urgentConnection =
        Connection(httpClientProvider.getForVideo(maxRequestsPerHost = MAX_DOWNLOADS + 1))

    /**
     * 使用下载最少的连接.
     *
     * @param isUrgent 是否正在读取. 优先使用单独的连接
     * @param except 不使用此连接
     */
    suspend inline fun use(isUrgent: Boolean, except: Connection? = null, block: suspend (Connection) -> Unit) {
        val connection = acquire(isUrgent, except)
        try {
            block(connection)
        } finally {
            release(connection)
        }
    }

    private fun acquire(isUrgent: Boolean, except: Connection?): Connection = synchronized(lock) {
        val candidates = if (isUrgent) listOf(urgentConnection) + connections else connections
        candidates.filter { it !== except }.minBy { it.activeDownloads }.also { it.activeDownloads++ }
    }

    private fun release(connection: Connection) = synchronized(lock) { connection.activeDownloads-- }

    /** 提前建立用于正在读取的内容的连接, 避免第一次使用时等待 */
    suspend fun connectForUrgentReads(uri: String, headers: Map<String, String>) {
        try {
            urgentConnection.client.prepareGet(uri) {
                expectSuccess = false
                videoHeaders(headers)
                header(HttpHeaders.Range, "bytes=0-0")
            }.execute { }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.warn(e) { "Failed to connect for urgent reads" }
        }
    }

    override fun close() {
        connections.forEach { it.close() }
        urgentConnection.close()
    }

    companion object {
        private val logger = logger<VideoConnections>()

        /** 不包括 [urgentConnection]. 浏览器对每个服务器最多使用 6 个连接 */
        const val MAX_DOWNLOADS = 4
    }
}
