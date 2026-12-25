package com.radiopit.ui.screens

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.radiopit.data.model.HistoryEntry
import com.radiopit.ui.viewmodel.RadioViewModel
import java.time.Instant

/**
 * The account's server-backed song history — the Android half of the web player's history modal
 * (see `web/public/app.js` `openHistoryModal`/`renderHistoryList`). Reached from the Now Playing
 * screen rather than the overflow menu, where the old local-only version used to live.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SongHistoryScreen(viewModel: RadioViewModel, onBack: () -> Unit) {
    val history by viewModel.history.collectAsState()
    val isLoading by viewModel.isHistoryLoading.collectAsState()
    val context = LocalContext.current
    var sourceFilter by remember { mutableStateOf<String?>(null) } // null = all sources

    LaunchedEffect(Unit) { viewModel.loadHistory() }

    val visible = if (sourceFilter == null) history else history.filter { it.source == sourceFilter }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Song History") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (history.isNotEmpty()) {
                        IconButton(onClick = { viewModel.clearHistory() }) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = "Clear history")
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (history.isNotEmpty()) {
                SourceFilterRow(selected = sourceFilter, onSelect = { sourceFilter = it })
            }

            when {
                isLoading && history.isEmpty() -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }

                history.isEmpty() -> EmptyState(
                    title = "No songs yet",
                    subtitle = "Songs you play will show up here"
                )

                visible.isEmpty() -> EmptyState(
                    title = "No songs here",
                    subtitle = when (sourceFilter) {
                        "android" -> "Nothing played on this device yet"
                        "cast" -> "Nothing played on Chromecast yet"
                        else -> "Nothing played on the web player yet"
                    }
                )

                else -> LazyColumn(
                    contentPadding = PaddingValues(vertical = 8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(visible, key = { it.id }) { entry ->
                        HistoryRow(
                            entry = entry,
                            onShare = {
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_TEXT, "${entry.title} (heard on ${entry.stationName})")
                                }
                                context.startActivity(Intent.createChooser(send, "Share song"))
                            },
                            onSearch = {
                                val q = Uri.encode(entry.title)
                                // No browser or YouTube app installed: do nothing, do not crash.
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$q"))
                                    )
                                }
                            }
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                    }
                }
            }
        }
    }
}

/** "This device" / "Web Player" mirror the language HomeScreen's overflow menu already uses for
 *  the same distinction (its "Web Player" item opens radiopit.fm). */
@Composable
private fun SourceFilterRow(selected: String?, onSelect: (String?) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()) // four chips overflow a narrow phone
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(selected = selected == null, onClick = { onSelect(null) }, label = { Text("All") })
        FilterChip(selected = selected == "android", onClick = { onSelect("android") }, label = { Text("This device") })
        FilterChip(selected = selected == "web", onClick = { onSelect("web") }, label = { Text("Web Player") })
        FilterChip(selected = selected == "cast", onClick = { onSelect("cast") }, label = { Text("Chromecast") })
    }
}

@Composable
private fun EmptyState(title: String, subtitle: String) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            Icons.Default.MusicNote,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        )
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        )
    }
}

@Composable
private fun HistoryRow(entry: HistoryEntry, onShare: () -> Unit, onSearch: () -> Unit) {
    ListItem(
        leadingContent = { HistoryArt(entry.artworkUrl) },
        headlineContent = {
            Text(entry.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = {
            Text(
                "${entry.stationName} · ${relativeTime(entry.playedAt)}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        trailingContent = {
            Row {
                IconButton(onClick = onSearch) {
                    Icon(Icons.Default.Search, contentDescription = "Search on YouTube")
                }
                IconButton(onClick = onShare) {
                    Icon(Icons.Default.Share, contentDescription = "Share song")
                }
            }
        }
    )
}

/** Thumbnail-scale fallback: a plain glyph, not the full RadioPit tile Now Playing's Artwork()
 *  uses — that one is sized and designed for a full-screen art slot, not a 48dp list row. */
@Composable
private fun HistoryArt(artworkUrl: String?) {
    val box = Modifier
        .size(48.dp)
        .clip(MaterialTheme.shapes.small)
        .background(MaterialTheme.colorScheme.surfaceVariant)
    var failed by remember(artworkUrl) { mutableStateOf(false) }
    if (!artworkUrl.isNullOrBlank() && !failed) {
        AsyncImage(
            model = artworkUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            onError = { failed = true },
            modifier = box
        )
    } else {
        Box(box, contentAlignment = Alignment.Center) {
            Icon(
                Icons.Default.MusicNote,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            )
        }
    }
}

private fun relativeTime(playedAtIso: String): String = runCatching {
    val millis = Instant.parse(playedAtIso).toEpochMilli()
    DateUtils.getRelativeTimeSpanString(millis, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
}.getOrDefault("")
