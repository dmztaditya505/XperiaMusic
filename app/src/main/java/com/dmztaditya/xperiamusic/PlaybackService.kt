package com.dmztaditya.xperiamusic

import kotlinx.coroutines.flow.update
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var devices: AudioDeviceCallback? = null
    private val scope = MainScope()

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        Eq.init(this)
        HdStatus.init(this)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = BitPerfectSink(context, EqSink(context, HdSink(DefaultAudioSink.Builder(context).setEnableFloatOutput(true).build())))
        }
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)

        val player = ExoPlayer.Builder(this, renderers)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(open)
            .setCallback(object : MediaSession.Callback {
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>
                ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
                    mediaItems.mapNotNull { item ->
                        // Pengendali luar bisa mengirim item tanpa URI; abaikan daripada crash
                        (item.requestMetadata.mediaUri ?: item.localConfiguration?.uri)?.let { item.buildUpon().setUri(it).build() }
                    }.toMutableList()
                )
            })
            .build()

        player.addListener(object : Player.Listener {
            private var failures = 0
            private var sinkRetries = 0
            private var lastSinkError = 0L

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) failures = 0
            }

            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode in 5000..5999) { // AudioTrack/DAC: coba susun ulang, maksimal 2x
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastSinkError > 10_000) sinkRetries = 0
                    lastSinkError = now
                    if (sinkRetries++ < 2) player.prepare()
                } else if (error.errorCode in 2000..4999) { // berkas hilang, rusak, atau tak bisa didekode
                    if (player.hasNextMediaItem() && failures++ < player.mediaItemCount) {
                        player.seekToNextMediaItem()
                        player.prepare()
                    }
                }
            }
        })

        val am = getSystemService(AudioManager::class.java)
        fun refresh() {
            val name = findUsbDac(am)?.productName?.toString()
            if (name == AudioStatus.state.value.usbName) return
            AudioStatus.state.update { it.copy(usbName = name) }
            // Susun ulang jalur audio saat DAC dipasang atau dicabut, tanpa mengulang lagu dari awal
            if (player.playbackState != Player.STATE_IDLE || player.playerError != null) {
                val item = player.currentMediaItemIndex
                val pos = player.currentPosition
                player.stop()
                player.prepare()
                player.seekTo(item, pos)
            }
        }
        devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
        }
        am.registerAudioDeviceCallback(devices, null)
        // Bangun ulang jalur keluaran saat sakelar PCM 24/32-bit diubah
        scope.launch {
            HdStatus.enabled.drop(1).collect {
                if (player.playbackState != Player.STATE_IDLE) {
                    val item = player.currentMediaItemIndex
                    val position = player.currentPosition
                    player.stop()
                    player.prepare()
                    player.seekTo(item, position)
                }
            }
        }
        refresh()

        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long
            ) {
                EngineStatus.state.update { it.copy(decoder = decoderName) }
            }
        })
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0 || p.playbackState == Player.STATE_ENDED) stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        devices?.let { getSystemService(AudioManager::class.java).unregisterAudioDeviceCallback(it) }
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }
}
