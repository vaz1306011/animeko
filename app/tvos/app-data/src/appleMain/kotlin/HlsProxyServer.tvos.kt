/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.him188.ani.utils.coroutines.IO_
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSURL
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.posix.AF_INET
import platform.posix.EINPROGRESS
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.O_NONBLOCK
import platform.posix.POLLOUT
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.getsockopt
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.darwin.inet_addr

// 代替上游的 HlsProxyServer.apple.kt

internal actual val PlatformHlsProxyServerFactory: HlsProxyServerFactory = HlsProxyServerFactory {
    ForegroundRestoringHlsProxyServer(KtorNetworkHlsProxyServer.create())
}

internal actual fun resolveHlsUri(baseUri: String, uri: String): String {
    val parsed = NSURL.URLWithString(uri) ?: return uri
    if (parsed.scheme != null) return uri
    val base = NSURL.URLWithString(baseUri) ?: return uri
    return NSURL.URLWithString(uri, relativeToURL = base)?.absoluteString ?: uri
}

/**
 * App 回到前台时检查 [delegate] 能否连接, 不能时在原来的端口上重新监听.
 *
 * 系统会在 App 挂起期间回收监听 socket. [KtorNetworkHlsProxyServer] 只在 `accept` 失败时重新监听,
 * 但 socket 被回收后 `accept` 可能一直等待而不失败, 此时播放器会持续重试, 约一分钟后才报错.
 */
internal class ForegroundRestoringHlsProxyServer(
    private val delegate: KtorNetworkHlsProxyServer,
) : HlsProxyServer by delegate {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO_)

    private val observer = NSNotificationCenter.defaultCenter.addObserverForName(
        UIApplicationWillEnterForegroundNotification, `object` = null, queue = null,
    ) { scope.launch { restoreIfNeeded() } }

    private fun restoreIfNeeded() {
        if (canConnect(port)) return
        logger.info { "Proxy on port $port is unreachable after entering foreground, listening again" }
        // 关闭监听 socket 使 accept 失败, 从而重新监听
        delegate.breakListenerForTest()
    }

    override fun close() {
        NSNotificationCenter.defaultCenter.removeObserver(observer)
        scope.cancel()
        delegate.close()
    }

    private companion object {
        private val logger = logger<ForegroundRestoringHlsProxyServer>()
    }
}

/** 本机连接由系统直接建立, 不需要等待 App 接受, 因此可以使用很短的超时. */
private const val CONNECT_TIMEOUT_MILLIS = 200

/**
 * 能否连接本机的 [port].
 *
 * 必须尽快得到结果, 在播放器放弃之前恢复监听. ktor 连接失败时可能等到超时才返回, 因此直接使用系统接口.
 */
@OptIn(ExperimentalForeignApi::class)
private fun canConnect(port: Int): Boolean = memScoped {
    val descriptor = socket(AF_INET, SOCK_STREAM, 0)
    // 无法检查时保留现有的监听
    if (descriptor < 0) return true
    try {
        fcntl(descriptor, F_SETFL, fcntl(descriptor, F_GETFL) or O_NONBLOCK)
        val address = alloc<sockaddr_in>().apply {
            sin_len = sizeOf<sockaddr_in>().convert()
            sin_family = AF_INET.convert()
            sin_port = networkOrder(port)
            sin_addr.s_addr = inet_addr("127.0.0.1")
        }
        if (connect(descriptor, address.ptr.reinterpret(), sizeOf<sockaddr_in>().convert()) == 0) return true
        if (errno != EINPROGRESS) return false
        val event = alloc<pollfd>().apply {
            fd = descriptor
            events = POLLOUT.convert()
        }
        if (poll(event.ptr, 1u, CONNECT_TIMEOUT_MILLIS) != 1) return false
        val error = alloc<IntVar>()
        val length = alloc<socklen_tVar>().apply { value = sizeOf<IntVar>().convert() }
        getsockopt(descriptor, SOL_SOCKET, SO_ERROR, error.ptr, length.ptr) == 0 && error.value == 0
    } finally {
        close(descriptor)
    }
}

private fun networkOrder(port: Int): UShort = (((port and 0xFF) shl 8) or (port shr 8)).toUShort()
