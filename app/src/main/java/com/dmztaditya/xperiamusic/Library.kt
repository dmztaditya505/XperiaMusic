package com.dmztaditya.xperiamusic

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.LruCache

data class Song(
    val id: Long, val uri: Uri, val title: String, val artist: String, val album: String,
    val albumId: Long, val durationMs: Long, val folder: String, val ext: String,
    val genre: String = "Tidak diketahui", val sampleRate: Int = 0, val bits: Int = 0
) {
    val hiRes get() = bits >= 24 || sampleRate > 48000
    val artUri: Uri get() = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), albumId)
    val quality: String get() {
        val khz = if (sampleRate % 1000 == 0) "${sampleRate / 1000}" else "%.1f".format(sampleRate / 1000f)
        return listOfNotNull(
            ext.uppercase(),
            when {
                bits > 0 && sampleRate > 0 -> "$bits-bit / ${khz}kHz"
                sampleRate > 0 -> "${khz}kHz"
                else -> null
            }
        ).joinToString(" • ")
    }
}

object Library {
    private val formats = setOf("flac", "mp3", "wav", "m4a", "alac")

    @Suppress("DEPRECATION")
    fun scan(context: Context): List<Song> {
        val cr = context.contentResolver
        val base = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val genres = HashMap<Long, String>()
        runCatching {
            cr.query(MediaStore.Audio.Genres.EXTERNAL_CONTENT_URI, arrayOf("_id", "name"), null, null, null)?.use { g ->
                while (g.moveToNext()) {
                    val name = g.getString(1) ?: continue
                    val members = MediaStore.Audio.Genres.Members.getContentUri("external", g.getLong(0))
                    cr.query(members, arrayOf("audio_id"), null, null, null)?.use { m ->
                        while (m.moveToNext()) genres[m.getLong(0)] = name
                    }
                }
            }
        }
        val songs = ArrayList<Song>()
        val columns = arrayOf("_id", "title", "artist", "album", "album_id", "duration", "_data", "_display_name", "is_music")
        cr.query(base, columns, null, null, "title COLLATE NOCASE")?.use { c ->
            while (c.moveToNext()) {
                val ext = c.getString(7).orEmpty().substringAfterLast('.', "").lowercase()
                if (ext !in formats || (c.getInt(8) == 0 && ext != "flac" && ext != "alac")) continue
                val id = c.getLong(0)
                songs += Song(
                    id, ContentUris.withAppendedId(base, id),
                    c.getString(1) ?: "Tanpa judul", c.getString(2) ?: "Artis tidak diketahui",
                    c.getString(3) ?: "Album tidak diketahui", c.getLong(4), c.getLong(5),
                    c.getString(6).orEmpty().substringBeforeLast('/'), ext,
                    genres[id] ?: "Tidak diketahui"
                )
            }
        }
        return songs
    }

    /** Membaca bit depth dan sample rate langsung dari header berkas. */
    fun probe(context: Context, song: Song): Song = runCatching {
        val head = ByteArray(4096)
        var n = 0
        context.contentResolver.openInputStream(song.uri)?.use { s ->
            while (n < head.size) {
                val r = s.read(head, n, head.size - n)
                if (r < 0) break
                n += r
            }
        }
        fun b(i: Int) = head[i].toInt() and 0xFF
        val text = String(head, 0, n, Charsets.ISO_8859_1)
        if (text.startsWith("fLaC") && n >= 42) {
            val rate = (b(18) shl 12) or (b(19) shl 4) or (b(20) shr 4)
            val bits = (((b(20) and 1) shl 4) or (b(21) shr 4)) + 1
            return@runCatching song.copy(sampleRate = rate, bits = bits)
        }
        val fmt = text.indexOf("fmt ")
        if (text.startsWith("RIFF") && fmt >= 0 && fmt + 24 <= n) {
            val rate = b(fmt + 12) or (b(fmt + 13) shl 8) or (b(fmt + 14) shl 16) or (b(fmt + 15) shl 24)
            return@runCatching song.copy(sampleRate = rate, bits = b(fmt + 22))
        }
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, song.uri, null)
            // Track 0 belum tentu audio (mis. M4A dengan sampul album di track pertama)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: 0
            val f = ex.getTrackFormat(track)
            val rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var bits = 0
            if (f.getString(MediaFormat.KEY_MIME) == "audio/alac") {
                f.getByteBuffer("csd-0")?.let { csd ->
                    val offset = if (csd.limit() >= 28) 9 else 5
                    if (csd.limit() > offset) bits = csd.get(offset).toInt()
                }
            }
            song.copy(sampleRate = rate, bits = bits)
        } finally {
            ex.release()
        }
    }.getOrDefault(song)

    private val artCache = object : LruCache<Long, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }

    fun art(context: Context, song: Song): Bitmap? {
        artCache.get(song.id)?.let { return it }
        val embedded = runCatching {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(context, song.uri)
                r.embeddedPicture
            } finally {
                r.release()
            }
        }.getOrNull()
        val bitmap = runCatching {
            if (embedded != null) {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(embedded, 0, embedded.size, o)
                o.inSampleSize = (maxOf(o.outWidth, o.outHeight) / 600).coerceAtLeast(1)
                o.inJustDecodeBounds = false
                BitmapFactory.decodeByteArray(embedded, 0, embedded.size, o)
            } else {
                context.contentResolver.openInputStream(song.artUri)?.use { BitmapFactory.decodeStream(it) }
            }
        }.getOrNull()
        if (bitmap != null) artCache.put(song.id, bitmap)
        return bitmap
    }
}
