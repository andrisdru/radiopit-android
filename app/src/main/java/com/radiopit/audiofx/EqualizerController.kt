package com.radiopit.audiofx

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns the app's [EqualizerProcessor] and its persisted settings. The processor is installed into
 * ExoPlayer's audio sink by [com.radiopit.service.RadioPlayerService]; the Equalizer UI reads and
 * writes through this controller.
 *
 * Bands, gain range and presets mirror the web player (`web/public/viz/eq.js`) so a curve dialled
 * in on one sounds the same on the other. Settings live in a small SharedPreferences (local-only)
 * so they can be restored synchronously before the first buffer is processed.
 */
object EqualizerController {

    /** Preset gain tables (dB per band) — identical to EQ_PRESETS in eq.js. */
    val PRESETS: Map<String, FloatArray> = linkedMapOf(
        //                     31   62  125  250  500   1k   2k   4k   8k  16k
        "Flat" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
        "Rock" to floatArrayOf(4f, 3f, 2f, 0f, -1f, 0f, 1f, 3f, 4f, 4f),
        "Pop" to floatArrayOf(-1f, -1f, 0f, 2f, 3f, 3f, 1f, 0f, -1f, -1f),
        "Jazz" to floatArrayOf(3f, 2f, 1f, 2f, 0f, -1f, 0f, 1f, 2f, 3f),
        "Classical" to floatArrayOf(3f, 3f, 2f, 1f, -1f, -1f, 0f, 2f, 3f, 3f),
        "Dance" to floatArrayOf(4f, 5f, 3f, 0f, 1f, 2f, 3f, 2f, 1f, 0f),
        "Bass Boost" to floatArrayOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
        "Treble Boost" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 2f, 4f, 5f, 6f),
        "Vocal" to floatArrayOf(-2f, -1f, 0f, 2f, 4f, 4f, 3f, 1f, 0f, -1f),
        "Acoustic" to floatArrayOf(3f, 3f, 2f, 0f, 1f, 1f, 2f, 3f, 2f, 1f),
        "Electronic" to floatArrayOf(4f, 4f, 1f, 0f, -1f, 1f, 0f, 1f, 3f, 4f),
        "Loudness" to floatArrayOf(5f, 4f, 0f, 0f, -1f, 0f, 0f, 1f, 4f, 5f),
    )

    const val CUSTOM_PRESET = "Custom"

    data class EqState(
        val enabled: Boolean = false,
        /** USB direct output is on, so the EQ is bypassed whatever [enabled] says. */
        val bypassed: Boolean = false,
        val centerFreqs: List<Int> = EqualizerProcessor.FREQS.toList(),
        val gainsDb: List<Float> = List(EqualizerProcessor.FREQS.size) { 0f },
        val presetName: String = "Flat",
        val minGainDb: Float = EqualizerProcessor.MIN_GAIN_DB,
        val maxGainDb: Float = EqualizerProcessor.MAX_GAIN_DB
    )

    private const val PREFS = "eq_prefs"
    private const val K_ENABLED = "enabled"
    private const val K_GAINS = "gains_db"

    /** Installed into the audio sink once, when the player is built. */
    val processor = EqualizerProcessor()

    private var appContext: Context? = null
    private var gains = FloatArray(EqualizerProcessor.FREQS.size)
    private var bypassed = false

    private val _state = MutableStateFlow(EqState())
    val state: StateFlow<EqState> = _state.asStateFlow()

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val p = prefs()
        val enabled = p?.getBoolean(K_ENABLED, false) ?: false
        gains = parseGains(p?.getString(K_GAINS, null))
        processor.setGains(gains)
        publish(enabled)
    }

    private fun prefs() = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun setEnabled(enabled: Boolean) {
        prefs()?.edit()?.putBoolean(K_ENABLED, enabled)?.apply()
        publish(enabled)
    }

    /**
     * USB direct output and EQ are mutually exclusive: while it is on the processor stays
     * pass-through and the user's own EQ switch is left alone, so turning it off restores the
     * previous curve.
     */
    fun setBypassed(on: Boolean) {
        bypassed = on
        publish(_state.value.enabled)
    }

    fun setGain(band: Int, gainDb: Float) {
        if (band !in gains.indices) return
        gains[band] = gainDb.coerceIn(EqualizerProcessor.MIN_GAIN_DB, EqualizerProcessor.MAX_GAIN_DB)
        pushGains()
    }

    fun applyPreset(name: String) {
        val preset = PRESETS[name] ?: return
        gains = preset.copyOf()
        pushGains()
    }

    fun reset() = applyPreset("Flat")

    // A curve a remote controller (a web tab on the same account) has set on this phone. It goes
    // straight to the processor and touches neither the saved settings nor [state], so the user's own
    // EQ screen and stored curve are unaffected, and nothing that watches [state] can mistake it for
    // a local edit. Any local EQ change, or [clearRemoteOverride], takes the processor back.
    private var remoteOverride = false

    /** Applies a curve from a remote controller without saving it. */
    fun setRemoteOverride(gainsDb: List<Float>, enabled: Boolean) {
        val g = FloatArray(EqualizerProcessor.FREQS.size) {
            gainsDb.getOrElse(it) { 0f }.coerceIn(EqualizerProcessor.MIN_GAIN_DB, EqualizerProcessor.MAX_GAIN_DB)
        }
        remoteOverride = true
        processor.setGains(g)
        processor.setEnabled(enabled && !bypassed)
    }

    /** Puts the user's own saved curve back. A no-op when no remote curve is active. */
    fun clearRemoteOverride() {
        if (!remoteOverride) return
        publish(_state.value.enabled)
    }

    private fun pushGains() {
        processor.setGains(gains)
        prefs()?.edit()?.putString(K_GAINS, gains.joinToString(",") { it.toString() })?.apply()
        publish(_state.value.enabled)
    }

    private fun publish(enabled: Boolean) {
        // Every path back to the user's own settings goes through here, which is what ends a remote
        // curve: the processor gets the saved gains again, not whatever the controller last sent.
        remoteOverride = false
        processor.setGains(gains)
        processor.setEnabled(enabled && !bypassed)
        _state.value = EqState(
            enabled = enabled,
            bypassed = bypassed,
            gainsDb = gains.toList(),
            presetName = matchPreset()
        )
    }

    /** Name of the preset the current gains match exactly, else [CUSTOM_PRESET]. */
    private fun matchPreset(): String =
        PRESETS.entries.firstOrNull { (_, vals) -> vals.contentEquals(gains) }?.key ?: CUSTOM_PRESET

    /**
     * Reads the persisted CSV. Anything with the wrong band count is discarded — this also drops
     * settings written by the old platform-Equalizer implementation, which stored device-dependent
     * band levels in millibels.
     */
    private fun parseGains(csv: String?): FloatArray {
        val size = EqualizerProcessor.FREQS.size
        val parsed = csv?.split(",")?.mapNotNull { it.trim().toFloatOrNull() }
        if (parsed == null || parsed.size != size) return FloatArray(size)
        return FloatArray(size) {
            parsed[it].coerceIn(EqualizerProcessor.MIN_GAIN_DB, EqualizerProcessor.MAX_GAIN_DB)
        }
    }
}
