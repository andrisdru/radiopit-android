package com.radiopit.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.radiopit.data.model.RemoteDevice
import com.radiopit.data.remote.RemoteController
import com.radiopit.ui.viewmodel.RadioViewModel
import kotlin.math.roundToInt

/**
 * The "Playing on…" entry point: a speaker icon that opens a sheet listing this phone and every
 * player the account has online. Draws nothing at all unless the server speaks the remote-control
 * protocol and a player is online, so against an older server the screens look exactly as before.
 */
@Composable
fun RemoteDeviceButton(
    viewModel: RadioViewModel,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 48.dp,
    iconSize: Dp = 24.dp
) {
    val available by viewModel.remote.remoteAvailable.collectAsState()
    val active by viewModel.remote.activeDevice.collectAsState()
    var open by remember { mutableStateOf(false) }

    // The sheet is only composed while a player is online; without this, "open" would stay true
    // through the gap and the sheet would pop up unasked when a player came back.
    LaunchedEffect(available) { if (!available) open = false }

    if (!available) return

    IconButton(onClick = { open = true }, modifier = modifier.size(buttonSize)) {
        Icon(
            Icons.Default.Speaker,
            contentDescription = "Playing on…",
            tint = if (active != null) MaterialTheme.colorScheme.primary else LocalContentColor.current,
            modifier = Modifier.size(iconSize)
        )
    }
    if (open) RemoteSheet(viewModel, onDismiss = { open = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteSheet(viewModel: RadioViewModel, onDismiss: () -> Unit) {
    val players by viewModel.remote.players.collectAsState()
    val active by viewModel.remote.activeDevice.collectAsState()

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
        ) {
            Text("Playing on", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))

            DeviceRow(
                icon = Icons.Default.PhoneAndroid,
                name = "This phone",
                subtitle = null,
                selected = active == null,
                onClick = { viewModel.selectRemote(null); onDismiss() }
            )
            players.forEach { device ->
                DeviceRow(
                    icon = if (device.kind == "web") Icons.Default.Language else Icons.Default.Speaker,
                    name = device.name,
                    subtitle = remoteStatusLine(device, withName = false),
                    selected = active?.deviceId == device.deviceId,
                    onClick = { viewModel.selectRemote(device.deviceId) }
                )
            }

            active?.let { device ->
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                RemoteControls(viewModel, device)
            }
        }
    }
}

@Composable
private fun DeviceRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    name: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp)
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(12.dp))
        Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Mode and volume for the selected player — the two things only it can answer for. */
@Composable
private fun RemoteControls(viewModel: RadioViewModel, device: RemoteDevice) {
    val mode = device.state?.mode
    val bitPerfect = mode == RemoteController.MODE_BITPERFECT

    Text(
        remoteStatusLine(device),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(12.dp))

    // With the flag off the chips still appear for a player that already reports bit-perfect: the
    // notes tell the user to switch to Normal, and that must always be possible.
    if (SHOW_MODE_TOGGLE || bitPerfect) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = bitPerfect,
                onClick = { viewModel.remote.setMode(RemoteController.MODE_BITPERFECT) },
                label = { Text("Bit-perfect") }
            )
            FilterChip(
                selected = mode == RemoteController.MODE_NORMAL,
                onClick = { viewModel.remote.setMode(RemoteController.MODE_NORMAL) },
                label = { Text("Normal") }
            )
        }
        Spacer(Modifier.height(12.dp))
    }

    if (bitPerfect) {
        // Volume and EQ would change the samples, which is the one thing this mode promises not to do.
        Text(
            BIT_PERFECT_NOTE,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        // The slider shows what the player last reported, and follows it when someone else changes
        // the volume; while a finger is on it the finger wins.
        val reported = device.state?.volume?.toFloat()
        var volume by remember(device.deviceId) { mutableFloatStateOf(reported ?: 100f) }
        var dragging by remember { mutableStateOf(false) }
        LaunchedEffect(reported) { if (reported != null && !dragging) volume = reported }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Volume", style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(64.dp))
            Slider(
                value = volume,
                onValueChange = { dragging = true; volume = it },
                onValueChangeFinished = {
                    dragging = false
                    // Nothing was sent (not connected): show what the player still has, not a
                    // volume it never heard about.
                    if (!viewModel.remote.setVolume(volume.roundToInt())) {
                        reported?.let { volume = it }
                    }
                },
                valueRange = 0f..100f,
                modifier = Modifier.weight(1f)
            )
            Text(
                "${volume.roundToInt()}",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.width(36.dp)
            )
        }
        Text(
            "The equalizer on this phone applies to ${device.name}.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

const val BIT_PERFECT_NOTE = "Bit-perfect: volume and EQ off"

/**
 * The Bit-perfect / Normal chips. Off until a player that can really switch modes exists (the
 * headless player): another phone or a browser tab is always "normal", so the chips would only offer
 * a mode nothing can honour. A player that reports bit-perfect still locks volume and EQ, and gets
 * the chips whatever this flag says, so the "switch to Normal" note is never a dead end.
 */
private const val SHOW_MODE_TOGGLE = false

/**
 * One line about a player, e.g. `Playing on Living room Pi · Topping D10 · Bit-perfect`. [withName]
 * is off in the picker rows, where the name is already the row's title.
 */
fun remoteStatusLine(device: RemoteDevice, withName: Boolean = true): String {
    val state = device.state
    val label = when (state?.state) {
        "playing" -> "Playing"
        "paused" -> "Paused"
        "connecting" -> "Connecting…"
        "error" -> "Error"
        "stopped" -> "Stopped"
        else -> "Idle"
    }
    val parts = mutableListOf(if (withName) "$label on ${device.name}" else label)
    state?.output?.takeIf { it.isNotBlank() }?.let { parts += it }
    when (state?.mode) {
        RemoteController.MODE_BITPERFECT -> parts += "Bit-perfect"
        RemoteController.MODE_NORMAL -> state?.volume?.let { parts += "Vol ${it.roundToInt()}" }
    }
    return parts.joinToString(" · ")
}
