package com.radiopit.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.radiopit.ui.viewmodel.RadioViewModel
import com.radiopit.usb.UsbDirectController

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(viewModel: RadioViewModel, onBack: () -> Unit) {
    val proxyStreams by viewModel.proxyStreams.collectAsState()
    val usbDirect by viewModel.usbDirect.collectAsState()
    val usbState by UsbDirectController.state.collectAsState()
    val saveHistory by viewModel.saveHistory.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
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
            Text("Streaming", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Play through proxy", style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Route streams through the RadioPit server instead of connecting to the " +
                            "station directly, the same way the web player does. Try this when a " +
                            "station will not start or keeps dropping. Plain streams cast to a " +
                            "TV go through the server too.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = proxyStreams,
                    onCheckedChange = { viewModel.setProxyStreams(it) }
                )
            }

            if (proxyStreams) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(
                        "Song titles and cover art still work while proxying — they come from " +
                            "the server, so they can appear up to 15 seconds late.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                "Takes effect the next time you start a station.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(24.dp))
            Text("Audio", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))

            val context = LocalContext.current
            // Live device/permission status while this screen is open. RadioApplication owns
            // switching the feature itself on and off.
            DisposableEffect(Unit) {
                UsbDirectController.watch(context)
                onDispose { UsbDirectController.unwatch(context) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("USB direct output (experimental)", style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Bit-perfect playback to a USB DAC: the app's own USB audio driver sends the audio " +
                            "straight to it, skipping Android's audio system entirely: no resampling, " +
                            "no mixing, no equalizer, " +
                            "no software volume. Set the volume on the DAC or amplifier. While it is " +
                            "playing, other apps and system sounds cannot use the DAC. If the DAC " +
                            "cannot take a station's format as it is, the app falls back to normal output.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(checked = usbDirect, onCheckedChange = { viewModel.setUsbDirect(it) })
            }
            if (usbDirect) {
                Spacer(Modifier.height(8.dp))
                val status = when {
                    usbState.activeInfo != null -> "Playing to ${usbState.deviceName ?: "the DAC"}: ${usbState.activeInfo}"
                    usbState.deviceName == null -> "No USB audio device connected."
                    !usbState.hasPermission -> "${usbState.deviceName} found. Android needs your permission to let the app use it."
                    usbState.lastIssue != null -> "${usbState.deviceName} ready, but not used: ${usbState.lastIssue}"
                    else -> "${usbState.deviceName} ready. Start a station to play through it."
                }
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                if (usbState.deviceName != null && !usbState.hasPermission) {
                    TextButton(onClick = { UsbDirectController.requestPermission(context) }) {
                        Text("Allow USB access")
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
            Text("Song History", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Save song history", style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Keep a record of songs played on your stations, synced to your account " +
                            "and available from the web player too. Turn this off to stop saving " +
                            "new songs.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = saveHistory,
                    onCheckedChange = { viewModel.setSaveHistory(it) }
                )
            }
        }
    }
}
