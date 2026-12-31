/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.foundation

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import me.him188.ani.app.domain.mediasource.web.captcha.WebSourceIdentityRegistry
import me.him188.ani.utils.ktor.ScopedHttpClient

/** 只用于启用 [webSourceUserAgent]. tvOS 没有验证码浏览器, 因此不会记录任何 User-Agent */
private val identityRegistry = WebSourceIdentityRegistry()

/** 取得用于请求播放页和视频的 client. 用 [videoHeaders] 设置请求头, 其中没有 `User-Agent` 时使用浏览器的. */
internal fun HttpClientProvider.getForVideo(maxRequestsPerHost: Int? = null): ScopedHttpClient = get(
    ScopedHttpClientUserAgent.BROWSER,
    identityRegistry = identityRegistry,
    maxRequestsPerHost = maxRequestsPerHost,
)

/** 设置数据源指定的请求头. 直接设置 `User-Agent` 时, client 会再追加一个值. */
internal fun HttpRequestBuilder.videoHeaders(values: Map<String, String>) {
    for ((name, value) in values) {
        if (name.equals(HttpHeaders.UserAgent, ignoreCase = true)) {
            webSourceUserAgent(value)
        } else {
            headers.remove(name)
            header(name, value)
        }
    }
}
