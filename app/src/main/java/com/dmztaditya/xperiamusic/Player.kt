package com.dmztaditya.xperiamusic

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import androidx.palette.graphics.Palette

@Composable
private fun Round(icon: ImageVector, label: String, size: Dp, color: Color, onClick: () -> Unit) {
    Box(
        Modifier.size(size).clip(CircleShape).border(1.5.dp, color, CircleShape).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Icon(icon, label, Modifier.size(size / 2), tint = color) }
}

@Composable
fun MiniPlayer(vm: PlayerViewModel, open: () -> Unit) {
    val song = vm.current
    Surface(shadowElevation = 8.dp) {
        Column(Modifier.navigationBarsPadding()) {
            val total = song?.durationMs ?: 0L
            LinearProgressIndicator(
                progress = { if (total > 0) vm.position.toFloat() / total else 0f },
                modifier = Modifier.fillMaxWidth().height(3.dp)
            )
            Row(Modifier.clickable(enabled = song != null, onClick = open), verticalAlignment = Alignment.CenterVertically) {
                Art(song, Modifier.size(68.dp))
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(song?.title ?: "Belum ada lagu", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(vm.error ?: song?.artist ?: "Pilih lagu untuk diputar", maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.Gray, fontSize = 13.sp)
                }
                Row(Modifier.padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Round(Icons.Rounded.SkipPrevious, "Sebelumnya", 38.dp, Color.Black) { vm.previous() }
                    Round(if (vm.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Putar atau jeda", 46.dp, Color.Black) { vm.toggle() }
                    Round(Icons.Rounded.SkipNext, "Berikutnya", 38.dp, Color.Black) { vm.next() }
                }
            }
        }
    }
}

private fun time(ms: Long) = "%02d:%02d".format(ms / 60000, ms / 1000 % 60)

@Composable
fun NowPlaying(vm: PlayerViewModel, close: () -> Unit, search: () -> Unit, queue: () -> Unit, add: (Song) -> Unit) {
    val song = vm.current ?: return
    val bitmap = rememberArt(song)
    val palette = remember(bitmap) { bitmap?.let { Palette.from(it).generate() } }
    val fallback = 0xFF5B6E8C.toInt()
    // Digelapkan sedikit supaya teks putih tetap terbaca
    fun tone(argb: Int) = lerp(Color(argb), Color.Black, 0.25f)
    val first by animateColorAsState(tone(palette?.getVibrantColor(palette.getDominantColor(fallback)) ?: fallback), label = "a")
    val second by animateColorAsState(tone(palette?.getMutedColor(palette.getDominantColor(fallback)) ?: fallback), label = "b")
    val output by AudioStatus.state.collectAsState()
    val route = when {
        output.directBits > 0 -> "USB DAC Direct (${output.directBits}-bit)"
        output.usbName != null -> "USB DAC (lewat mixer Android)"
        else -> null
    }

    CompositionLocalProvider(LocalContentColor provides Color.White) {
        Column(
            Modifier.fillMaxSize().background(Brush.linearGradient(listOf(first, second)))
                .clickable(interactionSource = null, indication = null, onClick = {})
                .safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(Modifier.fillMaxWidth()) {
                IconButton(onClick = close) { Icon(Icons.Rounded.KeyboardArrowDown, "Tutup") }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = search) { Icon(Icons.Rounded.Search, "Cari") }
                IconButton(onClick = queue) { Icon(Icons.Rounded.QueueMusic, "Antrian") }
                IconButton(onClick = { add(song) }) { Icon(Icons.Rounded.MoreVert, "Lainnya") }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Art(song, Modifier.aspectRatio(1f), badge = true)
            }
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val favorite = song.id in vm.playlists[FAVORITES].orEmpty()
                IconButton(onClick = { vm.toggleFavorite(song.id) }) {
                    Icon(if (favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder, "Favorit")
                }
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(song.title, fontSize = 22.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(song.album, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { add(song) }) { Icon(Icons.Rounded.AddCircleOutline, "Tambah ke daftar putar") }
            }
            Text(
                listOfNotNull(song.quality, route).joinToString(" • "),
                Modifier.padding(horizontal = 16.dp), fontSize = 12.sp, textAlign = TextAlign.Center
            )
            vm.error?.let { Text(it, fontSize = 12.sp) }
            SeekBar(vm, song)
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { vm.toggleShuffle() }) {
                    Icon(Icons.Rounded.Shuffle, "Acak", tint = if (vm.shuffle) Color.White else Color(0x66FFFFFF))
                }
                Round(Icons.Rounded.SkipPrevious, "Sebelumnya", 58.dp, Color.White) { vm.previous() }
                Round(if (vm.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, "Putar atau jeda", 76.dp, Color.White) { vm.toggle() }
                Round(Icons.Rounded.SkipNext, "Berikutnya", 58.dp, Color.White) { vm.next() }
                IconButton(onClick = { vm.cycleRepeat() }) {
                    Icon(
                        if (vm.repeat == Player.REPEAT_MODE_ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat, "Ulangi",
                        tint = if (vm.repeat == Player.REPEAT_MODE_OFF) Color(0x66FFFFFF) else Color.White
                    )
                }
            }
        }
    }
}

// Dipisah agar pembaruan posisi tiap 500 ms tidak menyusun ulang seluruh layar
@Composable
private fun SeekBar(vm: PlayerViewModel, song: Song) {
    var drag by remember(song.id) { mutableStateOf<Float?>(null) }
    val total = song.durationMs.coerceAtLeast(1)
    val shown = drag ?: (vm.position.toFloat() / total).coerceIn(0f, 1f)
    Slider(
        value = shown,
        onValueChange = { drag = it },
        onValueChangeFinished = { drag?.let { vm.seek((it * total).toLong()) }; drag = null },
        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = Color(0x55FFFFFF)),
        modifier = Modifier.padding(horizontal = 16.dp)
    )
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(time((shown * total).toLong()), fontSize = 12.sp)
        Text(time(song.durationMs), fontSize = 12.sp)
    }
}
