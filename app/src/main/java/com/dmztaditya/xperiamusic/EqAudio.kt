package com.dmztaditya.xperiamusic

import kotlinx.coroutines.flow.update
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

object NativeEq {
    init { System.loadLibrary("xperiaeq") }
    external fun setCrashFile(path: String)
    external fun setGains(gains: FloatArray)
    external fun setClarity(mode: Int, level: Float)
    external fun setExtras(values: FloatArray)
    external fun setSpatial(values: FloatArray)
    external fun setTrim(values: FloatArray)
    external fun create(inRate: Int, outRate: Int, channels: Int): Long
    external fun process(handle: Long, input: ByteBuffer, offset: Int, output: ByteBuffer, frames: Int, bytes: Int, isFloat: Boolean): Int
    external fun release(handle: Long)
}

/** Menyimpan jejak crash terakhir agar bisa disalin dari Setelan. */
object CrashLog {
    private var installed = false
    fun file(context: Context) = File(context.filesDir, "crash.txt")

    fun install(context: Context) {
        if (installed) return
        installed = true
        val file = file(context.applicationContext)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                file.writeText("Android ${Build.VERSION.RELEASE}, ${Build.MODEL}\n${Log.getStackTraceString(error)}".take(6000))
            }
            previous?.uncaughtException(thread, error)
        }
        NativeEq.setCrashFile(file.absolutePath)
    }
}

data class EngineInfo(
    val decoder: String = "-", val decoded: String = "-",
    val inRate: Int = 0, val outRate: Int = 0, val dacRates: String = "-"
)

object EngineStatus {
    val state = MutableStateFlow(EngineInfo())
}

private val pcm = listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT)

/** Rate berkas dipakai apa adanya bila DAC dan Android mendukung; selain itu di-resample di C++. */
private fun chooseRate(am: AudioManager, rate: Int): Int {
    val limit = if (Build.VERSION.SDK_INT >= 31) 384000 else 192000
    val reported = findUsbDac(am)?.sampleRates?.toList().orEmpty()
    val rates = reported.filter { it <= limit }
    if (rate <= limit && (rates.isEmpty() || rate in rates)) return rate
    val family = if (rate % 11025 == 0) 11025 else 8000
    val list = rates.ifEmpty { listOf(44100, 48000, 88200, 96000, 176400, 192000) }
    return list.filter { it >= rate && it % family == 0 }.minOrNull()
        ?: list.filter { it >= rate }.minOrNull()
        ?: list.filter { it % family == 0 }.maxOrNull()
        ?: list.maxOrNull() ?: rate
}

private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

/** Rate ganjil membuat tabel resampler raksasa (bisa kehabisan memori), jadi serahkan ke Android. */
private fun safeRate(am: AudioManager, rate: Int): Int {
    val out = chooseRate(am, rate)
    return if (out > 0 && rate > 0 && out / gcd(out, rate) <= 1280) out else rate
}

/** PCM apa pun masuk, float 32-bit keluar: JamesDSP, lalu resampler bila perlu. */
class NativeProcessor : BaseAudioProcessor() {
    var outRate = 48000
    private var handle = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding !in pcm || inputAudioFormat.channelCount !in 1..8) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return AudioProcessor.AudioFormat(outRate, inputAudioFormat.channelCount, C.ENCODING_PCM_FLOAT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frames = inputBuffer.remaining() / inputAudioFormat.bytesPerFrame
        if (frames == 0) return
        val channels = inputAudioFormat.channelCount
        val maxFrames = (frames.toLong() * outputAudioFormat.sampleRate / inputAudioFormat.sampleRate).toInt() + 512
        val input = if (inputBuffer.isDirect) inputBuffer else
            ByteBuffer.allocateDirect(inputBuffer.remaining()).order(ByteOrder.nativeOrder())
                .apply { put(inputBuffer.duplicate()); flip() }
        val output = replaceOutputBuffer(maxFrames * channels * 4)
        val produced = NativeEq.process(
            handle, input, input.position(), output, frames,
            inputAudioFormat.bytesPerFrame / channels, inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        )
        output.position(produced * channels * 4)
        output.flip()
        inputBuffer.position(inputBuffer.limit())
    }

    override fun onFlush() {
        free()
        handle = NativeEq.create(inputAudioFormat.sampleRate, outputAudioFormat.sampleRate, inputAudioFormat.channelCount)
    }

    override fun onReset() = free()

    private fun free() {
        if (handle != 0L) NativeEq.release(handle)
        handle = 0L
    }
}

/**
 * Selalu menyerahkan float 32-bit ke DefaultAudioSink, sehingga menyalakan atau mematikan DSP
 * tidak membangun ulang pemutar. Tanpa DSP dan resampler, nilai sampel 16/24-bit tidak berubah.
 */
class EqSink(context: Context, delegate: AudioSink) : ForwardingAudioSink(delegate) {
    private val am = context.getSystemService(AudioManager::class.java)
    private val processor = NativeProcessor()
    private var active = false
    private var key: List<Int>? = null
    private var source: ByteBuffer? = null
    private var pending: ByteBuffer? = null

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        source = null
        pending = null
        active = inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW &&
            inputFormat.pcmEncoding in pcm && inputFormat.channelCount in 1..8
        if (!active) {
            key = null
            super.configure(inputFormat, specifiedBufferSize, outputChannels)
            return
        }
        val out = safeRate(am, inputFormat.sampleRate)
        val next = listOf(inputFormat.sampleRate, inputFormat.channelCount, inputFormat.pcmEncoding, out)
        if (next != key) { // format sama: pertahankan mesin agar gapless
            processor.outRate = out
            processor.configure(
                AudioProcessor.AudioFormat(inputFormat.sampleRate, inputFormat.channelCount, inputFormat.pcmEncoding)
            )
            processor.flush()
            key = next
        }
        EngineStatus.state.update { it.copy(
            decoded = when (inputFormat.pcmEncoding) {
                C.ENCODING_PCM_16BIT -> "16-bit integer"
                C.ENCODING_PCM_24BIT -> "24-bit integer"
                C.ENCODING_PCM_32BIT -> "32-bit integer"
                else -> "32-bit float"
            },
            inRate = inputFormat.sampleRate, outRate = out,
            dacRates = findUsbDac(am)?.sampleRates?.joinToString()?.ifEmpty { "tidak dilaporkan" } ?: "-"
        ) }
        super.configure(
            inputFormat.buildUpon().setPcmEncoding(C.ENCODING_PCM_FLOAT).setSampleRate(out).build(), 0, outputChannels
        )
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!active) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (source !== buffer) {
            processor.queueInput(buffer.duplicate().order(ByteOrder.nativeOrder()))
            pending = processor.output
            source = buffer
        }
        val data = pending!!
        if (data.hasRemaining() && !super.handleBuffer(data, presentationTimeUs, encodedAccessUnitCount)) return false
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

    override fun release() {
        processor.reset() // bebaskan mesin native saat pemutar dilepas
        super.release()
    }

    override fun reset() {
        active = false
        key = null
        source = null
        pending = null
        processor.reset()
        super.reset()
    }
}
