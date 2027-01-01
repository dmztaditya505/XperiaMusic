package com.dmztaditya.xperiamusic

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private val Dark = Color(0xFF121316)
private val Accent = Color(0xFF8AB4F8)
private val Track = Color(0xFF4A4A4A)
private val Tick = Color(0xFF66696E)

@Composable
private fun GainSlider(value: Float, vertical: Boolean, label: String, modifier: Modifier, onChange: (Float) -> Unit) {
    val change by rememberUpdatedState(onChange)
    fun toDb(fraction: Float) = (((fraction.coerceIn(0f, 1f) * 20f - 10f) * 2).roundToInt() / 2f)

    Canvas(
        modifier
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, -10f..10f)
                setProgress { change(it.coerceIn(-10f, 10f)); Eq.save(); true }
            }
            .pointerInput(vertical) {
                val pad = 16.dp.toPx()
                fun set(p: Offset) = change(
                    toDb(
                        if (vertical) 1f - (p.y - pad) / (size.height - 2 * pad)
                        else (p.x - pad) / (size.width - 2 * pad)
                    )
                )
                detectTapGestures { set(it); Eq.save() }
            }
            .pointerInput(vertical) {
                val pad = 16.dp.toPx()
                fun set(p: Offset) = change(
                    toDb(
                        if (vertical) 1f - (p.y - pad) / (size.height - 2 * pad)
                        else (p.x - pad) / (size.width - 2 * pad)
                    )
                )
                detectDragGestures(onDragEnd = { Eq.save() }, onDragCancel = { Eq.save() }) { event, _ -> set(event.position) }
            }
    ) {
        val pad = 16.dp.toPx()
        val length = (if (vertical) size.height else size.width) - 2 * pad
        val mid = if (vertical) size.width / 2 else size.height / 2
        val half = 22.dp.toPx()
        fun point(f: Float) = if (vertical) Offset(mid, pad + (1f - f) * length) else Offset(pad + f * length, mid)
        for (i in 0..10) {
            val p = point(i / 10f)
            val d = if (vertical) Offset(half, 0f) else Offset(0f, half)
            drawLine(Tick, p - d, p + d, if (i == 5) 2.dp.toPx() else 1.dp.toPx())
        }
        val thumb = point((value + 10f) / 20f)
        drawLine(Track, point(0f), point(1f), 8.dp.toPx(), StrokeCap.Round)
        drawLine(Accent, point(0f), thumb, 8.dp.toPx(), StrokeCap.Round)
        drawCircle(Accent, 13.dp.toPx(), thumb)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqualizerScreen(back: () -> Unit, search: () -> Unit) {
    val settings by Eq.state.collectAsState()
    val output by AudioStatus.state.collectAsState()
    var menu by remember { mutableStateOf(false) }
    val gains = settings.gains

    Surface(Modifier.fillMaxSize(), color = Dark, contentColor = Color.White) {
        Column(Modifier.statusBarsPadding().navigationBarsPadding()) {
            TopAppBar(
                title = { Text("Equalizer") },
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.Rounded.ArrowBack, "Kembali") } },
                actions = { IconButton(onClick = search) { Icon(Icons.Rounded.Search, "Cari") } },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Dark, titleContentColor = Color.White,
                    navigationIconContentColor = Color.White, actionIconContentColor = Color.White
                )
            )
            BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                val width = maxWidth
                Column(Modifier.clickable { menu = true }) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(settings.preset, Modifier.weight(1f), fontSize = 18.sp)
                        Icon(Icons.Rounded.KeyboardArrowDown, "Pilih preset")
                    }
                    HorizontalDivider(color = Color.White)
                }
                DropdownMenu(menu, { menu = false }, Modifier.width(width)) {
                    EQ_PRESETS.keys.forEach { name ->
                        DropdownMenuItem(text = { Text(name) }, onClick = { Eq.choose(name); menu = false })
                    }
                }
            }
            if (output.directBits > 0) {
                Text(
                    "EQ dan Vacuum Tube di-bypass oleh mode USB DAC Direct. Sinyal dikirim ke DAC tanpa diproses.",
                    Modifier.padding(16.dp), color = Accent, fontSize = 13.sp
                )
            }
            Row(Modifier.weight(1f).fillMaxWidth().padding(vertical = 16.dp)) {
                Column(
                    Modifier.fillMaxHeight().width(40.dp).padding(top = 6.dp, bottom = 30.dp),
                    verticalArrangement = Arrangement.SpaceBetween, horizontalAlignment = Alignment.CenterHorizontally
                ) { listOf("+10", "0", "-10").forEach { Text(it, fontSize = 12.sp) } }
                listOf("400", "1k", "2,5k", "6k", "16kHz").forEachIndexed { i, name ->
                    Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                        GainSlider(gains[i], true, name, Modifier.weight(1f).fillMaxWidth()) { Eq.setGain(i, it) }
                        Text(name, Modifier.padding(top = 8.dp), color = Color.Gray, fontSize = 13.sp)
                    }
                }
            }
            HorizontalDivider(color = Color(0xFF34363B))
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("CLEAR\nBASS", fontSize = 15.sp, lineHeight = 17.sp)
                Column(Modifier.weight(1f).padding(start = 12.dp)) {
                    GainSlider(gains[5], false, "Clear Bass", Modifier.fillMaxWidth().height(56.dp)) { Eq.setGain(5, it) }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        listOf("-10", "0", "+10").forEach { Text(it, fontSize = 12.sp) }
                    }
                }
            }
        }
    }
}
