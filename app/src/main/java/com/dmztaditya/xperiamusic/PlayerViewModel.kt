package com.dmztaditya.xperiamusic

import android.app.Application
import android.content.ComponentName
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val FAVORITES = "Favorit"

class PlayerViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("library", Context.MODE_PRIVATE)
    private var controller: MediaController? = null
    private var byId = emptyMap<Long, Song>()
    private var scanning = false

    var songs by mutableStateOf(emptyList<Song>()); private set
    var queue by mutableStateOf(emptyList<Song>()); private set
    var current by mutableStateOf<Song?>(null); private set
    var isPlaying by mutableStateOf(false); private set
    var position by mutableStateOf(0L); private set
    var shuffle by mutableStateOf(false); private set
    var repeat by mutableStateOf(Player.REPEAT_MODE_OFF); private set
    var error by mutableStateOf<String?>(null); private set
    var recent by mutableStateOf(readIds("recent")); private set
    var playlists by mutableStateOf(readPlaylists()); private set

    private val future = MediaController.Builder(
        app, SessionToken(app, ComponentName(app, PlaybackService::class.java))
    ).buildAsync()

    init {
        future.addListener({
            // future.get() melempar bila koneksi ke layanan gagal; jangan sampai menjatuhkan aplikasi
            val c = runCatching { future.get() }.getOrNull()
            if (c == null) {
                error = "Gagal terhubung ke layanan pemutaran"
                return@addListener
            }
            controller = c
            c.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) = sync()
            })
            sync()
        }, ContextCompat.getMainExecutor(app))
        viewModelScope.launch {
            while (true) {
                if (isPlaying) position = controller?.currentPosition ?: 0L
                delay(500)
            }
        }
    }

    fun scan() {
        if (scanning) return
        scanning = true
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { Library.scan(getApplication()) }.getOrDefault(emptyList()) }
            publish(found)
            val detailed = found.toMutableList()
            for (start in found.indices step 40) {
                withContext(Dispatchers.IO) {
                    for (i in start until minOf(start + 40, found.size)) detailed[i] = Library.probe(getApplication(), found[i])
                }
                publish(detailed.toList())
            }
            scanning = false
        }
    }

    private fun publish(list: List<Song>) {
        songs = list
        byId = list.associateBy { it.id }
        sync()
    }

    private fun sync() {
        val c = controller ?: return
        queue = (0 until c.mediaItemCount).mapNotNull { byId[c.getMediaItemAt(it).mediaId.toLongOrNull()] }
        current = byId[c.currentMediaItem?.mediaId?.toLongOrNull()]
        isPlaying = c.isPlaying
        shuffle = c.shuffleModeEnabled
        repeat = c.repeatMode
        position = c.currentPosition
        error = c.playerError?.let { "Gagal memutar: ${it.errorCodeName}" }
        val id = current?.id
        if (id != null && c.isPlaying && recent.firstOrNull() != id) {
            recent = (listOf(id) + (recent - id)).take(60)
            prefs.edit().putString("recent", recent.joinToString(",")).apply()
        }
    }

    fun songsOf(ids: List<Long>) = ids.mapNotNull { byId[it] }

    fun play(list: List<Song>, index: Int = 0, shuffled: Boolean? = null) {
        val c = controller ?: return
        if (list.isEmpty()) return
        val items = list.map { s ->
            MediaItem.Builder()
                .setMediaId(s.id.toString())
                .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(s.uri).build())
                .setMediaMetadata(
                    MediaMetadata.Builder().setTitle(s.title).setArtist(s.artist)
                        .setAlbumTitle(s.album).setArtworkUri(s.artUri).build()
                )
                .build()
        }
        shuffled?.let { c.shuffleModeEnabled = it }
        c.setMediaItems(items, index, 0L)
        c.prepare()
        c.play()
    }

    fun toggle() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else {
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
            if (c.playbackState == Player.STATE_ENDED) c.seekTo(0)
            c.play()
        }
    }
    fun next() { controller?.seekToNext() }
    fun previous() { controller?.seekToPrevious() }
    fun seek(ms: Long) { controller?.seekTo(ms); position = ms }
    fun toggleShuffle() { controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } }
    fun cycleRepeat() { controller?.let { it.repeatMode = (it.repeatMode + 2) % 3 } } // off, semua, satu

    fun addToPlaylist(name: String, id: Long) { save(name, (playlists[name].orEmpty() - id) + id) }

    fun toggleFavorite(id: Long) {
        val list = playlists[FAVORITES].orEmpty()
        save(FAVORITES, if (id in list) list - id else list + id)
    }

    private fun save(name: String, ids: List<Long>) {
        playlists = playlists + (name to ids)
        prefs.edit().putString("pl:$name", ids.joinToString(",")).apply()
    }

    private fun readIds(key: String): List<Long> =
        prefs.getString(key, "").orEmpty().split(",").mapNotNull { it.toLongOrNull() }

    private fun readPlaylists(): Map<String, List<Long>> =
        mapOf(FAVORITES to emptyList<Long>()) +
            prefs.all.keys.filter { it.startsWith("pl:") }.associate { it.removePrefix("pl:") to readIds(it) }

    override fun onCleared() { MediaController.releaseFuture(future) }
}
