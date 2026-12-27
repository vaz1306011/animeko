/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */
package me.him188.ani.app.domain.media.loudness

import platform.AudioToolbox.kAudioFileAAC_ADTSType
import platform.AudioToolbox.kAudioFileWAVEType
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LoudnessTest {
    private fun sine(amplitude: Double, seconds: Int, sampleRate: Int = LoudnessAccumulator.SAMPLE_RATE) =
        FloatArray(seconds * sampleRate * 2) { (amplitude * sin(2 * PI * 997 * (it / 2) / sampleRate)).toFloat() }

    private fun LoudnessAccumulator.add(samples: FloatArray) = add(samples, samples.size / 2, 2)

    @Test
    fun `measures full scale sine in both channels as 0 LUFS`() {
        val accumulator = LoudnessAccumulator()
        accumulator.add(sine(1.0, seconds = 3))
        assertEquals(0.0, assertNotNull(accumulator.loudness()), 0.1)
    }

    @Test
    fun `ignores quiet sections`() {
        val accumulator = LoudnessAccumulator()
        accumulator.add(sine(0.1, seconds = 5))
        accumulator.startSection()
        accumulator.add(sine(0.001, seconds = 20))
        accumulator.startSection()
        accumulator.add(FloatArray(48000 * 40))
        assertEquals(-20.0, assertNotNull(accumulator.loudness()), 0.1)
    }

    @Test
    fun `silence has no loudness`() {
        val accumulator = LoudnessAccumulator()
        accumulator.add(FloatArray(48000 * 4))
        assertNull(accumulator.loudness())
    }

    @Test
    fun `volume only decreases`() {
        assertEquals(1f, normalizationVolume(-30.0))
        assertEquals(1f, normalizationVolume(-24.0))
        assertEquals(0.5f, normalizationVolume(-18.0), 0.01f)
        assertEquals(0.1f, normalizationVolume(10.0), 0.001f)
    }

    private fun littleEndian(value: Int, bytes: Int) = ByteArray(bytes) { (value shr it * 8).toByte() }

    private fun wav(samples: FloatArray, sampleRate: Int): ByteArray {
        val data = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, sample -> littleEndian((sample * 32767).toInt(), 2).copyInto(data, i * 2) }
        val format = littleEndian(1, 2) + littleEndian(2, 2) + littleEndian(sampleRate, 4) +
                littleEndian(sampleRate * 4, 4) + littleEndian(4, 2) + littleEndian(16, 2)
        val content = "WAVEfmt ".encodeToByteArray() + littleEndian(format.size, 4) + format +
                "data".encodeToByteArray() + littleEndian(data.size, 4) + data
        return "RIFF".encodeToByteArray() + littleEndian(content.size, 4) + content
    }

    @Test
    fun `decodes and resamples the requested part`() {
        val rate = 44100
        val file = wav(sine(1.0, seconds = 5, rate) + sine(0.1, seconds = 5, rate), rate)
        AudioFileDecoder(MemoryByteSource(file), kAudioFileWAVEType).use { decoder ->
            assertEquals(10.0, decoder.durationSeconds(), 0.01)
            decoder.seek(6.0)
            val accumulator = LoudnessAccumulator()
            decoder.decode(accumulator, maxSeconds = 2.0)
            assertEquals(-20.0, assertNotNull(accumulator.loudness()), 0.1)
        }
    }

    /** 内容不足一个包时, 用 adaptation field 填充 */
    private fun packet(pid: Int, isStart: Boolean, content: ByteArray): ByteArray {
        val padding = 184 - content.size
        val header = byteArrayOf(
            0x47, ((if (isStart) 0x40 else 0) or (pid shr 8)).toByte(), pid.toByte(), if (padding > 0) 0x30 else 0x10,
        )
        val adaptation = if (padding > 0) ByteArray(padding).also { it[0] = (padding - 1).toByte() } else ByteArray(0)
        return header + adaptation + content
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `extracts audio from ts`() {
        val pat = bytes(0, 0x00, 0xB0, 13, 0, 1, 0xC1, 0, 0, 0, 1, 0xF0, 0x00, 0, 0, 0, 0)
        val pmt = bytes(
            0, 0x02, 0xB0, 23, 0, 1, 0xC1, 0, 0, 0xE1, 0, 0xF0, 0,
            0x1B, 0xE1, 0x00, 0xF0, 0, 0x0F, 0xE1, 0x01, 0xF0, 0, 0, 0, 0, 0,
        )
        val pesHeader = bytes(0, 0, 1, 0xC0, 0, 0, 0x80, 0x80, 5, 0x21, 0, 1, 0, 1)
        val first = ByteArray(170) { it.toByte() }
        val second = ByteArray(100) { (it + 50).toByte() }
        val ts = packet(0, true, pat) + packet(0x1000, true, pmt) +
                packet(0x100, true, bytes(0, 0, 1, 0xE0, 0, 0, 0x80, 0, 0, 9, 9, 9)) +
                packet(0x101, true, pesHeader + first) + packet(0x101, false, second)

        // 图片文件头的第 4 个字节与 TS 的同步字节相同
        for (prefix in listOf(ByteArray(0), bytes(0x89, 0x50, 0x4E, 0x47, 0x0D))) {
            val audio = assertNotNull(extractTsAudio(prefix + ts))
            assertEquals(kAudioFileAAC_ADTSType, audio.fileType)
            assertContentEquals(first + second, audio.bytes)
        }
        assertNull(extractTsAudio(ByteArray(2000)))
    }

    @Test
    fun `decrypts segment`() {
        // openssl enc -aes-128-cbc -K 000102..0f -iv 00..01
        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(16).also { it[15] = 1 }
        val encrypted = "fe5b883f6416a2e101ae996d8011ffe60629f4c8cb108a34c3b5652d814ba8d9".hexToByteArray()
        assertEquals("hello loudness meter", decryptAes128(encrypted, key, iv).decodeToString())
    }
}
