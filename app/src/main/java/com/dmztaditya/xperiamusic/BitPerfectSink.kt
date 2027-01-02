package com.dmztaditya.xperiamusic

import kotlinx.coroutines.flow.update
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong
import android.media.AudioAttributes as PlatformAttributes

data class OutputState(val usbName: String? = null, val directBits: Int = 0, val directRate: Int = 0)

object AudioStatus {
    val state = MutableStateFlow(OutputState())
}

fun findUsbDac(am: AudioManager): AudioDeviceInfo? =
    am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
        it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE
    }

/**
 * Di Android 14+ dengan DAC USB yang mendukung bit-perfect, PCM ditulis langsung ke AudioTrack
 * dalam format asli DAC (tanpa volume, efek, atau ubah kecepatan). Selain itu memakai DefaultAudioSink.
 */
class BitPerfectSink(context: Context, delegate: AudioSink) : ForwardingAudioSink(delegate) {
    private val am = context.getSystemService(AudioManager::class.java)
    private val attrs = PlatformAttributes.Builder()
        .setUsage(PlatformAttributes.USAGE_MEDIA)
        .setContentType(PlatformAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private var track: AudioTrack? = null
    private var device: AudioDeviceInfo? = null
    private var output: AudioFormat? = null
    private var input: Format? = null
    private var written = 0L
    private var startUs = C.TIME_UNSET
    private var pending: ByteBuffer? = null
    private var source: ByteBuffer? = null
    private var playing = false
    private var ended = false
    private var lostFormat: Format? = null
    private var scratch: ByteBuffer? = null

    override fun getFormatSupport(format: Format): Int {
        val hiRes = format.sampleMimeType == MimeTypes.AUDIO_RAW &&
            (format.pcmEncoding == C.ENCODING_PCM_FLOAT ||
                format.pcmEncoding == C.ENCODING_PCM_24BIT ||
                format.pcmEncoding == C.ENCODING_PCM_32BIT)
        return if (hiRes) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY else super.getFormatSupport(format)
    }

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val old = input
        if (track != null && old != null && old.sampleRate == inputFormat.sampleRate &&
            old.channelCount == inputFormat.channelCount && old.pcmEncoding == inputFormat.pcmEncoding &&
            device?.id == findUsbDac(am)?.id
        ) {
            // Pertahankan track agar gapless, tetapi ini aliran baru: belum selesai,
            // dan posisi dihitung ulang dari presentation time lagu berikutnya.
            ended = false
            startUs = C.TIME_UNSET
            return
        }
        releaseDirect()
        lostFormat = null
        if (Build.VERSION.SDK_INT >= 34 && openDirect(inputFormat)) {
            super.flush()
            return
        }
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    private fun openDirect(format: Format): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val accepted = listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT)
        if (format.pcmEncoding !in accepted) return false
        val dac = findUsbDac(am) ?: return false
        return runCatching {
            val preferred = listOf(
                AudioFormat.ENCODING_PCM_32BIT,
                AudioFormat.ENCODING_PCM_24BIT_PACKED,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val mixer = am.getSupportedMixerAttributes(dac)
                .filter {
                    it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                        it.format.sampleRate == format.sampleRate &&
                        it.format.channelCount == format.channelCount &&
                        it.format.encoding in preferred
                }
                .minByOrNull { preferred.indexOf(it.format.encoding) } ?: return false
            if (!am.setPreferredMixerAttributes(attrs, dac, mixer)) return false
            device = dac
            output = mixer.format
            input = format
            createTrack()
            AudioStatus.state.update { it.copy(
                directBits = bytesPerSample(mixer.format.encoding) * 8,
                directRate = format.sampleRate
            ) }
            true
        }.getOrElse {
            releaseDirect()
            false
        }
    }

    private fun createTrack() {
        val f = output ?: return
        val frame = frameSize()
        val min = AudioTrack.getMinBufferSize(f.sampleRate, f.channelMask, f.encoding)
        val t = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(f)
            .setBufferSizeInBytes(maxOf(min * 2, f.sampleRate * frame / 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.preferredDevice = device
        if (Build.VERSION.SDK_INT >= 31) t.setStartThresholdInFrames(1)
        written = 0
        startUs = C.TIME_UNSET
        pending = null
        source = null
        ended = false
        track = t
        if (playing) t.play()
    }

    private fun releaseDirect() {
        track?.release()
        track = null
        input = null
        val dac = device
        if (Build.VERSION.SDK_INT >= 34 && dac != null) {
            runCatching { am.clearPreferredMixerAttributes(attrs, dac) }
        }
        device = null
        AudioStatus.state.update { it.copy(directBits = 0, directRate = 0) }
    }

    private fun bytesPerSample(encoding: Int) = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        else -> 4
    }

    private fun frameSize() = output!!.let { bytesPerSample(it.encoding) * it.channelCount }
    private fun head() = track!!.playbackHeadPosition.toLong() and 0xFFFFFFFFL

    // Konversi lewat Double: sumber 16/24-bit sampai ke DAC tanpa perubahan nilai
    private fun convert(src: ByteBuffer, from: Int, to: Int): ByteBuffer {
        val s = src.duplicate().order(ByteOrder.nativeOrder())
        val inSize = when (from) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            else -> 4
        }
        val size = s.remaining() / inSize * bytesPerSample(to)
        // pakai ulang buffer agar tidak membebani GC
        val out = scratch?.takeIf { it.capacity() >= size } ?: ByteBuffer.allocateDirect(size).also { scratch = it }
        out.clear()
        out.order(ByteOrder.nativeOrder())
        while (s.remaining() >= inSize) {
            val v: Double = when (from) {
                C.ENCODING_PCM_16BIT -> s.short / 32768.0
                C.ENCODING_PCM_24BIT -> {
                    val a = s.get().toInt() and 0xFF
                    val b = s.get().toInt() and 0xFF
                    val c = s.get().toInt()
                    (a or (b shl 8) or (c shl 16)) / 8388608.0
                }
                C.ENCODING_PCM_32BIT -> s.int / 2147483648.0
                else -> s.float.toDouble()
            }
            when (to) {
                AudioFormat.ENCODING_PCM_16BIT ->
                    out.putShort((v * 32768.0).roundToLong().coerceIn(-32768L, 32767L).toInt().toShort())
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                    val x = (v * 8388608.0).roundToLong().coerceIn(-8388608L, 8388607L).toInt()
                    out.put(x.toByte()).put((x shr 8).toByte()).put((x shr 16).toByte())
                }
                else -> out.putInt((v * 2147483648.0).roundToLong().coerceIn(-2147483648L, 2147483647L).toInt())
            }
        }
        out.flip()
        return out
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        lostFormat?.let { throw AudioSink.WriteException(AudioTrack.ERROR_DEAD_OBJECT, it, true) }
        val t = track ?: return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        val format = input!!
        if (startUs == C.TIME_UNSET) startUs = presentationTimeUs - written * 1_000_000 / format.sampleRate
        if (source !== buffer) {
            source = buffer
            pending = convert(buffer, format.pcmEncoding, output!!.encoding)
        }
        val data = pending!!
        val n = t.write(data, data.remaining(), AudioTrack.WRITE_NON_BLOCKING)
        if (n < 0) throw AudioSink.WriteException(n, format, true)
        written += n / frameSize()
        if (data.hasRemaining()) return false
        buffer.position(buffer.limit())
        source = null
        pending = null
        return true
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (track == null) return super.getCurrentPositionUs(sourceEnded)
        if (startUs == C.TIME_UNSET) return AudioSink.CURRENT_POSITION_NOT_SET
        return startUs + head() * 1_000_000 / input!!.sampleRate
    }

    override fun play() { playing = true; runCatching { track?.play() }; super.play() }
    override fun pause() { playing = false; runCatching { track?.pause() }; super.pause() }
    override fun handleDiscontinuity() { startUs = C.TIME_UNSET; ended = false; super.handleDiscontinuity() }
    override fun playToEndOfStream() { if (track == null) super.playToEndOfStream() else ended = true }
    override fun hasPendingData(): Boolean = if (track == null) super.hasPendingData() else written > head()
    override fun isEnded(): Boolean = if (track == null) super.isEnded() else ended && !hasPendingData()

    override fun flush() {
        if (track != null) {
            track?.release()
            val format = input
            // DAC bisa dicabut tepat saat seek
            runCatching { createTrack() }.onFailure { releaseDirect(); lostFormat = format }
        }
        super.flush()
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (track == null) super.setPlaybackParameters(playbackParameters)
    }

    override fun getPlaybackParameters(): PlaybackParameters =
        if (track == null) super.getPlaybackParameters() else PlaybackParameters.DEFAULT

    override fun reset() { lostFormat = null; releaseDirect(); super.reset() }
    override fun release() { releaseDirect(); super.release() }
}
