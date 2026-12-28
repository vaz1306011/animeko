/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import kotlin.math.abs

private const val PREVIEW_INTERVAL_SECONDS = 10L

/** 视频轨的索引, 用于查找关键帧在文件中的范围. 各个表的内容以 4 字节的版本开头, 之后通常是 4 字节的数量. */
internal class Mp4VideoTrack(
    private val timescale: Long,
    private val duration: Long,
    private val fileSize: Long,
    private val sampleDurations: ByteArray,
    private val syncSamples: ByteArray?,
    private val sampleSizes: ByteArray,
    private val samplesPerChunk: ByteArray,
    private val chunkOffsets: ByteArray,
    private val chunkOffsetSize: Int,
) {
    private val sampleCount = sampleSizes.readUInt(8, 4)

    private fun sizeOf(sample: Long): Long =
        sampleSizes.readUInt(4, 4).takeIf { it > 0 } ?: sampleSizes.readUInt((12 + sample * 4).toInt(), 4)

    private val previewInterval = PREVIEW_INTERVAL_SECONDS * timescale

    /**
     * 系统播放界面打开视频时会读取的关键帧. 索引无效时返回 `null`.
     *
     * 系统每隔 [PREVIEW_INTERVAL_SECONDS] 秒取一帧作为拖动进度条时的预览, 从最接近视频中间的一帧开始.
     */
    fun middlePreviewFrame(): LongRange? {
        if (previewInterval <= 0) return null
        return previewFrameAt((duration / 2 + previewInterval / 2) / previewInterval * previewInterval)
    }

    /** 系统使用最接近 [time] 的关键帧 */
    private fun previewFrameAt(time: Long): LongRange? {
        val target = sampleAt(time)
        return rangeOf(keyFrames().minByOrNull { abs(it - target) } ?: target)
    }

    /** 从 [positionMillis] 开始播放时, 首先需要解码的关键帧. 索引无效时返回 `null`. */
    fun keyFrameBefore(positionMillis: Long): LongRange? {
        val target = sampleAt(positionMillis * timescale / 1000)
        return rangeOf(if (syncSamples == null) target else keyFrames().lastOrNull { it <= target } ?: return null)
    }

    /** 关键帧的序号, 从 0 开始. 所有帧都是关键帧时为空 */
    private fun keyFrames(): Sequence<Long> {
        val samples = syncSamples ?: return emptySequence()
        return (0..<samples.readUInt(4, 4).toInt()).asSequence().map { samples.readUInt(8 + it * 4, 4) - 1 }
    }

    private fun sampleAt(time: Long): Long {
        var sample = 0L
        var remaining = time
        for (i in 0..<sampleDurations.readUInt(4, 4).toInt()) {
            val count = sampleDurations.readUInt(8 + i * 8, 4)
            val duration = sampleDurations.readUInt(12 + i * 8, 4)
            if (remaining < count * duration) return sample + remaining / duration
            sample += count
            remaining -= count * duration
        }
        return (sample - 1).coerceAtLeast(0)
    }

    /** [sample] 在文件中的范围. 多个连续的帧组成一个块, 索引只记录每个块的位置. */
    private fun rangeOf(sample: Long): LongRange? {
        if (sample !in 0..<sampleCount) return null
        val entries = samplesPerChunk.readUInt(4, 4).toInt()
        val chunkCount = chunkOffsets.readUInt(4, 4)
        var firstSample = 0L
        for (i in 0..<entries) {
            val firstChunk = samplesPerChunk.readUInt(8 + i * 12, 4) - 1
            val endChunk = if (i + 1 < entries) samplesPerChunk.readUInt(8 + (i + 1) * 12, 4) - 1 else chunkCount
            val perChunk = samplesPerChunk.readUInt(12 + i * 12, 4)
            if (perChunk == 0L) return null
            val chunk = firstChunk + (sample - firstSample) / perChunk
            if (chunk < endChunk) {
                val firstInChunk = sample - (sample - firstSample) % perChunk
                val start = chunkOffsets.readUInt((8 + chunk * chunkOffsetSize).toInt(), chunkOffsetSize) +
                        (firstInChunk..<sample).sumOf(::sizeOf)
                return (start..<start + sizeOf(sample)).takeIf { !it.isEmpty() && it.last < fileSize }
            }
            firstSample += (endChunk - firstChunk) * perChunk
        }
        return null
    }
}

/**
 * 读取第一个视频轨的索引. 没有视频轨或缺少需要的表时返回 `null`.
 *
 * @param indexOffset 见 [findIndexOffset]
 */
internal suspend fun findVideoTrack(indexOffset: Long, fileSize: Long, read: Mp4Reader): Mp4VideoTrack? {
    var result: Mp4VideoTrack? = null
    visitMp4Boxes(indexOffset, fileSize, read) { type, start, end ->
        if (type != "moov") return@visitMp4Boxes
        visitMp4Boxes(start, end, read) { child, childStart, childEnd ->
            if (child == "trak" && result == null) result = parseVideoTrack(childStart, childEnd, fileSize, read)
        }
    }
    return result
}

/** 不是视频轨, 或缺少需要的表时返回 `null` */
private suspend fun parseVideoTrack(start: Long, end: Long, fileSize: Long, read: Mp4Reader): Mp4VideoTrack? {
    val boxes = mutableMapOf<String, ByteArray>()

    suspend fun collect(start: Long, end: Long) {
        visitMp4Boxes(start, end, read) { type, contentStart, contentEnd ->
            when (type) {
                "mdia", "minf", "stbl" -> collect(contentStart, contentEnd)
                "hdlr", "mdhd", "stts", "stss", "stsz", "stsc", "stco", "co64" ->
                    if (contentEnd - contentStart <= MAX_TABLE_SIZE) {
                        boxes[type] = read(contentStart, (contentEnd - contentStart).toInt())
                    }
            }
        }
    }
    collect(start, end)

    if (boxes["hdlr"]?.decodeToString(8, 12) != "vide") return null
    val header = boxes["mdhd"] ?: return null
    val isLong = header[0].toInt() == 1
    return Mp4VideoTrack(
        timescale = header.readUInt(if (isLong) 20 else 12, 4),
        duration = if (isLong) header.readUInt(24, 8) else header.readUInt(16, 4),
        fileSize = fileSize,
        sampleDurations = boxes["stts"] ?: return null,
        syncSamples = boxes["stss"],
        sampleSizes = boxes["stsz"] ?: return null,
        samplesPerChunk = boxes["stsc"] ?: return null,
        chunkOffsets = boxes["stco"] ?: boxes["co64"] ?: return null,
        chunkOffsetSize = if ("stco" in boxes) 4 else 8,
    )
}

private const val MAX_TABLE_SIZE = 4 * 1024 * 1024
