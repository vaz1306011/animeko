/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.resolver

import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.ScopedHttpClientUserAgent
import me.him188.ani.app.domain.foundation.get
import me.him188.ani.app.domain.media.player.data.MediaDataProvider
import me.him188.ani.datasources.api.Media
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.UriMediaData
import kotlin.time.Duration.Companion.seconds

/**
 * 使用自动选源时已经得到的解析结果, 避免选中后再解析一次.
 *
 * 每个结果只使用一次, 因为视频地址可能有时效. 没有结果时由 [delegate] 解析.
 */
class PreparedMediaResolver(
    private val delegate: MediaResolver,
) : MediaResolver by delegate {
    private class Prepared(val mediaId: String, val provider: MediaDataProvider<MediaData>)

    private val prepared = MutableStateFlow<Prepared?>(null)

    /** 供下一次 [resolve] 同一个 [media] 时使用. 只保留最近的一个. */
    fun prepare(media: Media, provider: MediaDataProvider<MediaData>) {
        prepared.value = Prepared(media.mediaId, provider)
    }

    override suspend fun resolve(media: Media, episode: EpisodeMetadata): MediaDataProvider<MediaData> =
        prepared.getAndUpdate { null }?.takeIf { it.mediaId == media.mediaId }?.provider
            ?: delegate.resolve(media, episode)
}

/** 检查服务器能否提供视频. 只读取响应头, 不下载内容. */
class VideoAvailabilityChecker(
    private val httpClientProvider: HttpClientProvider,
) {
    suspend fun isAvailable(data: UriMediaData): Boolean = try {
        withTimeoutOrNull(TIMEOUT) {
            httpClientProvider.get(ScopedHttpClientUserAgent.BROWSER).use {
                prepareGet(data.uri) {
                    data.headers.forEach { (name, value) ->
                        headers.remove(name)
                        header(name, value)
                    }
                }.execute { response ->
                    // 失效的地址可能返回状态为 200 的错误页面
                    response.status.isSuccess() && response.contentType()?.match(ContentType.Text.Html) != true
                }
            }
        } ?: false
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.info { "Video is unavailable: ${data.uri}, $e" }
        false
    }

    private companion object {
        private val logger = logger<VideoAvailabilityChecker>()
        private val TIMEOUT = 8.seconds
    }
}
