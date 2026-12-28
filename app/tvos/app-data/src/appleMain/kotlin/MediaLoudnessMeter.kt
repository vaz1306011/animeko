/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */
package me.him188.ani.app.domain.media.loudness

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.io.IOException
import me.him188.ani.app.domain.foundation.HttpClientProvider
import me.him188.ani.app.domain.foundation.getForVideo
import me.him188.ani.app.domain.foundation.videoHeaders
import me.him188.ani.app.domain.media.hls.BACKGROUND_PRIORITY
import me.him188.ani.app.domain.media.hls.hasM3u8Path
import me.him188.ani.app.domain.media.hls.resolveHlsUri
import me.him188.ani.utils.coroutines.IO_
import me.him188.ani.utils.httpdownloader.m3u.DefaultM3u8Parser
import me.him188.ani.utils.httpdownloader.m3u.M3u8Playlist
import me.him188.ani.utils.httpdownloader.m3u.MediaSegmentEncryption
import org.openani.mediamp.source.UriMediaData
import platform.AudioToolbox.kAudioFileMPEG4Type
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCDecrypt
import platform.CoreCrypto.kCCOptionPKCS7Padding
import platform.CoreCrypto.kCCSuccess

/**
 * 估计视频的整体响度.
 *
 * 只下载并解码均匀分布的 [SAMPLE_COUNT] 段声音. 支持 MP4 和点播 HLS (TS 和 fMP4, 包括 AES-128 加密).
 */
class MediaLoudnessMeter(
    private val httpClientProvider: HttpClientProvider,
) {
    /**
     * 先返回大致的响度, 之后返回更准确的. 单位为 LUFS. 没有声音时不返回. 无法读取或不支持时抛出异常.
     *
     * @param beforeSample 下载每一段之前调用, 可以挂起以避免与播放器争用网络
     */
    fun measure(data: UriMediaData, beforeSample: suspend () -> Unit): Flow<Double> = flow {
        httpClientProvider.getForVideo().use {
            val request = Requests(this, data.headers)
            val accumulator = LoudnessAccumulator()
            beforeSample()
            val sample = if (data.uri.hasM3u8Path()) {
                hlsSampler(request, data.uri, accumulator)
            } else {
                mp4Sampler(request, data.uri, accumulator)
            }
            try {
                SAMPLE_ORDER.forEachIndexed { index, position ->
                    if (index > 0) beforeSample()
                    sample.addSample((position + 0.5) / SAMPLE_COUNT)
                    if (index + 1 in REPORT_COUNTS) accumulator.loudness()?.let { emit(it) }
                }
            } finally {
                sample.close()
            }
        }
    }.flowOn(Dispatchers.IO_)

    private class Requests(private val client: HttpClient, private val videoHeaders: Map<String, String>) {
        suspend fun get(uri: String, range: LongRange? = null): HttpResponse {
            val response = client.get(uri) {
                videoHeaders(videoHeaders)
                header("Priority", BACKGROUND_PRIORITY)
                if (range != null) header(HttpHeaders.Range, "bytes=${range.first}-${range.last}")
            }
            if (!response.status.isSuccess()) throw IOException("Remote returned ${response.status} for $uri")
            return response
        }
    }

    private interface Sampler : AutoCloseable {
        /** @param position 在整个视频中的位置, 范围为 `0..1` */
        suspend fun addSample(position: Double)
        override fun close() {}
    }

    // region MP4

    private suspend fun mp4Sampler(request: Requests, uri: String, accumulator: LoudnessAccumulator): Sampler {
        val source = HttpByteSource(request, uri, currentCoroutineContext().job).apply { open() }
        val decoder = AudioFileDecoder(source, kAudioFileMPEG4Type)
        return object : Sampler {
            private val duration = decoder.durationSeconds()

            override suspend fun addSample(position: Double) {
                currentCoroutineContext().ensureActive()
                decoder.seek((duration * position - SAMPLE_SECONDS / 2).coerceAtLeast(0.0))
                decoder.decode(accumulator, SAMPLE_SECONDS)
            }

            override fun close() = decoder.close()
        }
    }

    /** 分块读取, 并保留最近使用的. [job] 取消时停止读取. */
    private class HttpByteSource(
        private val request: Requests,
        private val uri: String,
        private val job: Job,
    ) : BlockingByteSource {
        override var size = 0L
            private set
        private val blocks = LinkedHashMap<Long, ByteArray>()

        suspend fun open() {
            // 不支持 Range 的服务器会返回整个视频, 因此不能读取内容
            val response = request.get(uri, 0L..0L)
            size = response.headers[HttpHeaders.ContentRange]?.substringAfterLast('/')?.toLongOrNull()
                ?.takeIf { response.status == HttpStatusCode.PartialContent }
                ?: throw IOException("Range is not supported")
        }

        override fun read(offset: Long): Pair<ByteArray, Int> {
            val index = offset / BLOCK_SIZE
            val block = blocks.remove(index) ?: runBlocking(job) {
                val start = index * BLOCK_SIZE
                val range = start..<minOf(start + BLOCK_SIZE, size)
                request.get(uri, range).bodyAsBytes().also {
                    if (it.size.toLong() != range.last - range.first + 1) throw IOException("Unexpected block size")
                }
            }
            blocks[index] = block
            if (blocks.size > MAX_BLOCKS) blocks.remove(blocks.keys.first())
            return block to (offset % BLOCK_SIZE).toInt()
        }
    }

    // endregion

    // region HLS

    private suspend fun hlsSampler(request: Requests, uri: String, accumulator: LoudnessAccumulator): Sampler {
        val (playlistUri, playlist) = fetchMediaPlaylist(request, uri)
        val segments = playlist.segments
        if (!playlist.isEndlist || segments.isEmpty() || segments.any { it.byteRange != null }) {
            throw IOException("Unsupported playlist")
        }
        val duration = segments.sumOf { it.duration.toDouble() }
        val initialization = playlist.tags["#EXT-X-MAP"]?.let { tag ->
            val mapUri = uriAttributeRegex.find(tag)?.groupValues?.get(1) ?: throw IOException("Invalid EXT-X-MAP")
            request.get(resolveHlsUri(playlistUri, mapUri)).bodyAsBytes()
        }
        val keys = mutableMapOf<String, ByteArray>()
        // 分片较长时, 相邻的位置可能在同一个分片中
        val added = mutableSetOf<Int>()

        suspend fun download(index: Int): ByteArray {
            val segment = segments[index]
            val bytes = request.get(segment.uri).bodyAsBytes()
            val encryption = segment.encryption ?: return bytes
            if (encryption.method != "AES-128") throw IOException("Unsupported encryption ${encryption.method}")
            val key = keys.getOrPut(encryption.uri) { request.get(encryption.uri).bodyAsBytes() }
            return decryptAes128(bytes, key, encryption.initializationVector(playlist.mediaSequence.toLong() + index))
        }

        return object : Sampler {
            override suspend fun addSample(position: Double) {
                var end = 0.0
                var index = segments.indexOfFirst {
                    end += it.duration
                    end >= duration * position
                }.coerceAtLeast(0)
                var seconds = 0.0
                while (seconds < MIN_HLS_SAMPLE_SECONDS && index < segments.size && added.add(index)) {
                    val bytes = download(index)
                    val audio = if (initialization != null) {
                        TsAudio(kAudioFileMPEG4Type, initialization + bytes)
                    } else {
                        extractTsAudio(bytes) ?: throw IOException("No supported audio in segment $index")
                    }
                    AudioFileDecoder(MemoryByteSource(audio.bytes), audio.fileType).use { it.decode(accumulator) }
                    seconds += segments[index].duration
                    index++
                }
            }
        }
    }

    /** 各个视频流的声音相同, 因此使用码率最低的. 返回重定向后的地址. */
    private suspend fun fetchMediaPlaylist(
        request: Requests,
        uri: String,
    ): Pair<String, M3u8Playlist.MediaPlaylist> {
        var current = uri
        repeat(2) {
            val response = request.get(current)
            val base = response.request.url.toString()
            when (val playlist = DefaultM3u8Parser.parse(response.bodyAsText(), base)) {
                is M3u8Playlist.MediaPlaylist -> return base to playlist
                is M3u8Playlist.MasterPlaylist -> current = playlist.variants.minBy { it.bandwidth }.uri
            }
        }
        throw IOException("Nested master playlist")
    }

    // endregion

    private companion object {
        private const val SAMPLE_COUNT = 12

        /** 每一段的位置. 前 3 段, 前 6 段和全部都均匀分布 */
        private val SAMPLE_ORDER = listOf(2, 6, 10, 0, 4, 8, 1, 3, 5, 7, 9, 11)
        private val REPORT_COUNTS = setOf(3, 6, SAMPLE_COUNT)
        private const val SAMPLE_SECONDS = 4.0
        private const val MIN_HLS_SAMPLE_SECONDS = 3.0

        private const val BLOCK_SIZE = 256 * 1024
        private const val MAX_BLOCKS = 16

        private val uriAttributeRegex = Regex("""URI="([^"]+)"""")
    }
}

/** 没有指定 IV 时, 使用分片的序号 */
private fun MediaSegmentEncryption.initializationVector(sequence: Long): ByteArray {
    val hex = iv?.removePrefix("0x")?.removePrefix("0X") ?: sequence.toString(16)
    return hex.padStart(32, '0').hexToByteArray()
}

@OptIn(ExperimentalForeignApi::class)
internal fun decryptAes128(encrypted: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
    if (key.size != 16 || iv.size != 16 || encrypted.isEmpty()) throw IOException("Invalid AES-128 content")
    val result = ByteArray(encrypted.size)
    val length = memScoped {
        val moved = alloc<ULongVar>()
        val status = encrypted.usePinned { input ->
            key.usePinned { pinnedKey ->
                iv.usePinned { pinnedIv ->
                    result.usePinned { output ->
                        CCCrypt(
                            kCCDecrypt, kCCAlgorithmAES, kCCOptionPKCS7Padding,
                            pinnedKey.addressOf(0), key.size.convert(), pinnedIv.addressOf(0),
                            input.addressOf(0), encrypted.size.convert(),
                            output.addressOf(0), result.size.convert(), moved.ptr,
                        )
                    }
                }
            }
        }
        if (status != kCCSuccess) throw IOException("Failed to decrypt segment, status=$status")
        moved.value.toInt()
    }
    return result.copyOf(length)
}
