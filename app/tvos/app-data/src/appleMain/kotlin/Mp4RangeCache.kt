/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.TimeSource

/**
 * 用 [ParallelRangeCache] 下载 MP4, 并处理 MP4 特有的内容. 不再使用时必须 [close].
 *
 * 索引 (`moov`) 可能位于文件末尾, 播放器要先读到它才能开始播放, 因此打开时就下载.
 *
 * 打开视频时, 系统播放界面会读取视频中间的一帧, 2 秒内没有得到结果就会在这次播放中关闭拖动进度条时的预览.
 * 播放器同时还会读取播放位置附近的几个小段, 预览要等它们完成. 因此索引下载后就同时下载这一帧和开始播放的位置,
 * 见 [awaitMiddlePreview]. 其他预览画面也有相同的时间限制, 等待过久时通知 [slowReadMonitor].
 *
 * 读取到的索引中, AVFoundation 不支持的视频标记会被替换, 见 [Mp4VideoTag].
 */
internal class Mp4RangeCache(
    httpClientProvider: HttpClientProvider,
    private val uri: String,
    private val headers: Map<String, String>,
    private val slowReadMonitor: SlowReadMonitor,
) : AutoCloseable {
    private val connections = VideoConnections(httpClientProvider)
    private val cache = ParallelRangeCache(connections, uri, headers).apply {
        invokeOnClosed { connections.close() }
    }

    /** [playerWaits] 和 [pendingMiddlePreview] 只在此 scope 的单线程 dispatcher 中访问 */
    private val stateDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + stateDispatcher)

    private val createdAt = TimeSource.Monotonic.markNow()
    private val playerWaits = ReadWaits()
    private var middlePreview: Deferred<LongRange?>? = null

    /** 播放器还没有读完的中间的预览画面. 没有这个画面或已经读完时为 `null` */
    private var pendingMiddlePreview: LongRange? = null

    private var fileSize = 0L

    /** 索引的位置. 未知时为 `null` */
    private var indexOffset: Long? = null
    private val videoTagsMutex = Mutex()
    private var videoTags: List<Mp4VideoTag>? = null

    /**
     * 开始下载, 返回文件大小. 服务器不支持 Range, 或文件不是 MP4 时返回 `null`. 下载失败时抛出异常.
     *
     * @param startPositionMillis 开始播放的位置
     */
    suspend fun open(startPositionMillis: Long): Long? {
        val size = cache.open() ?: return null
        scope.launch { connections.connectForUrgentReads(uri, headers) }
        if (size < 8 || cache.readBytes(4, 4).decodeToString() != "ftyp") return null
        fileSize = size
        val offset = findIndexOffset(size, cache::readBytes) ?: return size
        indexOffset = offset
        if (size - offset <= MAX_INDEX_SIZE) cache.prioritize(listOf(offset..<size))
        middlePreview = scope.async { downloadInitialFrames(offset, size, startPositionMillis) }
        return size
    }

    /** 等待视频中间的预览画面下载完成. 没有这个画面或下载失败时直接返回. 必须在 [open] 之后调用. */
    suspend fun awaitMiddlePreview() {
        val frame = middlePreview?.await() ?: return
        try {
            cache.read(frame) { _, _, _ -> }
        } catch (e: IOException) {
            // 只影响预览
            logger.warn(e) { "Failed to download the middle preview" }
        }
    }

    /** 下载视频中间的预览画面和开始播放的位置, 不等待完成. 返回预览画面的范围 */
    private suspend fun downloadInitialFrames(indexOffset: Long, size: Long, startPositionMillis: Long): LongRange? {
        try {
            val track = findVideoTrack(indexOffset, size, cache::readBytes) ?: return null
            val preview = track.middlePreviewFrame()
            pendingMiddlePreview = preview
            val start = if (startPositionMillis > 0) track.keyFrameBefore(startPositionMillis) else null
            cache.prioritize(listOfNotNull(preview, start))
            return preview
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.warn(e) { "Failed to find key frames" }
            return null
        }
    }

    /**
     * 与 [ParallelRangeCache.read] 相同, 但替换其中的视频标记.
     *
     * @param isBackground 播放不依赖的读取, 例如预载下一集
     */
    suspend fun read(
        range: LongRange,
        isBackground: Boolean = false,
        write: suspend (bytes: ByteArray, offset: Int, length: Int) -> Unit,
    ) {
        var position = range.first
        cache.read(range, isBackground, if (isBackground) null else PlayerReadListener()) { bytes, offset, length ->
            val start = position
            position += length
            val index = indexOffset
            val tags = if (index == null || position <= index) emptyList() else {
                getVideoTags(index).filter { it.offset < position && it.offset + Mp4VideoTag.SIZE > start }
            }
            if (tags.isEmpty()) {
                write(bytes, offset, length)
            } else {
                val replaced = bytes.copyOfRange(offset, offset + length)
                tags.forEach { it.replaceIn(replaced, start) }
                write(replaced, 0, length)
            }
        }
    }

    /** 替换视频标记后, 播放器能否解码. 需要等待索引下载. 必须在 [open] 之后调用. */
    suspend fun isVideoDecodable(): Boolean =
        indexOffset?.let { index -> getVideoTags(index).all { it.hasParameterSets } } ?: true

    /** 失败时不保存结果, 播放器重新请求时会再次查找 */
    private suspend fun getVideoTags(indexOffset: Long): List<Mp4VideoTag> = videoTagsMutex.withLock {
        videoTags ?: findVideoTags(indexOffset, fileSize, cache::readBytes).also { tags ->
            for (tag in tags) logger.info { "Replacing video tag with ${tag.replacement} at ${tag.offset}" }
            videoTags = tags
        }
    }

    /** 播放器的一次读取. 等待过久时通知 [slowReadMonitor] */
    private inner class PlayerReadListener : ParallelRangeCache.ReadListener {
        private val startedAt = TimeSource.Monotonic.markNow()
        private var timeout: Job? = null

        override suspend fun onWaitBegin() {
            // 持续较久的是播放的内容, 播放器经常等待它之后的部分
            if (startedAt.elapsedNow() >= ReadWaits.WINDOW) return
            withContext(stateDispatcher) {
                playerWaits.begin(createdAt.elapsedNow())
                // 播放器放弃读取后, 要到写入时才能发现, 因此不能只在等待结束时检查
                timeout = scope.launch {
                    delay(ReadWaits.SLOW_WAIT)
                    reportSlowRead()
                }
            }
        }

        override suspend fun onWaitEnd() = withContext(stateDispatcher) {
            val timeout = timeout ?: return@withContext
            this@PlayerReadListener.timeout = null
            timeout.cancel()
            val now = createdAt.elapsedNow()
            playerWaits.end(now)
            if (playerWaits.isSlow(now)) reportSlowRead()
        }

        override suspend fun onRead(range: LongRange) = withContext(stateDispatcher) {
            val pending = pendingMiddlePreview
            if (pending != null && pending.last in range) pendingMiddlePreview = null
        }
    }

    private fun reportSlowRead() {
        slowReadMonitor.report(SlowRead(isOpeningPreviewPending = pendingMiddlePreview != null))
    }

    override fun close() {
        scope.cancel()
        cache.close()
    }

    private companion object {
        private val logger = logger<Mp4RangeCache>()
        private const val MAX_INDEX_SIZE = 8 * 1024 * 1024
    }
}
