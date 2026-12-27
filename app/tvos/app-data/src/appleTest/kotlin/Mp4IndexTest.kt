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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class Mp4IndexTest {
    private fun uint(value: Int) = ByteArray(4) { (value ushr (24 - it * 8)).toByte() }

    private fun box(type: String, vararg content: ByteArray): ByteArray {
        val body = content.fold(ByteArray(0)) { all, bytes -> all + bytes }
        return uint(body.size + 8) + type.encodeToByteArray() + body
    }

    /** 含有指定类型的解码参数的 `hvcC`. 完整的参数为 VPS (32), SPS (33) 和 PPS (34) */
    private fun hvcC(vararg types: Int) = box(
        "hvcC", ByteArray(22), byteArrayOf(types.size.toByte()),
        *types.map { byteArrayOf((0x80 or it).toByte(), 0, 1, 0, 2, 1, 1) }.toTypedArray(),
    )

    private fun track(codec: String, configuration: ByteArray = hvcC(32, 33, 34)) = box(
        "trak",
        box("tkhd", ByteArray(84)),
        box(
            "mdia",
            box("hdlr", ByteArray(20)),
            box(
                "minf",
                box("stbl", box("stsd", uint(0), uint(1), box(codec, ByteArray(78), configuration)), box("stts", ByteArray(8))),
            ),
        ),
    )

    private val ftyp = box("ftyp", ByteArray(20))

    /** 视频数据中的 `hev1` 不是标记 */
    private val mdat = box("mdat", "hev1".encodeToByteArray(), ByteArray(5000))

    private suspend fun findTags(file: ByteArray): List<Mp4VideoTag> {
        val read: Mp4Reader = { offset, length -> file.copyOfRange(offset.toInt(), offset.toInt() + length) }
        val index = findIndexOffset(file.size.toLong(), read) ?: return emptyList()
        return findVideoTags(index, file.size.toLong(), read)
    }

    private suspend fun findHev1(file: ByteArray): List<Long> = findTags(file).map { it.offset }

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
    fun `finds hev1 after a large box`() = runTest {
        val head = ftyp + box("free", ByteArray(64 * 1024)) + box("moov", track("hev1"))
        assertEquals(listOf(head.lastHev1()), findHev1(head + mdat))
    }

    @Test
    fun `replaces the tag with the supported one`() = runTest {
        for ((tag, replacement) in listOf("hev1" to "hvc1", "dvhe" to "dvh1")) {
            val file = ftyp + box("moov", track(tag))
            findTags(file).single().replaceIn(file, start = 0)
            assertContentEquals(ftyp + box("moov", track(replacement)), file)
        }
    }

    @Test
    fun `checks parameter sets`() = runTest {
        suspend fun check(configuration: ByteArray) =
            findTags(ftyp + box("moov", track("hev1", configuration))).single().hasParameterSets
        assertEquals(true, check(hvcC(32, 33, 34)))
        assertEquals(false, check(hvcC()))
        assertEquals(false, check(hvcC(32, 33)))
        assertEquals(false, check(ByteArray(0)))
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

    @Test
    fun `only the path decides whether the uri is a playlist`() {
        for (uri in listOf("https://example.com/a/index.m3u8", "https://example.com/index.M3U8?key=1")) {
            assertEquals(true, uri.hasM3u8Path(), uri)
        }
        for (uri in listOf("https://data.m3u8.in/03.mp4", "https://data.m3u8.in", "https://example.com/play?url=a.m3u8")) {
            assertEquals(false, uri.hasM3u8Path(), uri)
        }
    }
}
