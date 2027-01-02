package com.dmztaditya.xperiamusic

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

enum class Page(val title: String, val icon: ImageVector, val color: Long) {
    HOME("Beranda", Icons.Rounded.Dashboard, 0xFF673AB7),
    QUEUE("Antrian pemutaran", Icons.Rounded.QueueMusic, 0xFFFF9800),
    PLAYLISTS("Daftar putar", Icons.Rounded.FormatListBulleted, 0xFF4285F4),
    ARTISTS("Artis", Icons.Rounded.AccountCircle, 0xFFE53935),
    ALBUMS("Album", Icons.Rounded.Album, 0xFF4285F4),
    SONGS("Lagu", Icons.Rounded.MusicNote, 0xFFFF9800),
    GENRES("Genre", Icons.Rounded.Piano, 0xFF673AB7),
    FOLDERS("Folder", Icons.Rounded.Folder, 0xFFE5B81E),
    SETTINGS("Setelan", Icons.Rounded.Settings, 0xFF4285F4),
    SEARCH("Cari", Icons.Rounded.Search, 0xFF616161)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(vm: PlayerViewModel, granted: Boolean, askPermission: () -> Unit) {
    var page by rememberSaveable { mutableStateOf(Page.HOME) }
    var group by rememberSaveable { mutableStateOf<String?>(null) }
    var nowPlaying by rememberSaveable { mutableStateOf(false) }
    var equalizer by rememberSaveable { mutableStateOf(false) }
    var adding by remember { mutableStateOf<Song?>(null) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    fun go(p: Page) { page = p; group = null; nowPlaying = false; equalizer = false }

    BackHandler(enabled = page != Page.HOME) { if (group != null) group = null else go(Page.HOME) }
    BackHandler(enabled = nowPlaying) { nowPlaying = false }
    BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
    BackHandler(enabled = equalizer) { equalizer = false }

    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = !nowPlaying && !equalizer,
        drawerContent = {
            ModalDrawerSheet(Modifier.width(300.dp)) {
                LazyColumn {
                    items(Page.entries.filter { it != Page.SEARCH }) { p ->
                        if (p == Page.SETTINGS) HorizontalDivider()
                        NavigationDrawerItem(
                            label = { Text(p.title) },
                            icon = { Icon(p.icon, null, tint = Color(p.color)) },
                            selected = p == page,
                            onClick = { go(p); scope.launch { drawer.close() } }
                        )
                    }
                }
            }
        }
    ) {
        Box(Modifier.fillMaxSize()) {
            Scaffold(
                topBar = {
                    if (page != Page.HOME) TopAppBar(
                        title = { Text(group?.substringAfterLast('/') ?: page.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        navigationIcon = {
                            IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Rounded.Menu, "Menu") }
                        },
                        actions = { IconButton(onClick = { go(Page.SEARCH) }) { Icon(Icons.Rounded.Search, "Cari") } }
                    )
                },
                bottomBar = { MiniPlayer(vm) { nowPlaying = true } },
                floatingActionButton = {
                    if (page == Page.HOME) FloatingActionButton(
                        onClick = { vm.play(vm.songs, vm.songs.indices.randomOrNull() ?: 0, shuffled = true) },
                        containerColor = Purple, contentColor = Color.White
                    ) { Icon(Icons.Rounded.Shuffle, "Acak semua") }
                }
            ) { pad ->
                val top = if (page == Page.HOME) 0.dp else pad.calculateTopPadding()
                Box(Modifier.fillMaxSize().padding(top = top, bottom = pad.calculateBottomPadding())) {
                    if (!granted) {
                        Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Izinkan akses audio agar lagu di HP bisa dipindai.")
                            Button(onClick = askPermission) { Text("Beri izin") }
                        }
                    } else when (page) {
                        Page.HOME -> Home(vm, { scope.launch { drawer.open() } }, { go(Page.SEARCH) }, { go(Page.QUEUE) }, { adding = it })
                        Page.QUEUE -> Songs(vm, vm.queue) { adding = it }
                        Page.SONGS -> Songs(vm, vm.songs) { adding = it }
                        Page.SEARCH -> Search(vm) { adding = it }
                        Page.SETTINGS -> Settings(vm) { equalizer = true }
                        else -> {
                            val groups: Map<String, List<Song>> = remember(page, vm.songs, vm.playlists) { when (page) {
                                Page.PLAYLISTS -> vm.playlists.mapValues { vm.songsOf(it.value) }
                                Page.ARTISTS -> vm.songs.groupBy { it.artist }
                                Page.ALBUMS -> vm.songs.groupBy { it.album }
                                Page.GENRES -> vm.songs.groupBy { it.genre }
                                else -> vm.songs.groupBy { it.folder }
                            } }
                            val selected = group
                            if (selected != null) Songs(vm, groups[selected].orEmpty()) { adding = it }
                            else Groups(groups, page) { group = it }
                        }
                    }
                }
            }
            if (nowPlaying) NowPlaying(vm, { nowPlaying = false }, { go(Page.SEARCH) }, { go(Page.QUEUE) }, { adding = it })
            if (equalizer) EqualizerScreen({ equalizer = false }, { go(Page.SEARCH) })
        }
    }
    adding?.let { PlaylistDialog(vm, it) { adding = null } }
}

@Composable
private fun Songs(vm: PlayerViewModel, list: List<Song>, add: (Song) -> Unit) {
    if (list.isEmpty()) Text("Belum ada lagu di sini.", Modifier.padding(24.dp))
    LazyColumn(Modifier.fillMaxSize()) {
        itemsIndexed(list) { i, s -> SongRow(s, { vm.play(list, i) }) { add(s) } }
    }
}

@Composable
private fun Groups(groups: Map<String, List<Song>>, page: Page, open: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(groups.keys.sortedBy { it.lowercase() }) { key ->
            Row(Modifier.fillMaxWidth().clickable { open(key) }.padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (page == Page.ALBUMS) Art(groups[key]?.firstOrNull(), Modifier.size(56.dp), badge = true)
                else Icon(page.icon, null, Modifier.size(32.dp), tint = Color(page.color))
                Column(Modifier.padding(start = 16.dp)) {
                    Text(key.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${groups[key].orEmpty().size} lagu", color = Color.Gray)
                }
            }
        }
    }
}

@Composable
private fun Search(vm: PlayerViewModel, add: (Song) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    Column {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(16.dp), label = { Text("Judul, artis, atau album") }, singleLine = true)
        Songs(vm, vm.songs.filter { "${it.title} ${it.artist} ${it.album}".contains(query, ignoreCase = true) }, add)
    }
}

@Composable
private fun Settings(vm: PlayerViewModel, openEqualizer: () -> Unit) {
    val output by AudioStatus.state.collectAsState()
    val eq by Eq.state.collectAsState()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Audio", color = Purple)
        if (output.directBits > 0) {
            Text("USB DAC Direct aktif: seluruh efek audio di-bypass.", color = Purple)
        }
        Card(Modifier.fillMaxWidth().clickable(onClick = openEqualizer)) {
            Column(Modifier.padding(16.dp)) {
                Text("Equalizer")
                Text("Preset: ${eq.preset}", color = Color.Gray)
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Vacuum Tube (Suara Hangat Analog)", Modifier.weight(1f))
                    Switch(checked = eq.tube, onCheckedChange = { Eq.setTube(it) })
                }
                Text("Drive / Warmth: ${eq.drive.toInt()}%", color = Color.Gray)
                Slider(
                    value = eq.drive, onValueChange = { Eq.setDrive(it) }, onValueChangeFinished = { Eq.save() },
                    valueRange = 0f..100f, enabled = eq.tube
                )
            }
        }
        ClarityCard(eq)
        ExtraCards(eq)
        HiResCard(vm, output)
        Text("Pustaka", color = Purple)
        Text("${vm.songs.size} lagu terpindai")
        Button(onClick = { vm.scan() }) { Text("Pindai ulang") }
        Text("DAC USB: ${output.usbName ?: "tidak terhubung"}")
        Text("Mode bit-perfect butuh Android 14 atau lebih baru dan DAC yang didukung sistem. HP ini: Android ${android.os.Build.VERSION.RELEASE}.")
        Text("Di mode Direct volume aplikasi tidak diterapkan. Kecilkan volume DAC sebelum memutar.")
    }
}

@Composable
private fun HiResCard(vm: PlayerViewModel, output: OutputState) {
    val engine by EngineStatus.state.collectAsState()
    val eq by Eq.state.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var crash by remember {
        mutableStateOf(CrashLog.file(context).takeIf { it.exists() }?.readText())
    }
    val song = vm.current
    val direct = output.directBits > 0
    val dsp = !direct && (eq.tube || eq.gains.any { it != 0f } || (eq.clarity && eq.clarityLevel > 0f) || eq.bass || eq.psy || eq.lufs || eq.crossfeed || eq.dac || (eq.trim && (eq.preamp != 0f || eq.balance != 0f)))
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Hi-Res Audio Engine")
            Text("Berkas: ${song?.quality ?: "-"}")
            Text("Decoder: ${engine.decoder}")
            Text("Status jalur: ${pathLabel(output)}")
            if (direct) {
                Text("Jalur: USB DAC Direct ${output.directBits}-bit / ${output.directRate} Hz, DSP di-bypass")
            } else {
                Text("Keluaran decoder: ${engine.decoded} @ ${engine.inRate} Hz")
                Text("Pemrosesan: 32-bit float")
                Text("Keluaran (diminta ke Android): ${engine.outRate} Hz")
                Text(
                    if (engine.inRate == engine.outRate) "Resampler aplikasi: tidak dipakai"
                    else "Resampler aplikasi: sinc 64-bit, ${engine.inRate} ke ${engine.outRate} Hz"
                )
                Text("DSP: ${if (dsp) "aktif" else "bypass"}")
            }
            Text("Rate yang dilaporkan DAC: ${engine.dacRates}")
            Text(
                "Rate fisik di DAC tidak bisa dibaca aplikasi. Di bawah Android 14, mixer atau driver USB Android masih bisa mengubahnya.",
                color = Color.Gray
            )
            HdAndUsbSection()
            crash?.let { log ->
                Text("Crash terakhir:\n" + log.take(600), color = Color.Gray)
                Row {
                    TextButton(onClick = { clipboard.setText(AnnotatedString(log)) }) { Text("Salin log") }
                    TextButton(onClick = { CrashLog.file(context).delete(); crash = null }) { Text("Hapus") }
                }
            }
        }
    }
}

@Composable
private fun ClarityCard(eq: EqSettings) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Audio Clarity (Kejernihan Vokal & Detail)", Modifier.weight(1f))
                Switch(checked = eq.clarity, onCheckedChange = { Eq.setClarity(it) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Natural", "OZone+", "XHiFi").forEachIndexed { i, name ->
                    FilterChip(
                        selected = eq.clarityMode == i, enabled = eq.clarity,
                        onClick = { Eq.setClarityMode(i) }, label = { Text(name) }
                    )
                }
            }
            Text("Intensitas: ${eq.clarityLevel.toInt()}%", color = Color.Gray)
            Slider(
                value = eq.clarityLevel, onValueChange = { Eq.setClarityLevel(it) },
                onValueChangeFinished = { Eq.save() }, valueRange = 0f..100f, enabled = eq.clarity
            )
        }
    }
}

@Composable
private fun EffectCard(title: String, on: Boolean, toggle: (Boolean) -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = toggle)
            }
            content()
        }
    }
}

@Composable
private fun Level(label: String, value: Float, range: ClosedFloatingPointRange<Float>, on: Boolean, change: (Float) -> Unit) {
    Text(label, color = Color.Gray)
    Slider(value = value, onValueChange = change, onValueChangeFinished = { Eq.save() }, valueRange = range, enabled = on)
}

@Composable
private fun ExtraCards(eq: EqSettings) {
    EffectCard("ViPER Bass Engine", eq.bass, { Eq.update(true) { copy(bass = it) } }) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Natural", "Pure Bass+", "Subwoofer").forEachIndexed { i, name ->
                FilterChip(
                    selected = eq.bassMode == i, enabled = eq.bass,
                    onClick = { Eq.update(true) { copy(bassMode = i) } }, label = { Text(name) }
                )
            }
        }
        Level("Cut-Off: ${eq.bassCut.toInt()} Hz", eq.bassCut, 40f..120f, eq.bass) { v -> Eq.update { copy(bassCut = v) } }
        Level("Bass Gain: +${"%.1f".format(eq.bassGain)} dB", eq.bassGain, 0f..12f, eq.bass) { v -> Eq.update { copy(bassGain = v) } }
    }
    EffectCard("Psychoacoustic Bass Enhancement", eq.psy, { Eq.update(true) { copy(psy = it) } }) {
        Level("Intensitas: ${eq.psyLevel.toInt()}%", eq.psyLevel, 0f..100f, eq.psy) { v -> Eq.update { copy(psyLevel = v) } }
    }
    EffectCard("LUFS Targeting (Loudness Konsisten)", eq.lufs, { Eq.update(true) { copy(lufs = it) } }) {
        Level("Target: ${"%.1f".format(eq.lufsTarget)} LUFS", eq.lufsTarget, -23f..-9f, eq.lufs) { v -> Eq.update { copy(lufsTarget = v) } }
    }
    EffectCard("DAC Digital Filter (Karakter Transien)", eq.dac, { Eq.update(true) { copy(dac = it) } }) {
        Choices(listOf("Sharp Linear", "Slow Minimum Phase"), eq.dacMode, eq.dac) { Eq.update(true) { copy(dacMode = it) } }
    }
    EffectCard("BS2B Crossfeed (Akustik Speaker di Headphone)", eq.crossfeed, { Eq.update(true) { copy(crossfeed = it) } }) {
        Choices(
            listOf("Default / Chu Moy (700 Hz, 4,5 dB)", "J. Meier (650 Hz, 9,5 dB)", "Subtle Studio (700 Hz, 3 dB)"),
            eq.crossfeedPreset, eq.crossfeed
        ) { Eq.update(true) { copy(crossfeedPreset = it) } }
    }
    TrimCard(eq)
}

@Composable
private fun Choices(names: List<String>, selected: Int, on: Boolean, choose: (Int) -> Unit) {
    Column {
        names.forEachIndexed { i, name ->
            FilterChip(selected = selected == i, enabled = on, onClick = { choose(i) }, label = { Text(name) })
        }
    }
}

@Composable
private fun TrimCard(eq: EqSettings) {
    EffectCard("Pre-Amp & Keseimbangan Stereo (L/R Balance)", eq.trim, { Eq.update(true) { copy(trim = it) } }) {
        TextButton(onClick = { Eq.update(true) { copy(preamp = 0f, balance = 0f) } }, modifier = Modifier.align(Alignment.End)) {
            Text("Reset ke 0")
        }
        Level("Pre-Amp: ${"%+.1f".format(eq.preamp)} dB", eq.preamp, -12f..12f, eq.trim) { v ->
            Eq.update { copy(preamp = kotlin.math.round(v * 2f) / 2f) }
        }
        val percent = kotlin.math.round(eq.balance).toInt()
        val position = when {
            percent < 0 -> "L ${-percent}%"
            percent > 0 -> "R $percent%"
            else -> "Center (0%)"
        }
        Level("Balance: $position", eq.balance, -100f..100f, eq.trim) { v ->
            Eq.update { copy(balance = kotlin.math.round(v)) }
        }
    }
}
