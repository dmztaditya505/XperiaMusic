package com.dmztaditya.xperiamusic

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val Purple = Color(0xFF651FFF)

@Composable
fun rememberArt(song: Song?): Bitmap? {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, song?.id) {
        value = null
        value = song?.let { withContext(Dispatchers.IO) { Library.art(context, it) } }
    }
    return bitmap
}

@Composable
fun Art(song: Song?, modifier: Modifier, badge: Boolean = false) {
    val bitmap = rememberArt(song)
    Box(modifier.background(Brush.linearGradient(listOf(Color(0xFF66A3FF), Color(0xFF3A6FC4))))) {
        if (bitmap != null) {
            Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(Icons.Rounded.MusicNote, null, Modifier.align(Alignment.Center), tint = Color.White)
        }
        if (badge && song?.hiRes == true) {
            Text(
                "HR",
                Modifier.align(Alignment.BottomEnd).padding(4.dp)
                    .background(Brush.verticalGradient(listOf(Color(0xFFFFE259), Color(0xFFE5A100))), RoundedCornerShape(2.dp))
                    .border(1.dp, Color(0xFF9A6A00), RoundedCornerShape(2.dp))
                    .padding(horizontal = 4.dp),
                color = Color(0xFF3A2400), fontWeight = FontWeight.Black, fontSize = 12.sp
            )
        }
    }
}

@Composable
fun SongRow(song: Song, onClick: () -> Unit, onMore: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Art(song, Modifier.size(52.dp), badge = true)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.Gray, fontSize = 13.sp)
        }
        IconButton(onClick = onMore) { Icon(Icons.Rounded.MoreVert, "Tambah ke daftar putar") }
    }
}

@Composable
fun PlaylistDialog(vm: PlayerViewModel, song: Song, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("Tambah ke daftar putar") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                vm.playlists.keys.forEach { p ->
                    Text(p, Modifier.fillMaxWidth().clickable { vm.addToPlaylist(p, song.id); close() }.padding(vertical = 12.dp))
                }
                OutlinedTextField(name, { name = it }, label = { Text("Daftar putar baru") }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { vm.addToPlaylist(name.trim(), song.id); close() }) { Text("Buat") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Batal") } }
    )
}
