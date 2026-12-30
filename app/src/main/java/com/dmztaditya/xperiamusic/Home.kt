package com.dmztaditya.xperiamusic

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun Home(vm: PlayerViewModel, menu: () -> Unit, search: () -> Unit, openQueue: () -> Unit, add: (Song) -> Unit) {
    val queue = vm.queue.ifEmpty { vm.songs.take(20) }
    val albums = vm.songsOf(vm.recent).distinctBy { it.albumId }.take(12)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
        item {
            Box(Modifier.fillMaxWidth().height(300.dp)) {
                // Banner piringan hitam digambar sendiri
                Canvas(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFFD9DBD6), Color(0xFF3C3346))))) {
                    val center = Offset(size.width * 0.2f, size.height * 0.35f)
                    drawCircle(Color(0x66FFFFFF), size.width * 0.55f, center)
                    for (i in 2..10) drawCircle(Color(0x22000000), size.width * 0.05f * i, center, style = Stroke(2f))
                    drawLine(Color(0xFF1E1A26), Offset(size.width, size.height * 0.2f), Offset(size.width * 0.55f, size.height * 0.5f), 56f, StrokeCap.Round)
                }
                Row(Modifier.fillMaxWidth().statusBarsPadding().padding(8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    IconButton(onClick = menu) { Icon(Icons.Rounded.Menu, "Menu") }
                    IconButton(onClick = search) { Icon(Icons.Rounded.Search, "Cari") }
                }
                Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Antrian pemutaran", Modifier.weight(1f), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Medium)
                    Button(onClick = openQueue, shape = RoundedCornerShape(4.dp)) { Text("BUKA") }
                }
            }
        }
        item {
            LazyRow(contentPadding = PaddingValues(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                itemsIndexed(queue) { i, song ->
                    Card(Modifier.width(128.dp).clickable { vm.play(queue, i) }, shape = RoundedCornerShape(2.dp)) {
                        Art(song, Modifier.size(128.dp), badge = true)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).padding(8.dp)) {
                                Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.Gray, fontSize = 13.sp)
                            }
                            Icon(Icons.Rounded.MoreVert, "Tambah ke daftar putar", Modifier.clickable { add(song) }, tint = Color.Gray)
                        }
                    }
                }
            }
        }
        item { Text("Baru diputar", Modifier.padding(16.dp, 24.dp), fontSize = 22.sp, fontWeight = FontWeight.Medium) }
        if (albums.isEmpty()) item { Text("Lagu yang Anda putar akan muncul di sini.", Modifier.padding(horizontal = 16.dp)) }
        items(albums.chunked(3)) { row ->
            Row(Modifier.padding(horizontal = 4.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { song ->
                    Column(Modifier.weight(1f).clickable { vm.play(vm.songs.filter { it.albumId == song.albumId }) }) {
                        Art(song, Modifier.fillMaxWidth().aspectRatio(1f), badge = true)
                        Text(song.album, Modifier.padding(4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                    }
                }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
