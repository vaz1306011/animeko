/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */
package me.him188.ani.app.domain.media.loudness

import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import platform.AudioToolbox.AudioFileTypeID
import platform.AudioToolbox.kAudioFileAAC_ADTSType
import platform.AudioToolbox.kAudioFileAC3Type
import platform.AudioToolbox.kAudioFileMP3Type

/** @property fileType 单独保存 [bytes] 时的文件类型, 为 `kAudioFile*Type` */
internal class TsAudio(val fileType: AudioFileTypeID, val bytes: ByteArray)

private const val PACKET_SIZE = 188
private const val SYNC_BYTE: Byte = 0x47

/** 取出 MPEG-TS 中第一条音轨的内容. 不是 TS, 没有音轨或不支持它的编码时返回 `null`. */
internal fun extractTsAudio(ts: ByteArray): TsAudio? {
    // 分片前可能拼有图片文件头
    val start = (0..<ts.size - PACKET_SIZE * 2).firstOrNull { offset ->
        (0..2).all { ts[offset + it * PACKET_SIZE] == SYNC_BYTE }
    } ?: return null

    fun byte(offset: Int) = ts[offset].toInt() and 0xFF
    fun pid(offset: Int) = (byte(offset) and 0x1F shl 8) or byte(offset + 1)

    var programPid: Int? = null
    var audioPid: Int? = null
    var fileType: AudioFileTypeID = 0u
    val audio = Buffer()

    for (packet in start..ts.size - PACKET_SIZE step PACKET_SIZE) {
        if (ts[packet] != SYNC_BYTE) break
        val end = packet + PACKET_SIZE
        val isStart = byte(packet + 1) and 0x40 != 0
        val control = byte(packet + 3) shr 4 and 0x3
        if (control and 0x1 == 0) continue
        var content = packet + 4
        if (control and 0x2 != 0) content += 1 + byte(content)
        if (content >= end) continue

        when (pid(packet + 1)) {
            0 -> if (isStart && programPid == null) {
                // 表的头部为 8 字节, 之后每个节目 4 字节. 节目号为 0 时不是节目
                val table = content + 1 + byte(content)
                for (entry in table + 8..end - 4 step 4) {
                    if (byte(entry) == 0 && byte(entry + 1) == 0) continue
                    programPid = pid(entry + 2)
                    break
                }
            }

            programPid -> if (isStart && audioPid == null) {
                val table = content + 1 + byte(content)
                if (table + 12 > end) continue
                // 末尾是 4 字节的校验码
                val tableEnd = minOf(end, table + 3 + (pid(table + 1) and 0xFFF) - 4)
                var entry = table + 12 + (byte(table + 10) and 0x0F shl 8) + byte(table + 11)
                while (entry + 5 <= tableEnd) {
                    val type = when (byte(entry)) {
                        0x03, 0x04 -> kAudioFileMP3Type
                        0x0F -> kAudioFileAAC_ADTSType
                        0x81 -> kAudioFileAC3Type
                        else -> null
                    }
                    if (type != null) {
                        fileType = type
                        audioPid = pid(entry + 1)
                        break
                    }
                    entry += 5 + (byte(entry + 3) and 0x0F shl 8) + byte(entry + 4)
                }
            }

            audioPid -> {
                // PES 的头部为 9 字节和可选的内容
                if (isStart) {
                    if (content + 9 > end) continue
                    content += 9 + byte(content + 8)
                }
                if (content < end) audio.write(ts, content, end)
            }
        }
    }
    return if (audio.size == 0L) null else TsAudio(fileType, audio.readByteArray())
}
