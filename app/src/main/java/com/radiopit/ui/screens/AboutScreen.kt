package com.radiopit.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.radiopit.BuildConfig
import com.radiopit.ui.viewmodel.RadioViewModel

private val faqs = listOf(
    "What is RadioPit?" to
        "RadioPit is a personal internet radio manager. Add stream URLs, organize them into playlists, and play them on Android or in your browser — all synced through a simple key.",
    "What is the RadioPit key?" to
        "Your key gives you access to your library on every device. There's no email or password, so the key is also how you get your library back — save it in your password manager or notes. Anyone with your key can open your library, and if you lose it, RadioPit cannot recover it. Find it any time under ⋮ → Your Key.",
    "How do I use my library on a new device?" to
        "Open RadioPit, choose I already have a key, and paste your saved key. Your stations and playlists will load automatically.",
    "How do I add a radio station?" to
        "Tap the + button. You can search the community radio directory or enter a stream URL manually. Most stations use an MP3, AAC, or HLS stream URL.",
    "How do I see the album art full-screen?" to
        "Tap the station name or artwork in the player bar at the bottom. That opens Now Playing: cover art at the size of the screen, the current artist and title, and large play, stop and station buttons — handy on a tablet or a car head unit. The display stays awake while it is open.",
    "How do playlists work?" to
        "Playlists let you group stations by genre, mood, or any category. You can share a playlist with others via a shareable link — they can import it into their own account.",
    "Is there a web version?" to
        "Yes! Visit https://radiopit.fm in your browser and connect with the same key. All your stations and playlists are instantly available on desktop too.",
    "Is my data private?" to
        "Your station list is stored on the RadioPit server and is only accessible with your key. No profile is required: you can use RadioPit without giving your name, email, phone number or password, and it doesn't use your data for advertising or profiling. The privacy policy describes the standard server logs we keep.",
)

private const val WEB_PLAYER_URL = "https://radiopit.fm"
private const val SOURCE_CODE_URL = "https://github.com/andrisdru/radiopit-android"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(viewModel: RadioViewModel, onBack: () -> Unit) {
    val expanded = remember { mutableStateListOf(*Array(faqs.size) { it == 0 }) }
    val uriHandler = LocalUriHandler.current
    val apiKey by viewModel.apiKey.collectAsState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("About / FAQ") },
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Also available as Web Player",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = WEB_PLAYER_URL,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Same stations & playlists — use your key to connect.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    // No browser installed, or one that refuses the link: do nothing, do not crash.
                    FilledTonalButton(onClick = { runCatching { uriHandler.openUri("$WEB_PLAYER_URL/#login=$apiKey") } }) {
                        Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Open")
                    }
                }
            }

            faqs.forEachIndexed { i, (question, answer) ->
                Card(
                    onClick = { expanded[i] = !expanded[i] },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = question,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = if (expanded[i]) "−" else "+",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                        if (expanded[i]) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = answer,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = MaterialTheme.typography.bodySmall.lineHeight
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            // Guarded like "Open" above.
            TextButton(onClick = { runCatching { uriHandler.openUri(SOURCE_CODE_URL) } }) {
                Icon(Icons.Default.Code, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open source (GPL-3.0) · Code on GitHub")
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Made with ♥ · contact@radiopit.fm",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
