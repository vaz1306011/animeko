/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.utils.ktor

import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinClientEngineConfig
import io.ktor.client.statement.HttpResponse
import platform.Foundation.NSURL

// 代替上游的 DefaultClient.apple.kt

actual fun getPlatformKtorEngine(): HttpClientEngineFactory<*> = HttpsUpgradingDarwin

/** 发送前用 [upgradeToHttps] 替换地址, 对重定向后的请求也有效. `HttpResponse.request` 仍然是原来的地址. */
private object HttpsUpgradingDarwin : HttpClientEngineFactory<DarwinClientEngineConfig> {
    override fun create(block: DarwinClientEngineConfig.() -> Unit): HttpClientEngine = Darwin.create {
        block()
        configureRequest {
            val url = URL?.absoluteString ?: return@configureRequest
            val upgraded = upgradeToHttps(url)
            if (upgraded != url) setURL(NSURL(string = upgraded))
        }
    }
}

/** 与上游相同, 由 NSURLSession 限制每个 host 的连接数. */
actual fun HttpClientConfig<*>.engineMaxRequestsPerHost(value: Int) {
}

/** 与上游相同, NSURLSession 总是在少数几条连接上发送同一 host 的请求. */
actual fun HttpResponse.sharesConnectionsAcrossRequests(): Boolean = true
