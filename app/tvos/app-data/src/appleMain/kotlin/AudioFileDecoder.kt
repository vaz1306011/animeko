/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */
package me.him188.ani.app.domain.media.loudness

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.get
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.io.IOException
import platform.AudioToolbox.AudioFileClose
import platform.AudioToolbox.AudioFileID
import platform.AudioToolbox.AudioFileIDVar
import platform.AudioToolbox.AudioFileOpenWithCallbacks
import platform.AudioToolbox.AudioFileTypeID
import platform.AudioToolbox.ExtAudioFileDispose
import platform.AudioToolbox.ExtAudioFileGetProperty
import platform.AudioToolbox.ExtAudioFileRead
import platform.AudioToolbox.ExtAudioFileRef
import platform.AudioToolbox.ExtAudioFileRefVar
import platform.AudioToolbox.ExtAudioFileSeek
import platform.AudioToolbox.ExtAudioFileSetProperty
import platform.AudioToolbox.ExtAudioFileWrapAudioFileID
import platform.AudioToolbox.kAudioFileUnspecifiedError
import platform.AudioToolbox.kExtAudioFileProperty_ClientDataFormat
import platform.AudioToolbox.kExtAudioFileProperty_FileDataFormat
import platform.AudioToolbox.kExtAudioFileProperty_FileLengthFrames
import platform.CoreAudioTypes.AudioBufferList
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatFlagIsFloat
import platform.CoreAudioTypes.kAudioFormatFlagIsPacked
import platform.CoreAudioTypes.kAudioFormatLinearPCM
import platform.darwin.OSStatus
import platform.darwin.SInt64
import platform.darwin.SInt64Var
import platform.posix.memcpy

/** 可以随机读取的文件. 读取时会阻塞线程. */
internal interface BlockingByteSource {
    val size: Long

    /** 返回从 [offset] 开始的至少一个字节, 以及它们在数组中的起点. 总是在文件范围内调用. */
    fun read(offset: Long): Pair<ByteArray, Int>
}

internal class MemoryByteSource(private val bytes: ByteArray) : BlockingByteSource {
    override val size get() = bytes.size.toLong()
    override fun read(offset: Long) = bytes to offset.toInt()
}

@OptIn(ExperimentalForeignApi::class)
private class Input(val source: BlockingByteSource) {
    var error: Throwable? = null

    fun read(offset: Long, buffer: COpaquePointer, length: Int): Int {
        var filled = 0
        while (filled < length && offset + filled < source.size) {
            val (bytes, start) = source.read(offset + filled)
            val count = minOf(length - filled, bytes.size - start)
            bytes.usePinned {
                memcpy(buffer.reinterpret<ByteVar>() + filled, it.addressOf(start), count.convert())
            }
            filled += count
        }
        return filled
    }
}

/**
 * 用 AudioToolbox 解码文件中的声音, 只读取需要的部分. 视频文件只解码其中的音轨.
 *
 * 只能在一个线程中使用, 不再使用时必须 [close].
 *
 * @param fileType `kAudioFile*Type`
 */
@OptIn(ExperimentalForeignApi::class)
internal class AudioFileDecoder(source: BlockingByteSource, fileType: AudioFileTypeID) : AutoCloseable {
    private val input = Input(source)
    private val inputRef = StableRef.create(input)
    private var audioFile: AudioFileID? = null
    private var decoder: ExtAudioFileRef? = null
    private val fileSampleRate: Double
    private val channelCount: Int

    init {
        try {
            memScoped {
                val file = alloc<AudioFileIDVar>()
                check(
                    AudioFileOpenWithCallbacks(
                        inputRef.asCPointer(), staticCFunction(::readInput), null, staticCFunction(::getInputSize), null,
                        fileType, file.ptr,
                    ),
                    "open",
                )
                audioFile = file.value
                val ref = alloc<ExtAudioFileRefVar>()
                check(ExtAudioFileWrapAudioFileID(audioFile, false, ref.ptr), "wrap")
                decoder = ref.value

                val format = alloc<AudioStreamBasicDescription>()
                val size = alloc<UIntVar> { value = sizeOf<AudioStreamBasicDescription>().convert() }
                check(
                    ExtAudioFileGetProperty(decoder, kExtAudioFileProperty_FileDataFormat, size.ptr, format.ptr),
                    "get format",
                )
                fileSampleRate = format.mSampleRate
                channelCount = format.mChannelsPerFrame.toInt()
                val bytesPerFrame = (channelCount * Float.SIZE_BYTES).toUInt()
                format.apply {
                    mSampleRate = LoudnessAccumulator.SAMPLE_RATE.toDouble()
                    mFormatID = kAudioFormatLinearPCM
                    mFormatFlags = kAudioFormatFlagIsFloat or kAudioFormatFlagIsPacked
                    mBitsPerChannel = Float.SIZE_BITS.toUInt()
                    mFramesPerPacket = 1u
                    mBytesPerFrame = bytesPerFrame
                    mBytesPerPacket = bytesPerFrame
                }
                check(
                    ExtAudioFileSetProperty(
                        decoder, kExtAudioFileProperty_ClientDataFormat,
                        sizeOf<AudioStreamBasicDescription>().convert(), format.ptr,
                    ),
                    "set format",
                )
            }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    fun durationSeconds(): Double = memScoped {
        val frames = alloc<SInt64Var>()
        val size = alloc<UIntVar> { value = sizeOf<SInt64Var>().convert() }
        check(
            ExtAudioFileGetProperty(decoder, kExtAudioFileProperty_FileLengthFrames, size.ptr, frames.ptr),
            "get length",
        )
        frames.value / fileSampleRate
    }

    /** 下一次 [decode] 从 [seconds] 开始. */
    fun seek(seconds: Double) = check(ExtAudioFileSeek(decoder, (seconds * fileSampleRate).toLong()), "seek")

    /** 把最多 [maxSeconds] 的声音作为一段加入 [accumulator]. */
    fun decode(accumulator: LoudnessAccumulator, maxSeconds: Double = Double.MAX_VALUE) {
        accumulator.startSection()
        val samples = FloatArray(FRAMES_PER_READ * channelCount)
        var remaining = maxSeconds * LoudnessAccumulator.SAMPLE_RATE
        while (remaining > 0) {
            val count = samples.usePinned { pinned ->
                memScoped {
                    val buffers = alloc<AudioBufferList>()
                    buffers.mNumberBuffers = 1u
                    buffers.mBuffers[0].apply {
                        mNumberChannels = channelCount.toUInt()
                        mDataByteSize = (samples.size * Float.SIZE_BYTES).toUInt()
                        mData = pinned.addressOf(0)
                    }
                    val frames = alloc<UIntVar> { value = FRAMES_PER_READ.toUInt() }
                    check(ExtAudioFileRead(decoder, frames.ptr, buffers.ptr), "read")
                    frames.value.toInt()
                }
            }
            if (count == 0) break
            accumulator.add(samples, count, channelCount)
            remaining -= count
        }
    }

    override fun close() {
        decoder?.let { ExtAudioFileDispose(it) }
        decoder = null
        audioFile?.let { AudioFileClose(it) }
        audioFile = null
        inputRef.dispose()
    }

    private fun check(status: OSStatus, operation: String) {
        input.error?.let { throw it }
        if (status != 0) throw IOException("Failed to $operation audio, status=$status")
    }

    private companion object {
        private const val FRAMES_PER_READ = 8192
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun readInput(
    data: COpaquePointer?, offset: SInt64, length: UInt, buffer: COpaquePointer?, actual: CPointer<UIntVar>?,
): OSStatus {
    val input = data!!.asStableRef<Input>().get()
    // 异常不能穿过 C 函数
    return try {
        actual!!.pointed.value = input.read(offset, buffer!!, length.toInt()).toUInt()
        0
    } catch (e: Throwable) {
        input.error = e
        actual!!.pointed.value = 0u
        kAudioFileUnspecifiedError.toInt()
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun getInputSize(data: COpaquePointer?): SInt64 = data!!.asStableRef<Input>().get().source.size
