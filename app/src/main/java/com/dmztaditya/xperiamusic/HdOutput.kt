package com.dmztaditya.xperiamusic

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.ByteBuffer

object NativeHd {
    init { System.loadLibrary("xperiaeq") }
    external fun open(rate: Int, channels: Int, bits: Int): Long
    external fun write(handle: Long, buffer: ByteBuffer, offset: Int, frames: Int): Int
    external fun drain(handle: Long)
    external fun setPlaying(handle: Long, playing: Boolean)
    external fun played(handle: Long): Long
    external fun close(handle: Long)
}

object HdStatus {
    val enabled = MutableStateFlow(false)
    val bits = MutableStateFlow(0)

    fun init(context: Context) {
        enabled.value = context.getSharedPreferences("hd", Context.MODE_PRIVATE).getBoolean("on", false)
    }

    fun set(context: Context, on: Boolean) {
        context.getSharedPreferences("hd", Context.MODE_PRIVATE).edit().putBoolean("on", on).apply()
        enabled.value = on
    }
}

/** Menerima float dari EqSink. Bila OpenSL menolak 24/32-bit, memakai DefaultAudioSink (float). */
class HdSink(delegate: AudioSink) : ForwardingAudioSink(delegate) {
    private var handle = 0L
    private var format: Format? = null
    private var written = 0L
    private var startUs = C.TIME_UNSET
    private var playing = false
    private var ended = false

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val old = format
        if (handle != 0L && HdStatus.enabled.value && old != null && old.sampleRate == inputFormat.sampleRate &&
            old.channelCount == inputFormat.channelCount && inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT
        ) {
            ended = false
            startUs = C.TIME_UNSET
            return
        }
        close()
        if (Build.VERSION.SDK_INT < 34 && HdStatus.enabled.value && inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT) {
            for (bits in intArrayOf(24, 32)) {
                format = inputFormat
                open(bits)
                if (handle != 0L) {
                    super.flush()
                    return
                }
            }
            format = null
        }
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    private fun open(bits: Int) {
        val f = format ?: return
        handle = NativeHd.open(f.sampleRate, f.channelCount, bits)
        if (handle == 0L) return
        written = 0
        startUs = C.TIME_UNSET
        ended = false
        HdStatus.bits.value = bits
        if (playing) NativeHd.setPlaying(handle, true)
    }

    private fun close() {
        if (handle != 0L) NativeHd.close(handle)
        handle = 0L
        format = null
        HdStatus.bits.value = 0
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (handle == 0L) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        val f = format!!
        val frame = 4 * f.channelCount
        if (startUs == C.TIME_UNSET) startUs = presentationTimeUs - written * 1_000_000 / f.sampleRate
        val taken = NativeHd.write(handle, buffer, buffer.position(), buffer.remaining() / frame)
        buffer.position(buffer.position() + taken * frame)
        written += taken
        return buffer.remaining() < frame
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (handle == 0L) return super.getCurrentPositionUs(sourceEnded)
        if (startUs == C.TIME_UNSET) return AudioSink.CURRENT_POSITION_NOT_SET
        return startUs + NativeHd.played(handle) * 1_000_000 / format!!.sampleRate
    }

    override fun play() { playing = true; if (handle != 0L) NativeHd.setPlaying(handle, true); super.play() }
    override fun pause() { playing = false; if (handle != 0L) NativeHd.setPlaying(handle, false); super.pause() }
    override fun handleDiscontinuity() { startUs = C.TIME_UNSET; ended = false; super.handleDiscontinuity() }

    override fun playToEndOfStream() {
        if (handle == 0L) return super.playToEndOfStream()
        NativeHd.drain(handle)
        ended = true
    }

    override fun hasPendingData(): Boolean {
        if (handle == 0L) return super.hasPendingData()
        if (ended) NativeHd.drain(handle)
        return written > NativeHd.played(handle)
    }

    override fun isEnded(): Boolean = if (handle == 0L) super.isEnded() else ended && !hasPendingData()

    override fun flush() {
        if (handle != 0L) { // buat ulang pemain agar antrean benar-benar kosong
            val f = format
            val bits = HdStatus.bits.value
            close()
            format = f
            open(bits)
            if (handle == 0L && f != null) { format = null; super.configure(f, 0, null) }
        }
        super.flush()
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        if (handle == 0L) super.setPlaybackParameters(playbackParameters)
    }

    override fun getPlaybackParameters(): PlaybackParameters =
        if (handle == 0L) super.getPlaybackParameters() else PlaybackParameters.DEFAULT

    override fun reset() { close(); super.reset() }
    override fun release() { close(); super.release() }
}

@Composable
fun pathLabel(output: OutputState): String {
    val bits by HdStatus.bits.collectAsState()
    return when {
        output.directBits > 0 -> "USB DAC Direct bit-perfect (${output.directBits}-bit)"
        bits > 0 -> "PCM $bits-bit (OpenSL ES), bypass mixer belum terverifikasi"
        else -> "Standard AudioTrack"
    }
}

/** Ringkasan antarmuka audio USB dan deskriptor mentahnya, sebagai bahan membuat driver USB. */
private fun usbReport(context: Context): String = runCatching {
    val usb = context.getSystemService(UsbManager::class.java)
    val devices = usb.deviceList.values.filter { d ->
        (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
    }
    if (devices.isEmpty()) return@runCatching "Tidak ada DAC USB terdeteksi."
    buildString {
        for (d in devices) {
            appendLine("${d.productName} %04x:%04x".format(d.vendorId, d.productId))
            for (i in 0 until d.interfaceCount) {
                val f = d.getInterface(i)
                appendLine("IF ${f.id} alt ${f.alternateSetting} class ${f.interfaceClass}/${f.interfaceSubclass}/${f.interfaceProtocol}")
                for (e in 0 until f.endpointCount) {
                    val p = f.getEndpoint(e)
                    appendLine("  EP %02x attr %02x max ${p.maxPacketSize} interval ${p.interval}".format(p.address, p.attributes))
                }
            }
            if (!usb.hasPermission(d)) {
                val intent = Intent("com.dmztaditya.xperiamusic.USB").setPackage(context.packageName)
                usb.requestPermission(d, PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE))
                appendLine("Izinkan akses USB, lalu ketuk tombol ini lagi.")
            } else {
                usb.openDevice(d)?.let { c ->
                    try {
                        appendLine(c.rawDescriptors.joinToString(" ") { "%02x".format(it) })
                    } finally {
                        c.close()
                    }
                }
            }
        }
    }
}.getOrElse { "Gagal membaca USB: ${it.message}" }

@Composable
fun HdAndUsbSection() {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(Unit) { HdStatus.init(context) }
    val on by HdStatus.enabled.collectAsState()
    var report by remember { mutableStateOf("") }
    // Android mewajibkan izin mikrofon untuk membuka dongle USB yang punya mikrofon; tidak ada perekaman
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        report = usbReport(context)
        clipboard.setText(AnnotatedString(report))
    }
    if (Build.VERSION.SDK_INT < 34) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("PCM 24/32-bit (eksperimental)", Modifier.weight(1f))
            Switch(checked = on, onCheckedChange = { HdStatus.set(context, it) })
        }
    }
    TextButton(onClick = { mic.launch(Manifest.permission.RECORD_AUDIO) }) { Text("Baca & salin deskriptor USB DAC") }
    if (report.isNotEmpty()) SelectionContainer { Text(report.take(1200)) }
}
