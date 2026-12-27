/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeStringUtf8
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSNotificationCenter
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.posix.AF_INET
import platform.posix.SOCK_STREAM
import platform.posix.close
import platform.posix.dup2
import platform.posix.getsockname
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ForegroundRestoringHlsProxyServerTest {
    private suspend fun request(port: Int): String? {
        val selector = SelectorManager(Dispatchers.Default)
        return try {
            withTimeoutOrNull(2.seconds) {
                aSocket(selector).tcp().connect("127.0.0.1", port).use { socket ->
                    val output = socket.openWriteChannel(autoFlush = true)
                    output.writeStringUtf8("GET /video.mp4 HTTP/1.1\r\n\r\n")
                    socket.openReadChannel().readUTF8Line()
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            selector.close()
        }
    }

    /** 模拟系统回收监听 socket: 端口无法连接, 但描述符仍然有效, 因此等待中的 `accept` 不会失败. */
    @OptIn(ExperimentalForeignApi::class)
    private fun reclaimListener(port: Int) = memScoped {
        val networkPort = ((port and 0xFF) shl 8) or (port shr 8)
        val listener = (0..<1024).first { descriptor ->
            val address = alloc<sockaddr_in>()
            val length = alloc<socklen_tVar>()
            length.value = sizeOf<sockaddr_in>().convert()
            getsockname(descriptor, address.ptr.reinterpret(), length.ptr) == 0 &&
                    address.sin_family.toInt() == AF_INET && address.sin_port.toInt() == networkPort
        }
        val replacement = socket(AF_INET, SOCK_STREAM, 0)
        assertTrue(dup2(replacement, listener) >= 0)
        close(replacement)
    }

    private fun enterForeground() = NSNotificationCenter.defaultCenter
        .postNotificationName(UIApplicationWillEnterForegroundNotification, `object` = null)

    private suspend fun withServer(block: suspend (HlsProxyServer) -> Unit) {
        val server = PlatformHlsProxyServerFactory.create()
        try {
            server.start { _, sink -> sink.write("HTTP/1.1 204 No Content\r\n\r\n".encodeToByteArray()) }
            block(server)
        } finally {
            server.close()
        }
    }

    @Test
    fun `listens on the same port after entering foreground`() = runBlocking {
        withServer { server ->
            assertEquals("HTTP/1.1 204 No Content", request(server.port))
            reclaimListener(server.port)
            delay(1.seconds)
            assertNull(request(server.port))

            enterForeground()
            val response = withTimeoutOrNull(5.seconds) {
                var response: String? = null
                while (response == null) {
                    delay(50)
                    response = request(server.port)
                }
                response
            }
            assertEquals("HTTP/1.1 204 No Content", response)
        }
    }

    @Test
    fun `keeps serving when the listener is still valid`() = runBlocking {
        withServer { server ->
            repeat(5) {
                enterForeground()
                assertEquals("HTTP/1.1 204 No Content", request(server.port))
            }
        }
    }

    @Test
    fun `does not listen again after close`() = runBlocking {
        var port = 0
        withServer { port = it.port }
        enterForeground()
        delay(1.seconds)
        assertNull(request(port))
    }
}
