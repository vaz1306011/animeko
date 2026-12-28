/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

/** 读取文件中从 `offset` 开始的 `length` 字节 */
internal typealias Mp4Reader = suspend (offset: Long, length: Int) -> ByteArray

/**
 * AVFoundation 不支持的视频标记, 以及可以代替它的标记.
 *
 * HEVC 在 MP4 中有 `hvc1` 和 `hev1` 两种标记, 区别只在于 `hev1` 允许把解码参数也放在视频数据中.
 * AVFoundation 只支持 `hvc1`, 遇到 `hev1` 时只播放声音而没有画面. 编码器通常在两处都写入解码参数,
 * 因此直接换成 `hvc1` 就可以播放. 杜比视界的 `dvhe` 和 `dvh1` 与此相同. HLS 的分片没有这个限制.
 */
private val replacements = mapOf("hev1" to "hvc1", "dvhe" to "dvh1")

/**
 * 需要替换的视频标记.
 *
 * @property offset 标记在文件中的位置
 * @property replacement 替换后的标记
 * @property hasParameterSets 索引中是否有解码参数. 没有时替换后也不能播放
 */
internal class Mp4VideoTag(val offset: Long, val replacement: String, val hasParameterSets: Boolean) {
    /** 替换 [bytes] 中的标记. [start] 为 [bytes] 在文件中的位置. */
    fun replaceIn(bytes: ByteArray, start: Long) {
        replacement.encodeToByteArray().forEachIndexed { i, byte ->
            val target = offset + i - start
            if (target in bytes.indices) bytes[target.toInt()] = byte
        }
    }

    companion object {
        const val SIZE = 4
    }
}

internal fun ByteArray.readUInt(offset: Int, bytes: Int): Long =
    (0..<bytes).fold(0L) { value, i -> (value shl 8) or (this[offset + i].toLong() and 0xFF) }

/** 依次访问 [start] 到 [end] 中的 box, 不包含嵌套的 box */
internal suspend fun visitMp4Boxes(
    start: Long,
    end: Long,
    read: Mp4Reader,
    onBox: suspend (type: String, contentStart: Long, end: Long) -> Unit,
) {
    var offset = start
    while (offset + 8 <= end) {
        val header = read(offset, minOf(16, end - offset).toInt())
        var size = header.readUInt(0, 4)
        var headerSize = 8
        when (size) {
            // 直到文件末尾
            0L -> size = end - offset
            1L -> {
                if (header.size < 16) return
                size = header.readUInt(8, 8)
                headerSize = 16
            }
        }
        if (size < headerSize || size > end - offset) return
        onBox(header.decodeToString(4, 8), offset + headerSize, offset + size)
        offset += size
    }
}

/**
 * 查找 MP4 索引的位置. 无法确定时返回 `null`.
 *
 * MP4 由连续的 box 组成, 每个 box 以 4 字节的长度和 4 字节的类型开头. 索引要么在媒体数据 (`mdat`) 之前, 要么在它之后.
 */
internal suspend fun findIndexOffset(fileSize: Long, read: Mp4Reader): Long? {
    var offset = 0L
    while (offset + 16 <= fileSize) {
        val header = read(offset, 16)
        var size = header.readUInt(0, 4)
        val type = header.decodeToString(4, 8)
        if (type == "moov") return offset
        if (size == 1L) size = header.readUInt(8, 8)
        if (size < 8 || size > fileSize - offset) return null
        offset += size
        if (type == "mdat") return offset.takeIf { it < fileSize }
    }
    return null
}

/**
 * 查找索引中需要替换的视频标记.
 *
 * @param indexOffset 见 [findIndexOffset]
 */
internal suspend fun findVideoTags(indexOffset: Long, fileSize: Long, read: Mp4Reader): List<Mp4VideoTag> {
    val result = mutableListOf<Mp4VideoTag>()

    suspend fun visitPath(start: Long, end: Long, path: List<String>) {
        visitMp4Boxes(start, end, read) { type, contentStart, contentEnd ->
            if (path.isNotEmpty()) {
                // stsd 的内容之前有版本和数量, 各 4 字节
                val skipped = if (type == "stsd") 8 else 0
                if (type == path.first()) visitPath(contentStart + skipped, contentEnd, path.drop(1))
                return@visitMp4Boxes
            }
            val replacement = replacements[type] ?: return@visitMp4Boxes
            var hasParameterSets = false
            visitMp4Boxes(contentStart + SAMPLE_ENTRY_SIZE, contentEnd, read) { child, childStart, childEnd ->
                if (child == "hvcC" && childEnd - childStart <= MAX_CONFIGURATION_SIZE) {
                    hasParameterSets = hasParameterSets(read(childStart, (childEnd - childStart).toInt()))
                }
            }
            // 类型紧接在内容之前
            result.add(Mp4VideoTag(contentStart - Mp4VideoTag.SIZE, replacement, hasParameterSets))
        }
    }

    visitPath(indexOffset, fileSize, listOf("moov", "trak", "mdia", "minf", "stbl", "stsd"))
    return result
}

/** 视频标记的内容中, 位于 `hvcC` 等 box 之前的部分 */
private const val SAMPLE_ENTRY_SIZE = 78
private const val MAX_CONFIGURATION_SIZE = 64 * 1024

/** `hvcC` 中是否有 VPS, SPS 和 PPS. 它的前 22 字节为固定的内容, 之后是参数的数组. */
private fun hasParameterSets(configuration: ByteArray): Boolean {
    if (configuration.size < 23) return false
    val types = mutableSetOf<Int>()
    var offset = 23
    repeat(configuration.readUInt(22, 1).toInt()) {
        if (offset + 3 > configuration.size) return false
        val type = configuration[offset].toInt() and 0x3F
        val count = configuration.readUInt(offset + 1, 2).toInt()
        offset += 3
        repeat(count) {
            if (offset + 2 > configuration.size) return false
            offset += 2 + configuration.readUInt(offset, 2).toInt()
        }
        if (count > 0) types.add(type)
    }
    return offset <= configuration.size && types.containsAll(listOf(32, 33, 34))
}
