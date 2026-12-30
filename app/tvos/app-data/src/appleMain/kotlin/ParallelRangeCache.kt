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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.getForVideo
import me.him188.ani.app.domain.foundation.videoHeaders
import me.him188.ani.utils.ktor.ScopedHttpClient
import me.him188.ani.utils.ktor.UnsafeScopedHttpClientApi
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * 把远端文件分块下载到内存, 同时使用多个连接, 并保留最近使用的分块. 不再使用时必须 [close].
 *
 * 服务器限制的是每个连接的速度. 同一个 client 的请求会共用一个 HTTP/2 连接, 因此每个 [Connection] 使用不同的 client.
 *
 * 下载的优先级从高到低为: 正在读取的分块, MP4 的索引 (`moov`), 视频中间的预览画面和开始播放的位置,
 * 后台读取的分块, 读取位置之后的分块.
 * 索引可能位于文件末尾, 播放器要先读到它才能开始播放, 因此打开时就下载.
 *
 * 打开视频时, 系统播放界面会读取视频中间的一帧, 2 秒内没有得到结果就会在这次播放中关闭拖动进度条时的预览.
 * 播放器同时还会读取播放位置附近的几个小段, 预览要等它们完成. 因此索引下载后就同时下载这一帧和开始播放的位置,
 * 见 [awaitMiddlePreview].
 *
 * 其他预览画面也有相同的时间限制. 正在读取的分块优先使用单独的连接, 不与提前的下载竞争,
 * 并且从分块中间开始读取时, 先下载读取位置之后的部分, 需要时才下载之前的部分. 正在读取的分块下载较慢时,
 * 用另一个连接同时下载剩余的部分.
 *
 * 读取到的索引中, AVFoundation 不支持的视频标记会被替换, 见 [Mp4VideoTag].
 */
@OptIn(UnsafeScopedHttpClientApi::class)
internal class ParallelRangeCache(
    httpClientProvider: HttpClientProvider,
    private val uri: String,
    private val headers: Map<String, String>,
    private val slowReadMonitor: SlowReadMonitor,
) : AutoCloseable {
    private class Chunk(origin: Int) {
        val data = ByteArray(CHUNK_SIZE)

        /** 已经下载的部分. 失败时为 `null` */
        val progress = MutableStateFlow<ChunkProgress?>(ChunkProgress(origin))
        var job: Job? = null

        /** 开始下载时正在读取. 不计入 [MAX_DOWNLOADS] */
        var isUrgent = false
        val isDownloading get() = job?.isActive == true
    }

    /**
     * @param isShort 只读取一小段, 不代表播放位置. 例如播放器检查服务器, 读取预览画面
     * @param isBackground 播放不依赖的读取, 见 [read]
     */
    private class Reader(val start: Long, var position: Long, val isShort: Boolean, val isBackground: Boolean)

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

    /** 只用于正在读取的分块 */
    private val urgentConnection =
        Connection(httpClientProvider.getForVideo(maxRequestsPerHost = MAX_DOWNLOADS + 1))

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

    /** 最近的短读取所在的分块. 播放器会连续读取相邻的小段, 因此读取结束后继续下载 */
    private val recentShortReads = ArrayDeque<Int>()

    /** 最近的后台读取所在的分块. 同样在读取结束后继续下载 */
    private var recentBackgroundRead: Int? = null
    private var indexChunks: IntRange = IntRange.EMPTY

    private val createdAt = TimeSource.Monotonic.markNow()
    private val playerWaits = ReadWaits()

    /** 视频中间的预览画面和开始播放的位置所在的分块, 以及需要的内容在其中的开始位置 */
    private var initialChunks: Map<Int, Int> = emptyMap()
    private var middlePreview: Deferred<LongRange?>? = null

    /** 播放器还没有读完的中间的预览画面. 没有这个画面或已经读完时为 `null` */
    private var pendingMiddlePreview: LongRange? = null

    /** 索引的位置. 未知时为 `null` */
    private var indexOffset: Long? = null
    private val videoTagsMutex = Mutex()
    private var videoTags: List<Mp4VideoTag>? = null

    init {
        scope.coroutineContext.job.invokeOnCompletion {
            connections.forEach { it.close() }
            urgentConnection.close()
        }
    }

    /**
     * 开始下载, 返回文件大小. 服务器不支持 Range, 或文件不是 MP4 时返回 `null`. 下载失败时抛出异常.
     *
     * @param startPositionMillis 开始播放的位置
     */
    suspend fun open(startPositionMillis: Long): Long? {
        val first = withContext(stateDispatcher) { startDownload(0, origin = 0, isUrgent = false) }
        scope.launch { connectForUrgentReads() }
        val size = openedSize.await() ?: return null
        val filled = first.progress.first { it == null || it.availableEnd(0) >= minOf(HEADER_SIZE.toLong(), size) }
            ?.availableEnd(0) ?: throw IOException("Failed to download the beginning")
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
        if (offset != null) middlePreview = scope.async { downloadInitialChunks(offset, size, startPositionMillis) }
        return size
    }

    /** 等待视频中间的预览画面下载完成. 没有这个画面或下载失败时直接返回. 必须在 [open] 之后调用. */
    suspend fun awaitMiddlePreview() {
        val frame = middlePreview?.await() ?: return
        try {
            readOriginal(frame) { _, _, _ -> }
        } catch (e: IOException) {
            // 只影响预览
            logger.warn(e) { "Failed to download the middle preview" }
        }
    }

    /** 返回视频中间的预览画面的范围 */
    private suspend fun downloadInitialChunks(indexOffset: Long, size: Long, startPositionMillis: Long): LongRange? {
        try {
            val track = findVideoTrack(indexOffset, size, ::readBytes) ?: return null
            val preview = track.middlePreviewFrame()
            pendingMiddlePreview = preview
            val start = if (startPositionMillis > 0) track.keyFrameBefore(startPositionMillis) else null
            initialChunks = buildMap {
                for (frame in listOfNotNull(preview, start)) {
                    for (index in chunkIndex(frame.first)..chunkIndex(frame.last)) {
                        val origin = (frame.first - index.toLong() * CHUNK_SIZE).coerceAtLeast(0).toInt()
                        put(index, minOf(origin, get(index) ?: origin))
                    }
                }
            }
            schedule()
            return preview
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.warn(e) { "Failed to find key frames" }
            return null
        }
    }

    /**
     * 依次把 [range] 的内容交给 [write], 还没有下载的部分会等待. 下载失败时抛出 [IOException].
     *
     * @param isBackground 播放不依赖的读取, 例如预载下一集. 优先级低于播放器的读取, 并且不提前下载之后的内容
     */
    suspend fun read(
        range: LongRange,
        isBackground: Boolean = false,
        write: suspend (bytes: ByteArray, offset: Int, length: Int) -> Unit,
    ) {
        var position = range.first
        readOriginal(range, isBackground, isPlayer = !isBackground) { bytes, offset, length ->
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
        isBackground: Boolean = false,
        isPlayer: Boolean = false,
        write: suspend (bytes: ByteArray, offset: Int, length: Int) -> Unit,
    ) {
        val reader = Reader(range.first, range.first, range.last - range.first < CHUNK_SIZE, isBackground)
        val startedAt = TimeSource.Monotonic.markNow()
        withContext(stateDispatcher) {
            readers.add(reader)
            if (!reader.isShort && !isBackground) latestReader = reader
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
                val isReady = { progress: ChunkProgress? -> progress == null || progress.availableEnd(offset) > offset }
                // 持续较久的是播放的内容, 播放器经常等待它之后的部分
                val mayBePreview = isPlayer && startedAt.elapsedNow() < ReadWaits.WINDOW
                val progress = if (mayBePreview && !isReady(chunk.progress.value)) {
                    reportingSlowReads { chunk.progress.first(isReady) }
                } else {
                    chunk.progress.first(isReady)
                }
                val end = progress?.availableEnd(offset) ?: throw IOException("Failed to download chunk $index")
                val length = minOf(end - offset.toLong(), range.last - position + 1, WRITE_SIZE.toLong()).toInt()
                write(chunk.data, offset, length)
                withContext(stateDispatcher) {
                    reader.position = position + length
                    val pending = pendingMiddlePreview
                    if (isPlayer && pending != null && pending.last in position..<reader.position) {
                        pendingMiddlePreview = null
                    }
                }
            }
        } finally {
            withContext(NonCancellable + stateDispatcher) { readers.remove(reader) }
        }
    }

    /** [wait] 期间播放器等待过久时通知 [slowReadMonitor] */
    private suspend fun <T> reportingSlowReads(wait: suspend () -> T): T {
        val timeout = withContext(stateDispatcher) {
            playerWaits.begin(createdAt.elapsedNow())
            // 播放器放弃读取后, 要到写入时才能发现, 因此不能只在等待结束时检查
            scope.launch {
                delay(ReadWaits.SLOW_WAIT)
                reportSlowRead()
            }
        }
        try {
            return wait()
        } finally {
            withContext(NonCancellable + stateDispatcher) {
                timeout.cancel()
                val now = createdAt.elapsedNow()
                playerWaits.end(now)
                if (playerWaits.isSlow(now)) reportSlowRead()
            }
        }
    }

    private fun reportSlowRead() {
        slowReadMonitor.report(SlowRead(isOpeningPreviewPending = pendingMiddlePreview != null))
    }

    override fun close() {
        scope.cancel()
    }

    private fun chunkIndex(position: Long): Int = (position / CHUNK_SIZE).toInt()

    private fun chunkLength(index: Int): Int = minOf(CHUNK_SIZE.toLong(), fileSize - index.toLong() * CHUNK_SIZE).toInt()

    /** 开始下载需要的分块, 取消不再需要的下载, 并移除最久没有使用的分块. */
    private fun schedule() {
        // 同一个分块有多个读取时, 使用较长的读取
        val urgent = readers.filter { !it.isBackground }.sortedByDescending { it.isShort }
            .associateBy { chunkIndex(it.position) }
        val background = readers.filter { it.isBackground }.map { chunkIndex(it.position) }
        background.lastOrNull()?.let { recentBackgroundRead = it }
        for ((index, reader) in urgent) {
            if (!reader.isShort) continue
            recentShortReads.remove(index)
            recentShortReads.addLast(index)
            if (recentShortReads.size > MAX_RECENT_SHORT_READS) recentShortReads.removeFirst()
        }
        val wanted = LinkedHashSet(urgent.keys)
        // 播放器总是从文件开头开始读取
        if (latestReader == null) wanted.add(0)
        wanted.addAll(indexChunks)
        wanted.addAll(initialChunks.keys)
        wanted.addAll(background)
        latestReader?.let { reader ->
            val current = chunkIndex(reader.position)
            // 开始时较少, 避免为拖动进度条时的预览画面下载大量内容
            val read = current - chunkIndex(reader.start)
            val ahead = minOf(MIN_AHEAD_CHUNKS + read * 4, MAX_AHEAD_CHUNKS)
            wanted.addAll(current..minOf(current + ahead, chunkIndex(fileSize - 1)))
        }

        for ((index, chunk) in chunks.toList()) {
            if (index in wanted || index in recentShortReads || index == recentBackgroundRead) continue
            if (!chunk.isDownloading) continue
            chunk.job?.cancel()
            chunks.remove(index)
        }
        var downloading = chunks.values.count { it.isDownloading && !it.isUrgent }
        for (index in wanted) {
            val chunk = chunks[index]
            val reader = urgent[index]
            if (chunk != null) {
                val next = chunk.progress.value?.nextPart(chunkLength(index))
                if (chunk.isDownloading || next == null) continue
                // 之前的部分不需要
                if (reader == null && index !in background && index in initialChunks && next.first < chunk.progress.value!!.origin) continue
            }
            // 正在读取的分块必须开始下载
            if (downloading >= MAX_DOWNLOADS && reader == null && index !in background) continue
            // 播放器读取的范围按 WRITE_SIZE 对齐, 可能比画面的开始位置更早
            val start = reader?.let { (it.position % CHUNK_SIZE).toInt() } ?: initialChunks[index] ?: 0
            val origin = start - start % WRITE_SIZE
            startDownload(index, origin, isUrgent = reader != null)
            if (reader == null) downloading++
        }
        val removable = chunks.keys.filter { it !in wanted }
        for (index in removable.take((chunks.size - MAX_CHUNKS).coerceAtLeast(0))) {
            chunks.remove(index)?.job?.cancel()
        }
    }

    /** 继续下载没有完成的分块. 还没有这个分块时从其中的 [origin] 开始. */
    private fun startDownload(index: Int, origin: Int, isUrgent: Boolean): Chunk {
        val chunk = chunks.getOrPut(index) { Chunk(origin) }
        chunk.isUrgent = isUrgent
        chunk.job = scope.launch {
            try {
                download(index, chunk)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                logger.warn(e) { "Failed to download chunk $index" }
                // 再次读取时重新下载
                if (chunks[index] === chunk) chunks.remove(index)
                chunk.progress.value = null
                openedSize.completeExceptionally(e)
                return@launch
            }
            // 此时 job 仍为 active, 需要先标记为完成才能开始下一个下载
            chunk.job = null
            if (fileSize > 0) schedule()
        }
        return chunk
    }

    /** 提前建立连接, 避免第一次使用时等待 */
    private suspend fun connectForUrgentReads() {
        try {
            urgentConnection.client.prepareGet(uri) {
                expectSuccess = false
                videoHeaders(this@ParallelRangeCache.headers)
                header(HttpHeaders.Range, "bytes=0-0")
            }.execute { }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.warn(e) { "Failed to connect for urgent reads" }
        }
    }

    private suspend fun download(index: Int, chunk: Chunk) {
        val candidates = if (chunk.isUrgent) listOf(urgentConnection) + connections else connections
        useConnection(candidates.minBy { it.activeDownloads }) { connection ->
            for (attempt in 1..MAX_ATTEMPTS) {
                try {
                    return downloadRemaining(connection, index, chunk)
                } catch (e: Exception) {
                    // 首个分块失败时由 open 的调用方重试
                    if (e is CancellationException || !openedSize.isCompleted || attempt == MAX_ATTEMPTS) throw e
                    delay(attempt.seconds)
                }
            }
        }
    }

    private inline fun useConnection(connection: Connection, block: (Connection) -> Unit) {
        connection.activeDownloads++
        try {
            block(connection)
        } finally {
            connection.activeDownloads--
        }
    }

    /** 从上次中断的位置继续下载, 直到分块的结尾. 之前的部分已经跳过时, 由 [schedule] 决定是否下载 */
    private suspend fun downloadRemaining(connection: Connection, index: Int, chunk: Chunk) {
        // 首个响应之前不知道文件大小
        val length = if (fileSize > 0) chunkLength(index) else CHUNK_SIZE
        val part = chunk.progress.value?.nextPart(length) ?: return
        if (fileSize == 0L) return downloadPart(connection.client, index, chunk, part)
        coroutineScope {
            val main = launch { downloadPart(connection.client, index, chunk, part) }
            do {
                val before = chunk.progress.value
                if (withTimeoutOrNull(BACKUP_INTERVAL) { main.join() } != null) return@coroutineScope
                val received = (chunk.progress.value?.size ?: 0) - (before?.size ?: 0)
            } while (received >= MIN_RECEIVED || readers.none { !it.isBackground && chunkIndex(it.position) == index })

            val remaining = chunk.progress.value?.nextPart(length)?.takeIf { it.last == part.last }
            val backup = remaining?.let {
                val other = (connections + urgentConnection).filter { it !== connection }.minBy { it.activeDownloads }
                launch {
                    try {
                        useConnection(other) { downloadPart(it.client, index, chunk, remaining) }
                        main.cancel()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        logger.warn(e) { "Failed to download chunk $index with another connection" }
                    }
                }
            }
            main.join()
            backup?.cancel()
        }
    }

    /** @param part 分块内的范围 */
    private suspend fun downloadPart(
        client: HttpClient,
        index: Int,
        chunk: Chunk,
        part: IntRange,
    ) {
        val start = index.toLong() * CHUNK_SIZE
        client.prepareGet(uri) {
            expectSuccess = false
            videoHeaders(this@ParallelRangeCache.headers)
            header(HttpHeaders.Range, "bytes=${start + part.first}-${start + part.last}")
        }.execute { response ->
            if (!openedSize.isCompleted) {
                val size = response.headers[HttpHeaders.ContentRange]?.substringAfterLast('/')?.toLongOrNull()
                    ?.takeIf { response.status == HttpStatusCode.PartialContent }
                fileSize = size ?: 0
                openedSize.complete(size)
                if (size == null) return@execute
            }
            if (response.status != HttpStatusCode.PartialContent) throw IOException("Remote returned ${response.status}")
            val end = minOf(part.last + 1, chunkLength(index))
            val channel = response.bodyAsChannel()
            var position = part.first
            while (position < end) {
                val read = channel.readAvailable(chunk.data, position, end - position)
                if (read < 0) throw IOException("Unexpected end of chunk $index")
                chunk.progress.value = chunk.progress.value?.advance(position, read)
                position += read
            }
        }
    }

    private companion object {
        private val logger = logger<ParallelRangeCache>()

        private const val CHUNK_SIZE = 512 * 1024

        /** 每次写入的最大长度, 也是播放器读取时对齐的长度 */
        private const val WRITE_SIZE = 64 * 1024
        private const val HEADER_SIZE = 4096

        /** 浏览器对每个服务器最多使用 6 个连接 */
        private const val MAX_DOWNLOADS = 4
        private const val MAX_ATTEMPTS = 3
        private const val MAX_RECENT_SHORT_READS = 2

        /** 每隔这段时间检查正在读取的分块, 收到的内容少于 [MIN_RECEIVED] 时使用另一个连接 */
        private val BACKUP_INTERVAL = 500.milliseconds
        private const val MIN_RECEIVED = CHUNK_SIZE / 2

        private const val MIN_AHEAD_CHUNKS = 4

        /** 32 MB, 码率为 2 Mbps 时约 2 分钟 */
        private const val MAX_AHEAD_CHUNKS = 64

        /** 96 MB, 包含已经播放过的部分 */
        private const val MAX_CHUNKS = 192
        private const val MAX_INDEX_SIZE = 8 * 1024 * 1024
    }
}

/**
 * 一个分块已经下载的部分. 先从 [origin] 下载到末尾, 之后才从开头下载到 [origin].
 *
 * @param tailEnd 从 [origin] 开始的部分的结尾, 不包含
 * @param headEnd 从开头开始的部分的结尾, 不包含
 */
internal data class ChunkProgress(val origin: Int, val tailEnd: Int = origin, val headEnd: Int = 0) {
    /** 已经下载的字节数 */
    val size: Int get() = tailEnd - origin + headEnd

    /** 从 [offset] 开始连续可读的结尾, 不包含. 还不能读取时不大于 [offset] */
    fun availableEnd(offset: Int): Int = if (offset >= origin || headEnd >= origin) tailEnd else headEnd

    /** 接下来要下载的范围. 长度为 [length] 的分块已经完成时返回 `null` */
    fun nextPart(length: Int): IntRange? = when {
        tailEnd < length -> tailEnd..<length
        headEnd < origin -> headEnd..<origin
        else -> null
    }

    /** 在 [position] 写入了 [count] 字节. 两个连接可能下载相同的部分, 因此位置可能小于已经下载的结尾. */
    fun advance(position: Int, count: Int): ChunkProgress =
        if (position >= origin) copy(tailEnd = maxOf(tailEnd, position + count))
        else copy(headEnd = maxOf(headEnd, position + count))
}
