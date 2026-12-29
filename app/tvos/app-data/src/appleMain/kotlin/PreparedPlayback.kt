/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */


package me.him188.ani.app.domain.media.resolver

import io.ktor.client.request.prepareGet
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.data.models.preference.HlsAdFilteringMode
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.getForVideo
import me.him188.ani.app.domain.foundation.videoHeaders
import me.him188.ani.app.domain.media.hls.HlsPlaybackOptions
import me.him188.ani.app.domain.media.hls.HlsPlaybackPreparer
import me.him188.ani.app.domain.media.hls.HlsPlaybackPreparerResult
import me.him188.ani.app.domain.media.hls.PreloadableSession
import me.him188.ani.app.domain.media.player.data.MediaDataProvider
import me.him188.ani.app.domain.mediasource.MediaSourceTags
import me.him188.ani.app.domain.mediasource.instance.GetMediaSourceInstancesUseCase
import me.him188.ani.app.domain.settings.GetVideoScaffoldConfigUseCase
import me.him188.ani.datasources.api.Media
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.UriMediaData
import kotlin.time.Duration.Companion.seconds

/** 已经解析, 并且可以立即交给播放器的资源. 没有用于播放时必须 [close]. */
class PreparedPlayback internal constructor(
    val media: Media,
    internal val provider: MediaDataProvider<MediaData>,
    internal val video: Video?,
    internal val startPositionMillis: Long,
) : AutoCloseable {
    internal class Video(
        val source: UriMediaData,
        val options: HlsPlaybackOptions,
        val result: HlsPlaybackPreparerResult,
    )

    /** 解析失败的原因是资源本身, 换一种方式选择也无法播放 */
    class UnresolvableException(cause: Throwable?) : Exception(cause)

    /** 提前下载开头的一段视频. 失败时不影响播放. */
    suspend fun preload() {
        val session = video?.result?.session as? PreloadableSession ?: return
        try {
            session.preload(startPositionMillis)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "Failed to preload ${media.mediaId}: $e" }
        }
    }

    override fun close() {
        video?.result?.session?.close()
    }

    private companion object {
        private val logger = logger<PreparedPlayback>()
    }
}

/**
 * 在播放器需要之前准备资源, 并把结果交给播放器, 避免重复解析和请求.
 *
 * 播放时先后使用 [resolver] 和 [preparer]. 对于 [handOff] 的资源它们直接返回准备好的结果, 每个结果只使用一次.
 */
class PlaybackPreparation(
    private val resolverDelegate: MediaResolver,
    private val preparerDelegate: HlsPlaybackPreparer,
    private val httpClientProvider: HttpClientProvider,
    private val getConfig: GetVideoScaffoldConfigUseCase,
    private val getSourceInstances: GetMediaSourceInstancesUseCase,
) {
    /** @param isResolved 是否已经由 [resolver] 返回, 正在等待 [preparer] */
    private class HandedOff(val playback: PreparedPlayback, val isResolved: Boolean)

    private val handedOff = MutableStateFlow<HandedOff?>(null)

    /**
     * 解析 [media], 并取得播放列表或视频的开头.
     *
     * @return 服务器无法提供视频时为 `null`
     * @throws PreparedPlayback.UnresolvableException 无法得到视频地址, 或播放器不支持此视频
     */
    suspend fun prepare(media: Media, episode: EpisodeMetadata, startPositionMillis: Long): PreparedPlayback? {
        if (!resolverDelegate.supports(media)) throw PreparedPlayback.UnresolvableException(null)
        val provider = try {
            resolverDelegate.resolve(media, episode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn { "Failed to resolve ${media.mediaId}: $e" }
            throw PreparedPlayback.UnresolvableException(e)
        }
        // 其他类型的资源打开时可能有副作用
        if (provider !is HttpStreamingMediaDataProvider) return PreparedPlayback(media, provider, null, startPositionMillis)

        val data = coroutineScope { provider.open(this) }
        val options = createOptions(media.mediaSourceId)
        val result = try {
            preparerDelegate.prepare(data, options, startPositionMillis.takeIf { it > 0 })
        } catch (e: MediaSourceOpenException) {
            logger.warn { "Failed to open ${media.mediaId}: $e" }
            throw PreparedPlayback.UnresolvableException(e)
        }
        // 准备失败时没有 session, 但也可能只是不需要代理
        if (result.session == null && !isAvailable(data)) return null
        return PreparedPlayback(media, provider, PreparedPlayback.Video(data, options, result), startPositionMillis)
    }

    /** 供接下来播放 [playback] 的资源时使用. */
    fun handOff(playback: PreparedPlayback) {
        handedOff.getAndUpdate { HandedOff(playback, isResolved = false) }?.playback?.close()
    }

    /** 关闭没有使用的结果. */
    fun clear() {
        handedOff.getAndUpdate { null }?.playback?.close()
    }

    val resolver: MediaResolver = object : MediaResolver by resolverDelegate {
        override suspend fun resolve(media: Media, episode: EpisodeMetadata): MediaDataProvider<MediaData> {
            val current = handedOff.value
            if (current == null || current.isResolved) return resolverDelegate.resolve(media, episode)
            val playback = current.playback
            val isMatched = playback.media.mediaId == media.mediaId
            // 失败时说明它已经由 clear 或 handOff 关闭
            if (handedOff.compareAndSet(current, if (isMatched) HandedOff(playback, isResolved = true) else null)) {
                if (isMatched) return playback.provider
                playback.close()
            }
            return resolverDelegate.resolve(media, episode)
        }
    }

    val preparer: HlsPlaybackPreparer = object : HlsPlaybackPreparer {
        override suspend fun prepare(
            data: UriMediaData,
            options: HlsPlaybackOptions,
            startPositionHintMillis: Long?,
        ): HlsPlaybackPreparerResult {
            val current = handedOff.value?.takeIf { it.isResolved }
            val playback = current?.takeIf { handedOff.compareAndSet(it, null) }?.playback
            val video = playback?.video
            if (video != null && video.source.uri == data.uri && video.source.headers == data.headers &&
                video.options == options && playback.startPositionMillis == (startPositionHintMillis ?: 0)
            ) return video.result
            playback?.close()
            return preparerDelegate.prepare(data, options, startPositionHintMillis)
        }
    }

    /** 必须与上游的 `PlayerSession` 相同, 否则播放时无法使用准备好的结果 */
    private suspend fun createOptions(mediaSourceId: String): HlsPlaybackOptions {
        val config = getConfig().first()
        return HlsPlaybackOptions(
            filterSegments = when (config.effectiveHlsAdFilteringMode) {
                HlsAdFilteringMode.ALL -> true
                HlsAdFilteringMode.SMART -> MediaSourceTags.HLS_ADS in getSourceInstances().first()
                    .find { it.mediaSourceId == mediaSourceId }?.config?.tags.orEmpty()

                HlsAdFilteringMode.OFF -> false
            },
            proxySegments = config.autoSkipOpEd,
        )
    }

    /** 只读取响应头, 不下载内容. */
    private suspend fun isAvailable(data: UriMediaData): Boolean = try {
        withTimeoutOrNull(TIMEOUT) {
            httpClientProvider.getForVideo().use {
                prepareGet(data.uri) { videoHeaders(data.headers) }.execute { response ->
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
        private val logger = logger<PlaybackPreparation>()
        private val TIMEOUT = 8.seconds
    }
}
