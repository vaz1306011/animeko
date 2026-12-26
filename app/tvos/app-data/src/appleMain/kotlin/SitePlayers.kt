/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.resolver

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 播放页由脚本请求视频地址的网站. 按页面内容识别, 因为这些网站经常更换域名.
 *
 * 网站改版后规则会失效, 此时 [videoUrls] 没有结果, 数据源视为没有可以播放的视频.
 */
internal sealed class SitePlayer {
    /**
     * 按网站的顺序返回播放页中各条线路的视频地址. 逐个请求, 因此取得可用的地址后应停止收集.
     *
     * @param fetch 以播放页为 Referer 请求地址, 可以是相对地址. 服务器返回错误时为 `null`
     * @return 不是此网站的页面时为 `null`
     */
    abstract fun videoUrls(html: String, fetch: suspend (url: String) -> String?): Flow<String>?

    /** 森之屋动漫: 接口返回一集的所有线路. */
    private object Senfun : SitePlayer() {
        private val apiRegex = Regex("""["'](/_senfun_plays/[^"']+)["']""")

        override fun videoUrls(html: String, fetch: suspend (String) -> String?): Flow<String>? {
            val api = apiRegex.find(html)?.groupValues?.get(1) ?: return null
            return flow {
                val plays = fetch(api)?.parseJsonObject()?.get("video_plays") as? JsonArray ?: return@flow
                for (play in plays) (play as? JsonObject)?.string("play_data")?.let { emit(it) }
            }
        }
    }

    /** 嘀哩嘀哩: 每个线路按钮有一个 ID, 用它请求视频地址. */
    private object Dilidili : SitePlayer() {
        private const val API = "/_get_play?id="
        private val playIdRegex = Regex("""\splay_id=["'](\d+)["']""")

        override fun videoUrls(html: String, fetch: suspend (String) -> String?): Flow<String>? {
            if (API !in html) return null
            return flow {
                for (match in playIdRegex.findAll(html)) {
                    val result = fetch(API + match.groupValues[1])?.parseJsonObject()?.get("result") as? JsonObject
                    // 分为多段的视频是数组, 无法连续播放
                    result?.string("play_data")?.let { emit(it) }
                }
            }
        }
    }

    /** 2k动漫: 用播放器配置中的凭证打开播放器页面, 其中有视频地址. */
    private object Mute : SitePlayer() {
        override fun videoUrls(html: String, fetch: suspend (String) -> String?): Flow<String>? {
            val config = playerConfigRegex.find(html)?.groupValues?.get(1)?.parseJsonObject() ?: return null
            val token = config.string("url")?.takeIf { it.startsWith("mute-") } ?: return null
            return flow {
                val page = fetch(
                    "/addons/dp/player/dp.php?key=0&from=${config.string("from")}&id=${config.string("id")}&api=&url=$token&jump=",
                ) ?: return@flow
                playerUrlRegex.find(page)?.groupValues?.get(1)?.unescapeJson()?.let { emit(it) }
            }
        }
    }

    /** MiFun: 播放器页面签发签名, 用它请求视频地址. */
    private object MiFun : SitePlayer() {
        private val playerRegex = Regex("""["'](https?://[^"']+/player/)\?url=["']\s*\+\s*player_\w+\.url""")
        private val urlRegex = Regex("""const\s+Url\s*=\s*"([^"]+)"""")
        private val signRegex = Regex("""const\s+Sign\s*=\s*"([^"]+)"""")

        override fun videoUrls(html: String, fetch: suspend (String) -> String?): Flow<String>? {
            val player = playerRegex.find(html)?.groupValues?.get(1) ?: return null
            val token = playerConfigRegex.find(html)?.groupValues?.get(1)?.parseJsonObject()?.string("url")
                ?: return emptyFlow()
            return flow {
                val page = fetch("$player?url=$token") ?: return@flow
                val url = urlRegex.find(page)?.groupValues?.get(1) ?: return@flow
                val sign = signRegex.find(page)?.groupValues?.get(1) ?: return@flow
                val result = fetch("${player}api.php?url=$url&sign=$sign")?.parseJsonObject() ?: return@flow
                // 失败时也有地址, 内容是提示视频
                if (result.string("code") == "200") result.string("url")?.let { emit(it) }
            }
        }
    }

    companion object {
        private val all get() = listOf(Senfun, Dilidili, Mute, MiFun)

        /** @return 不是支持的网站时为 `null` */
        fun videoUrls(html: String, fetch: suspend (url: String) -> String?): Flow<String>? =
            all.firstNotNullOfOrNull { it.videoUrls(html, fetch) }
    }
}

private fun String.parseJsonObject(): JsonObject? = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: SerializationException) {
    null
}

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
