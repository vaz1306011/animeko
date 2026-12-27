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

class Mp4IndexTest {
    private fun uint(value: Int) = ByteArray(4) { (value ushr (24 - it * 8)).toByte() }

    private fun box(type: String, vararg content: ByteArray): ByteArray {
        val body = content.fold(ByteArray(0)) { all, bytes -> all + bytes }
        return uint(body.size + 8) + type.encodeToByteArray() + body
    }

    private fun track(codec: String) = box(
        "trak",
        box("tkhd", ByteArray(84)),
        box(
            "mdia",
            box("hdlr", ByteArray(20)),
            box(
                "minf",
                box("stbl", box("stsd", uint(0), uint(1), box(codec, ByteArray(78))), box("stts", ByteArray(8))),
            ),
        ),
    )

    private val ftyp = box("ftyp", ByteArray(20))

    /** 视频数据中的 `hev1` 不是标记 */
    private val mdat = box("mdat", "hev1".encodeToByteArray(), ByteArray(5000))

    private suspend fun findHev1(file: ByteArray): List<Long> {
        val index = findIndexOffset(file, minOf(file.size, 4096), file.size.toLong()) ?: return emptyList()
        return findHev1Offsets(index, file.size.toLong()) { offset, length ->
            file.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    private fun ByteArray.lastHev1(): Long = decodeToString().lastIndexOf("hev1").toLong()

    @Test
    fun `finds hev1 when index is at the end`() = runTest {
        val file = ftyp + mdat + box("moov", box("mvhd", ByteArray(100)), track("mp4a"), track("hev1"))
        assertEquals(listOf(file.lastHev1()), findHev1(file))
    }

    @Test
    fun `finds hev1 when index is at the start`() = runTest {
        val head = ftyp + box("moov", box("mvhd", ByteArray(100)), track("hev1"), track("mp4a"))
        assertEquals(listOf(head.lastHev1()), findHev1(head + mdat))
    }

    @Test
    fun `ignores other codecs`() = runTest {
        for (codec in listOf("hvc1", "avc1")) {
            assertEquals(emptyList(), findHev1(ftyp + mdat + box("moov", track(codec), track("mp4a"))))
        }
    }

    @Test
    fun `ignores truncated index`() = runTest {
        val file = ftyp + mdat + box("moov", track("hev1"))
        assertEquals(emptyList(), findHev1(file.copyOf(file.size - 40)))
    }
}
