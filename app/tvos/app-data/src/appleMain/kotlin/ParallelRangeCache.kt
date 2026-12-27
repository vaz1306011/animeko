/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.getForVideo
import me.him188.ani.app.domain.foundation.videoHeaders
import me.him188.ani.utils.ktor.ScopedHttpClient
import me.him188.ani.utils.ktor.UnsafeScopedHttpClientApi
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Duration.Companion.seconds

/**
 * 把远端文件分块下载到内存, 同时使用多个连接, 并保留最近使用的分块. 不再使用时必须 [close].
 *
 * 服务器限制的是每个连接的速度. 同一个 client 的请求会共用一个 HTTP/2 连接, 因此每个 [Connection] 使用不同的 client.
 *
 * 下载的优先级从高到低为: 正在读取的分块, MP4 的索引 (`moov`), 读取位置之后的分块.
 * 索引可能位于文件末尾, 播放器要先读到它才能开始播放, 因此打开时就下载.
 *
 * 读取到的索引中, AVFoundation 不支持的视频标记会被替换, 见 [Mp4VideoTag].
 */
@OptIn(UnsafeScopedHttpClientApi::class)
internal class ParallelRangeCache(
    httpClientProvider: HttpClientProvider,
    private val uri: String,
    private val headers: Map<String, String>,
) : AutoCloseable {
    private class Chunk {
        val data = ByteArray(CHUNK_SIZE)

        /** 已经下载的长度. 失败时为 [FAILED] */
        val filled = MutableStateFlow(0)
        var job: Job? = null
        val isDownloading get() = job?.isActive == true
    }

    private class Reader(val start: Long, var position: Long)

    private class Connection(private val scopedClient: ScopedHttpClient) {
        private val ticket = scopedClient.borrow()
        val client get() = ticket.client
        var activeDownloads = 0

        fun close() = scopedClient.returnClient(ticket)
    }

    /** [HttpClientProvider] 对相同的参数返回同一个 client, 因此使用不同的 `maxRequestsPerHost`. 它在 Apple 平台没有其他作用 */
    private val connections = List(MAX_DOWNLOADS) {
        Connection(httpClientProvider.getForVideo(maxRequestsPerHost = it + 1))
    }

    /** 以下状态都只在此 scope 的单线程 dispatcher 中访问 */
    private val stateDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + stateDispatcher)

    /** 首个响应中的文件大小. 服务器不支持 Range 时为 `null` */
    private val openedSize = CompletableDeferred<Long?>()
    private var fileSize = 0L

    /** 按最近使用的顺序排列, 最后一个为最新 */
    private val chunks = LinkedHashMap<Int, Chunk>()
    private val readers = mutableListOf<Reader>()

    /** 最近开始的读取. 播放器断开后仍然保留, 以便继续下载之后的内容 */
    private var latestReader: Reader? = null
    private var indexChunks: IntRange = IntRange.EMPTY

    /** 索引的位置. 未知时为 `null` */
    private var indexOffset: Long? = null
    private val videoTagsMutex = Mutex()
    private var videoTags: List<Mp4VideoTag>? = null

    init {
        scope.coroutineContext.job.invokeOnCompletion { connections.forEach { it.close() } }
    }

    /** 开始下载, 返回文件大小. 服务器不支持 Range, 或文件不是 MP4 时返回 `null`. 下载失败时抛出异常. */
    suspend fun open(): Long? {
        val first = withContext(stateDispatcher) { startDownload(0) }
        val size = openedSize.await() ?: return null
        val filled = first.filled.first { it >= minOf(HEADER_SIZE.toLong(), size) || it == FAILED }
        if (filled == FAILED) throw IOException("Failed to download the beginning")
        if (filled < 8 || first.data.decodeToString(4, 8) != "ftyp") return null
        val offset = findIndexOffset(size, ::readBytes)
        withContext(stateDispatcher) {
            indexOffset = offset
            // 位于开头时会随第一个分块下载
            if (offset != null && offset >= filled && size - offset <= MAX_INDEX_SIZE) {
                indexChunks = chunkIndex(offset)..chunkIndex(size - 1)
            }
            schedule()
        }
        return size
    }

    /** 依次把 [range] 的内容交给 [write], 还没有下载的部分会等待. 下载失败时抛出 [IOException]. */
    suspend fun read(range: LongRange, write: suspend (bytes: ByteArray, offset: Int, length: Int) -> Unit) {
        var position = range.first
        readOriginal(range) { bytes, offset, length ->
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
        videoTags ?: findVideoTags(indexOffset, fileSize, ::readBytes).also { tags ->
            for (tag in tags) logger.info { "Replacing video tag with ${tag.replacement} at ${tag.offset}" }
            videoTags = tags
        }
    }

    private suspend fun readBytes(offset: Long, length: Int): ByteArray {
        val result = ByteArray(length)
        var filled = 0
        readOriginal(offset..<offset + length) { bytes, start, count ->
            bytes.copyInto(result, filled, start, start + count)
            filled += count
        }
        return result
    }

    private suspend fun readOriginal(
        range: LongRange,
        write: suspend (bytes: ByteArray, offset: Int, length: Int) -> Unit,
    ) {
        val reader = Reader(range.first, range.first)
        withContext(stateDispatcher) {
            readers.add(reader)
            // 播放器会先读取几个字节来检查服务器, 不代表播放位置
            if (range.last - range.first >= CHUNK_SIZE) latestReader = reader
        }
        try {
            while (reader.position <= range.last) {
                val position = reader.position
                val index = chunkIndex(position)
                val chunk = withContext(stateDispatcher) {
                    schedule()
                    chunks.getValue(index).also {
                        chunks.remove(index)
                        chunks[index] = it
                    }
                }
                val offset = (position % CHUNK_SIZE).toInt()
                val filled = chunk.filled.first { it > offset || it == FAILED }
                if (filled == FAILED) throw IOException("Failed to download chunk $index")
                val length = minOf(filled - offset.toLong(), range.last - position + 1, WRITE_SIZE.toLong()).toInt()
                write(chunk.data, offset, length)
                withContext(stateDispatcher) { reader.position = position + length }
            }
        } finally {
            withContext(NonCancellable + stateDispatcher) { readers.remove(reader) }
        }
    }

    override fun close() {
        scope.cancel()
    }

    private fun chunkIndex(position: Long): Int = (position / CHUNK_SIZE).toInt()

    private fun chunkLength(index: Int): Int = minOf(CHUNK_SIZE.toLong(), fileSize - index.toLong() * CHUNK_SIZE).toInt()

    /** 开始下载需要的分块, 取消不再需要的下载, 并移除最久没有使用的分块. */
    private fun schedule() {
        val urgent = readers.map { chunkIndex(it.position) }.toSet()
        val wanted = LinkedHashSet(urgent)
        // 播放器总是从文件开头开始读取
        if (latestReader == null) wanted.add(0)
        wanted.addAll(indexChunks)
        latestReader?.let { reader ->
            val current = chunkIndex(reader.position)
            // 开始时较少, 避免为拖动进度条时的预览画面下载大量内容
            val read = current - chunkIndex(reader.start)
            val ahead = minOf(MIN_AHEAD_CHUNKS + read * 4, MAX_AHEAD_CHUNKS)
            wanted.addAll(current..minOf(current + ahead, chunkIndex(fileSize - 1)))
        }

        for ((index, chunk) in chunks.toList()) {
            if (index in wanted || !chunk.isDownloading) continue
            chunk.job?.cancel()
            chunks.remove(index)
        }
        var downloading = chunks.values.count { it.isDownloading }
        for (index in wanted) {
            if (index in chunks) continue
            if (downloading >= MAX_DOWNLOADS && index !in urgent) break
            startDownload(index)
            downloading++
        }
        val removable = chunks.keys.filter { it !in wanted }
        for (index in removable.take((chunks.size - MAX_CHUNKS).coerceAtLeast(0))) {
            chunks.remove(index)?.job?.cancel()
        }
    }

    private fun startDownload(index: Int): Chunk {
        val chunk = Chunk()
        chunks[index] = chunk
        chunk.job = scope.launch {
            try {
                download(index, chunk)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                logger.warn(e) { "Failed to download chunk $index" }
                // 再次读取时重新下载
                if (chunks[index] === chunk) chunks.remove(index)
                chunk.filled.value = FAILED
                openedSize.completeExceptionally(e)
                return@launch
            }
            // 此时 job 仍为 active, 需要先标记为完成才能开始下一个下载
            chunk.job = null
            if (fileSize > 0) schedule()
        }
        return chunk
    }

    private suspend fun download(index: Int, chunk: Chunk) {
        val connection = connections.minBy { it.activeDownloads }
        connection.activeDownloads++
        try {
            for (attempt in 1..MAX_ATTEMPTS) {
                try {
                    return downloadRemaining(connection.client, index, chunk)
                } catch (e: Exception) {
                    // 首个分块失败时由 open 的调用方重试
                    if (e is CancellationException || !openedSize.isCompleted || attempt == MAX_ATTEMPTS) throw e
                    delay(attempt.seconds)
                }
            }
        } finally {
            connection.activeDownloads--
        }
    }

    /** 从上次中断的位置继续下载 */
    private suspend fun downloadRemaining(client: HttpClient, index: Int, chunk: Chunk) {
        val start = index.toLong() * CHUNK_SIZE
        client.prepareGet(uri) {
            expectSuccess = false
            videoHeaders(this@ParallelRangeCache.headers)
            header(HttpHeaders.Range, "bytes=${start + chunk.filled.value}-${start + CHUNK_SIZE - 1}")
        }.execute { response ->
            if (!openedSize.isCompleted) {
                val size = response.headers[HttpHeaders.ContentRange]?.substringAfterLast('/')?.toLongOrNull()
                    ?.takeIf { response.status == HttpStatusCode.PartialContent }
                fileSize = size ?: 0
                openedSize.complete(size)
                if (size == null) return@execute
            }
            if (response.status != HttpStatusCode.PartialContent) throw IOException("Remote returned ${response.status}")
            val length = chunkLength(index)
            val channel = response.bodyAsChannel()
            while (chunk.filled.value < length) {
                val filled = chunk.filled.value
                val read = channel.readAvailable(chunk.data, filled, length - filled)
                if (read < 0) throw IOException("Unexpected end of chunk $index")
                chunk.filled.value = filled + read
            }
        }
    }

    private companion object {
        private val logger = logger<ParallelRangeCache>()

        private const val CHUNK_SIZE = 512 * 1024
        private const val WRITE_SIZE = 64 * 1024
        private const val HEADER_SIZE = 4096
        private const val FAILED = -1

        /** 浏览器对每个服务器最多使用 6 个连接 */
        private const val MAX_DOWNLOADS = 4
        private const val MAX_ATTEMPTS = 3

        private const val MIN_AHEAD_CHUNKS = 4

        /** 32 MB, 码率为 2 Mbps 时约 2 分钟 */
        private const val MAX_AHEAD_CHUNKS = 64

        /** 96 MB, 包含已经播放过的部分 */
        private const val MAX_CHUNKS = 192
        private const val MAX_INDEX_SIZE = 8 * 1024 * 1024
    }
}
