/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.utils.ktor

import io.ktor.http.URLParserException
import io.ktor.http.URLProtocol
import io.ktor.http.Url

/**
 * 把公网的 `http://` 地址换成 `https://`, 其他地址原样返回.
 *
 * App Transport Security 会拦截明文请求, 而使用 `http://` 的数据源网站通常也支持 HTTPS.
 * 本机和局域网的服务通常没有 HTTPS; 指定了其他端口时, 该端口也不会同时支持两种协议, 因此都不替换.
 */
fun upgradeToHttps(url: String): String {
    if (!url.startsWith("http://", ignoreCase = true)) return url
    val parsed = try {
        Url(url)
    } catch (_: URLParserException) {
        return url
    }
    if (parsed.port != URLProtocol.HTTP.defaultPort || !isPublicDomain(parsed.host)) return url
    // 只替换协议和端口, 其余部分保留原来的编码
    val rest = url.substring("http://".length)
    val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it == -1) rest.length else it }
    return "https://" + rest.substring(0, authorityEnd).removeSuffix(":80") + rest.substring(authorityEnd)
}

private val ipv4Regex = Regex("""\d+(\.\d+){3}""")

private fun isPublicDomain(host: String): Boolean =
    '.' in host && ':' !in host && !ipv4Regex.matches(host) && !host.endsWith(".local", ignoreCase = true)
