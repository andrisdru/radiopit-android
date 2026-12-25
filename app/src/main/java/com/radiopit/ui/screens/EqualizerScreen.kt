package com.radiopit.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.radiopit.audiofx.EqualizerController
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqualizerScreen(
    onBack: () -> Unit,
    /** Name of the remote player this EQ is currently driving, or null when it drives this phone. */
    remoteDevice: String? = null,
    /** That player is in bit-perfect mode, where it applies no EQ at all. */
    remoteBitPerfect: Boolean = false
) {
    val state by EqualizerController.state.collectAsState()
    // USB direct output bypasses the EQ on this phone, so the controls go inert whatever the switch
    // says. A remote player is unaffected by that, but a bit-perfect one ignores the EQ entirely.
    val localBypass = state.bypassed && remoteDevice == null
    val eqActive = state.enabled && !localBypass && !remoteBitPerfect

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Equalizer") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(
                        onClick = { EqualizerController.reset() },
                        enabled = eqActive
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Reset to flat")
                    }
                    Switch(
                        checked = state.enabled,
                        onCheckedChange = { EqualizerController.setEnabled(it) },
                        enabled = !localBypass && !remoteBitPerfect
                    )
                    Spacer(Modifier.width(8.dp))
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            if (remoteDevice != null) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(
                        if (remoteBitPerfect) "$BIT_PERFECT_NOTE on $remoteDevice. Switch it to Normal " +
                            "mode in Playing on… to use the equalizer."
                        else "These settings are sent to $remoteDevice while it is selected in Playing on….",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
            if (localBypass) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(
                        "USB direct output is on, so the equalizer is bypassed. Turn it off in " +
                            "Settings to use the equalizer again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
                Spacer(Modifier.height(16.dp))
            }
            Text("Presets", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // A hand-tweaked curve matches no preset; surface that as a non-selectable chip so
                // the row never looks like nothing is applied.
                if (state.presetName == EqualizerController.CUSTOM_PRESET) {
                    FilterChip(
                        selected = true,
                        onClick = {},
                        label = { Text(EqualizerController.CUSTOM_PRESET) },
                        enabled = eqActive
                    )
                }
                EqualizerController.PRESETS.keys.forEach { name ->
                    FilterChip(
                        selected = state.presetName == name,
                        onClick = { EqualizerController.applyPreset(name) },
                        label = { Text(name) },
                        enabled = eqActive
                    )
                }
            }

            Spacer(Modifier.height(24.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Bands", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.width(8.dp))
                Text(
                    "${state.centerFreqs.size}-band · matches the web player",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(8.dp))

            state.centerFreqs.forEachIndexed { band, freqHz ->
                val gain = state.gainsDb.getOrElse(band) { 0f }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        formatFreq(freqHz),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.width(64.dp)
                    )
                    Slider(
                        value = gain,
                        onValueChange = { EqualizerController.setGain(band, it.roundToInt().toFloat()) },
                        valueRange = state.minGainDb..state.maxGainDb,
                        // 1 dB detents across the ±12 dB range, like the web sliders.
                        steps = (state.maxGainDb - state.minGainDb).toInt() - 1,
                        enabled = eqActive,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        formatGain(gain),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.width(52.dp),
                        textAlign = TextAlign.End
                    )
                }
            }

            if (remoteDevice == null) {
                Spacer(Modifier.height(16.dp))
                Text(
                    "Applies to playback on this device. Casting sends the untouched stream, so the " +
                        "equalizer has no effect while casting.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun formatFreq(hz: Int): String =
    if (hz >= 1000) "${hz / 1000} kHz" else "$hz Hz"

private fun formatGain(db: Float): String {
    val rounded = db.roundToInt()
    return if (rounded > 0) "+$rounded dB" else "$rounded dB"
}
