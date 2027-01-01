package com.dmztaditya.xperiamusic

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val Context.eqData by preferencesDataStore("equalizer")

const val EQ_OFF = "Nonaktif"
const val EQ_CUSTOM = "Custom"

// Urutan: 400, 1k, 2,5k, 6k, 16k, Clear Bass
private val flat = List(6) { 0f }
val EQ_PRESETS: Map<String, List<Float>> = linkedMapOf(
    EQ_OFF to flat,
    EQ_CUSTOM to flat,
    "Pop" to listOf(-1f, 2f, 3f, 1f, -1f, 1f),
    "Rock" to listOf(-1f, -1f, 1f, 3f, 4f, 3f),
    "Jazz" to listOf(1f, -1f, 1f, 2f, 3f, 2f),
    "Vocal" to listOf(-1f, 3f, 4f, 1f, -1f, -2f),
    "Bass Boost" to listOf(0f, 0f, 0f, 0f, 0f, 7f)
)

data class EqSettings(
    val preset: String = EQ_OFF, val custom: List<Float> = flat,
    val tube: Boolean = false, val drive: Float = 50f
) {
    val active get() = preset != EQ_OFF || tube
    // 5 band, Clear Bass, drive tube 0..1 (-1 = mati)
    val params: FloatArray get() = (gains + if (tube) drive / 100f else -1f).toFloatArray()
    val gains: List<Float> get() = if (preset == EQ_CUSTOM) custom else EQ_PRESETS[preset] ?: flat
}

object Eq {
    val state = MutableStateFlow(EqSettings())
    val enabled get() = state.value.active

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val presetKey = stringPreferencesKey("preset")
    private val customKey = stringPreferencesKey("custom")
    private val tubeKey = booleanPreferencesKey("tube")
    private val driveKey = floatPreferencesKey("drive")
    private var loaded = false
    private var touched = false
    private var app: Context? = null

    fun init(context: Context) {
        if (loaded) return
        loaded = true
        app = context.applicationContext
        scope.launch {
            val saved = runCatching { context.applicationContext.eqData.data.first() }.getOrNull() ?: return@launch
            if (touched) return@launch
            val custom = saved[customKey]?.split(",")?.mapNotNull { it.toFloatOrNull() }
            apply(
                EqSettings(
                    saved[presetKey] ?: EQ_OFF, if (custom?.size == 6) custom else flat,
                    saved[tubeKey] ?: false, saved[driveKey] ?: 50f
                )
            )
        }
    }

    private fun apply(settings: EqSettings) {
        NativeEq.setGains(settings.params)
        state.value = settings
    }

    fun choose(preset: String) {
        touched = true
        apply(state.value.copy(preset = preset))
        save()
    }

    /** Menggeser slider mana pun memindahkan preset ke Custom. */
    fun setGain(index: Int, db: Float) {
        touched = true
        val gains = state.value.gains.toMutableList().also { it[index] = db }
        apply(state.value.copy(preset = EQ_CUSTOM, custom = gains))
    }

    fun setTube(on: Boolean) {
        touched = true
        apply(state.value.copy(tube = on))
        save()
    }

    fun setDrive(percent: Float) {
        touched = true
        apply(state.value.copy(drive = percent))
    }

    fun save() {
        val context = app ?: return
        val s = state.value
        scope.launch {
            runCatching {
                context.eqData.edit {
                    it[presetKey] = s.preset
                    it[customKey] = s.custom.joinToString(",")
                    it[tubeKey] = s.tube
                    it[driveKey] = s.drive
                }
            }
        }
    }
}
