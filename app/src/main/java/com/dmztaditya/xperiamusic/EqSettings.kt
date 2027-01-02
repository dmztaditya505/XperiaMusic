package com.dmztaditya.xperiamusic

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val Context.eqData by preferencesDataStore(
    "equalizer",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

private fun Float.safe(min: Float, max: Float, default: Float) = if (isFinite()) coerceIn(min, max) else default

private fun EqSettings.sanitized() = copy(
    custom = custom.map { it.safe(-10f, 10f, 0f) },
    drive = drive.safe(0f, 100f, 50f), clarityLevel = clarityLevel.safe(0f, 100f, 35f),
    bassCut = bassCut.safe(40f, 120f, 60f), bassGain = bassGain.safe(0f, 12f, 4f),
    psyLevel = psyLevel.safe(0f, 100f, 40f), lufsTarget = lufsTarget.safe(-23f, -9f, -14f),
    preamp = preamp.safe(-12f, 12f, 0f), balance = balance.safe(-100f, 100f, 0f)
)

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
    val tube: Boolean = false, val drive: Float = 50f,
    val clarity: Boolean = false, val clarityMode: Int = 0, val clarityLevel: Float = 35f,
    val bass: Boolean = false, val bassMode: Int = 0, val bassCut: Float = 60f, val bassGain: Float = 4f,
    val psy: Boolean = false, val psyLevel: Float = 40f,
    val lufs: Boolean = false, val lufsTarget: Float = -14f,
    val crossfeed: Boolean = false, val crossfeedPreset: Int = 0,
    val dac: Boolean = false, val dacMode: Int = 0,
    val trim: Boolean = false, val preamp: Float = 0f, val balance: Float = 0f
) {
    val active get() = preset != EQ_OFF || tube || clarity || bass || psy || lufs || crossfeed || dac || trim
    val trimValues: FloatArray get() = floatArrayOf(if (trim) 1f else 0f, preamp, balance / 100f)
    val spatial: FloatArray get() = floatArrayOf(
        if (crossfeed) 1f else 0f, crossfeedPreset.toFloat(), if (dac) 1f else 0f, dacMode.toFloat()
    )
    val extras: FloatArray get() = floatArrayOf(
        if (bass) 1f else 0f, bassMode.toFloat(), bassCut, bassGain,
        if (psy) 1f else 0f, psyLevel / 100f, if (lufs) 1f else 0f, lufsTarget
    )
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
    private val clarityKey = booleanPreferencesKey("clarity")
    private val clarityModeKey = intPreferencesKey("clarity_mode")
    private val clarityLevelKey = floatPreferencesKey("clarity_level")
    private val bassKey = booleanPreferencesKey("bass")
    private val bassModeKey = intPreferencesKey("bass_mode")
    private val bassCutKey = floatPreferencesKey("bass_cut")
    private val bassGainKey = floatPreferencesKey("bass_gain")
    private val psyKey = booleanPreferencesKey("psy")
    private val psyLevelKey = floatPreferencesKey("psy_level")
    private val lufsKey = booleanPreferencesKey("lufs")
    private val lufsTargetKey = floatPreferencesKey("lufs_target")
    private val crossfeedKey = booleanPreferencesKey("crossfeed")
    private val crossfeedPresetKey = intPreferencesKey("crossfeed_preset")
    private val dacKey = booleanPreferencesKey("dac_filter")
    private val dacModeKey = intPreferencesKey("dac_filter_mode")
    private val trimKey = booleanPreferencesKey("trim")
    private val preampKey = floatPreferencesKey("preamp")
    private val balanceKey = floatPreferencesKey("balance")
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
                    saved[tubeKey] ?: false, saved[driveKey] ?: 50f,
                    saved[clarityKey] ?: false, saved[clarityModeKey] ?: 0, saved[clarityLevelKey] ?: 35f,
                    saved[bassKey] ?: false, saved[bassModeKey] ?: 0, saved[bassCutKey] ?: 60f, saved[bassGainKey] ?: 4f,
                    saved[psyKey] ?: false, saved[psyLevelKey] ?: 40f,
                    saved[lufsKey] ?: false, saved[lufsTargetKey] ?: -14f,
                    saved[crossfeedKey] ?: false, saved[crossfeedPresetKey] ?: 0,
                    saved[dacKey] ?: false, saved[dacModeKey] ?: 0,
                    saved[trimKey] ?: false, saved[preampKey] ?: 0f, saved[balanceKey] ?: 0f
                ).sanitized()
            )
        }
    }

    private fun apply(settings: EqSettings) {
        NativeEq.setGains(settings.params)
        NativeEq.setExtras(settings.extras)
        NativeEq.setSpatial(settings.spatial)
        NativeEq.setTrim(settings.trimValues)
        NativeEq.setClarity(settings.clarityMode, if (settings.clarity) settings.clarityLevel / 100f else 0f)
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

    fun setClarity(on: Boolean) {
        touched = true
        apply(state.value.copy(clarity = on))
        save()
    }

    fun setClarityMode(mode: Int) {
        touched = true
        apply(state.value.copy(clarityMode = mode))
        save()
    }

    fun setClarityLevel(percent: Float) {
        touched = true
        apply(state.value.copy(clarityLevel = percent))
    }

    fun update(persist: Boolean = false, change: EqSettings.() -> EqSettings) {
        touched = true
        apply(state.value.change())
        if (persist) save()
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
                    it[clarityKey] = s.clarity
                    it[clarityModeKey] = s.clarityMode
                    it[clarityLevelKey] = s.clarityLevel
                    it[bassKey] = s.bass
                    it[bassModeKey] = s.bassMode
                    it[bassCutKey] = s.bassCut
                    it[bassGainKey] = s.bassGain
                    it[psyKey] = s.psy
                    it[psyLevelKey] = s.psyLevel
                    it[lufsKey] = s.lufs
                    it[lufsTargetKey] = s.lufsTarget
                    it[crossfeedKey] = s.crossfeed
                    it[crossfeedPresetKey] = s.crossfeedPreset
                    it[dacKey] = s.dac
                    it[dacModeKey] = s.dacMode
                    it[trimKey] = s.trim
                    it[preampKey] = s.preamp
                    it[balanceKey] = s.balance
                }
            }
        }
    }
}
