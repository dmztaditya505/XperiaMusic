package com.dmztaditya.xperiamusic

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

object NativeEq {
    init { System.loadLibrary("xperiaeq") }
    external fun setGains(gains: FloatArray)
    external fun create(sampleRate: Int, channels: Int): Long
    external fun process(handle: Long, input: ByteBuffer, offset: Int, output: ByteBuffer, frames: Int, bytes: Int, isFloat: Boolean)
    external fun reset(handle: Long)
    external fun release(handle: Long)
}

private val pcm = listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT)

/** Menerima PCM 16/24/32-bit atau float, mengeluarkan float hasil EQ native. */
class EqAudioProcessor : BaseAudioProcessor() {
    private var handle = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding !in pcm || inputAudioFormat.channelCount !in 1..8) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return AudioProcessor.AudioFormat(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, C.ENCODING_PCM_FLOAT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frames = inputBuffer.remaining() / inputAudioFormat.bytesPerFrame
        if (frames == 0) return
        val size = frames * inputAudioFormat.channelCount * 4
        val input = if (inputBuffer.isDirect) inputBuffer else
            ByteBuffer.allocateDirect(inputBuffer.remaining()).order(ByteOrder.nativeOrder())
                .apply { put(inputBuffer.duplicate()); flip() }
        val output = replaceOutputBuffer(size)
        NativeEq.process(
            handle, input, input.position(), output, frames,
            inputAudioFormat.bytesPerFrame / inputAudioFormat.channelCount,
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        )
        output.position(size)
        output.flip()
        inputBuffer.position(inputBuffer.limit())
    }

    // Format bisa berubah antar lagu, jadi mesin native dibuat ulang di sini
    override fun onFlush() {
        free()
        handle = NativeEq.create(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
    }

    override fun onReset() = free()

    private fun free() {
        if (handle != 0L) NativeEq.release(handle)
        handle = 0L
    }
}

/**
 * Menjalankan EqAudioProcessor di depan DefaultAudioSink. Dipasang di sini karena DefaultAudioSink
 * melewati processor tambahan pada jalur float/hi-res. Jika EQ nonaktif, buffer asli diteruskan utuh.
 */
class EqSink(delegate: AudioSink) : ForwardingAudioSink(delegate) {
    private val processor = EqAudioProcessor()
    private var active = false
    private var source: ByteBuffer? = null
    private var pending: ByteBuffer? = null

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        source = null
        pending = null
        active = Eq.enabled && inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW &&
            inputFormat.pcmEncoding in pcm && inputFormat.channelCount in 1..8
        if (!active) {
            super.configure(inputFormat, specifiedBufferSize, outputChannels)
            return
        }
        processor.configure(
            AudioProcessor.AudioFormat(inputFormat.sampleRate, inputFormat.channelCount, inputFormat.pcmEncoding)
        )
        processor.flush()
        super.configure(inputFormat.buildUpon().setPcmEncoding(C.ENCODING_PCM_FLOAT).build(), 0, outputChannels)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!active) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (source !== buffer) {
            processor.queueInput(buffer.duplicate().order(ByteOrder.nativeOrder()))
            pending = processor.output
            source = buffer
        }
        if (!super.handleBuffer(pending!!, presentationTimeUs, encodedAccessUnitCount)) return false
        buffer.position(buffer.limit())
        source = null
        pending = null
        return true
    }

    override fun flush() {
        source = null
        pending = null
        if (active) processor.flush()
        super.flush()
    }

    override fun reset() {
        active = false
        source = null
        pending = null
        processor.reset()
        super.reset()
    }
}
