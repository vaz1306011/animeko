/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.utils.ktor

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinClientEngineConfig
import platform.Foundation.NSURL

/** 发送前用 [upgradeToHttps] 替换地址, 对重定向后的请求也有效. `HttpResponse.request` 仍然是原来的地址. */
internal object HttpsUpgradingDarwin : HttpClientEngineFactory<DarwinClientEngineConfig> {
    override fun create(block: DarwinClientEngineConfig.() -> Unit): HttpClientEngine = Darwin.create {
        block()
        configureRequest {
            val url = URL?.absoluteString ?: return@configureRequest
            val upgraded = upgradeToHttps(url)
            if (upgraded != url) setURL(NSURL(string = upgraded))
        }
    }
}
