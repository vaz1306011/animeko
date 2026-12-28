/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Mp4KeyFramesTest {
    private fun uint(value: Int) = ByteArray(4) { (value ushr (24 - it * 8)).toByte() }
    private fun uints(vararg values: Int) = values.fold(ByteArray(0)) { all, value -> all + uint(value) }

    private fun box(type: String, vararg content: ByteArray): ByteArray {
        val body = content.fold(ByteArray(0)) { all, bytes -> all + bytes }
        return uint(body.size + 8) + type.encodeToByteArray() + body
    }

    /**
     * 60 秒, 每秒 1 帧, 每 3 帧一个块, 最后 30 帧每 5 帧一个块. 第 n 帧 (从 0 开始) 的长度为 n + 1.
     *
     * @param syncSamples 从 1 开始
     */
    private fun track(handler: String, syncSamples: IntArray?, chunkOffsets: ByteArray) = box(
        "trak",
        box(
            "mdia",
            box("mdhd", uints(0, 0, 0, 1000, 60_000, 0)),
            box("hdlr", uints(0, 0), handler.encodeToByteArray(), ByteArray(12)),
            box(
                "minf",
                box(
                    "stbl",
                    box("stts", uints(0, 1, 60, 1000)),
                    if (syncSamples == null) ByteArray(0) else box("stss", uints(0, syncSamples.size, *syncSamples)),
                    box("stsc", uints(0, 2, 1, 3, 1, 11, 5, 1)),
                    box("stsz", uints(0, 0, 60, *IntArray(60) { it + 1 })),
                    chunkOffsets,
                ),
            ),
        ),
    )

    /** 第 n 个块 (从 0 开始) 位于 10000 + n * 1000 */
    private val stco = box("stco", uints(0, 16, *IntArray(16) { 10_000 + it * 1000 }))
    private val co64 = box("co64", uints(0, 16, *IntArray(32) { if (it % 2 == 0) 0 else 10_000 + it / 2 * 1000 }))

    private suspend fun findTrack(vararg tracks: ByteArray): Mp4VideoTrack? {
        val file = box("moov", box("mvhd", ByteArray(100)), *tracks)
        return findVideoTrack(0, 1_000_000) { offset, length ->
            // 索引之后是视频数据
            ByteArray(length) { file.getOrElse(offset.toInt() + it) { 0 } }
        }
    }

    private suspend fun find(vararg tracks: ByteArray): LongRange? = findTrack(*tracks)?.middlePreviewFrame()

    @Test
    fun `finds the key frame at the start of a chunk`() = runTest {
        // 30 秒时为第 31 帧, 位于第 11 个块的开头
        assertEquals(20_000L..<20_031L, find(track("soun", null, stco), track("vide", intArrayOf(1, 15, 31, 43), stco)))
    }

    @Test
    fun `finds the nearest key frame inside a chunk`() = runTest {
        // 第 33 帧为第 11 个块的第 3 帧, 之前有长度为 31 和 32 的两帧
        assertEquals(20_063L..<20_096L, find(track("vide", intArrayOf(1, 20, 33, 50), stco)))
        // 第 29 帧为第 10 个块的第 2 帧
        assertEquals(19_028L..<19_057L, find(track("vide", intArrayOf(1, 29, 50), stco)))
    }

    @Test
    fun `supports 64-bit offsets`() = runTest {
        val sync = intArrayOf(1, 33)
        assertEquals(20_063L..<20_096L, find(track("vide", sync, co64)))
    }

    @Test
    fun `uses the exact frame when all are key frames`() = runTest {
        assertEquals(20_000L..<20_031L, find(track("vide", null, stco)))
    }

    @Test
    fun `returns nothing without a video track`() = runTest {
        assertNull(find(track("soun", null, stco)))
    }

    @Test
    fun `finds the key frame before the start position`() = runTest {
        val track = findTrack(track("vide", intArrayOf(1, 29, 33), stco))!!
        assertEquals(10_000L..<10_001L, track.keyFrameBefore(27_999))
        assertEquals(19_028L..<19_057L, track.keyFrameBefore(28_000))
        assertEquals(20_063L..<20_096L, track.keyFrameBefore(1_000_000))
    }
}
