package com.radiopit.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Radio
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import com.radiopit.data.model.RadioBrowserStation
import com.radiopit.data.taste.TASTE_CHIPS
import com.radiopit.data.taste.TasteGroup
import com.radiopit.data.taste.TasteState
import com.radiopit.data.taste.streamUrl
import com.radiopit.data.util.countryFlag
import com.radiopit.ui.viewmodel.RadioViewModel

/**
 * "What do you like to hear?": shown once, to an account this app has just created, in place of the
 * home screen. The twin of the web player's `#taste-modal`; the rules are in data/taste.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TasteScreen(viewModel: RadioViewModel, state: TasteState) {
    val taste = viewModel.taste
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val snackbarHostState = remember { SnackbarHostState() }

    // Home is not on screen to show these, and a playback error must not vanish.
    LaunchedEffect(Unit) {
        viewModel.snackbarMessage.collect { snackbarHostState.showSnackbar(it) }
    }

    val preview = remember { StationPreview(context, viewModel, scope) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) preview.stop()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            preview.release()
        }
    }
    // A new search replaces the rows; a preview whose row is gone has no button left to stop it.
    LaunchedEffect(state.groups) { preview.stop() }

    BackHandler { taste.dismiss() }

    fun find() {
        focusManager.clearFocus()
        preview.stop()
        taste.find()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                ) {
                    OutlinedButton(onClick = { taste.dismiss() }) { Text("Skip") }
                    if (state.groups.isNotEmpty()) {
                        Button(
                            onClick = {
                                preview.stop()
                                taste.addAndPlay()
                            },
                            enabled = state.selected.isNotEmpty() && !state.adding
                        ) { Text("Add ${state.selected.size} & play") }
                    }
                }
            }
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 560.dp).fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "header") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "What do you like to hear?",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = { taste.dismiss() }) {
                            Icon(Icons.Default.Close, contentDescription = "Skip")
                        }
                    }
                }
                item(key = "hint") {
                    Text(
                        if (state.aiAvailable)
                            "Tap what you like, or write it in your own words. Your own words are sent to an AI service."
                        else "Tap what you like.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                item(key = "chips") {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TASTE_CHIPS.forEach { chip ->
                            val picked = chip.tag in state.picks.tags
                            FilterChip(
                                selected = picked,
                                onClick = { taste.toggleChip(chip.tag) },
                                label = { Text(chip.label) },
                                leadingIcon = if (picked) {
                                    { Icon(Icons.Default.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }
                                } else null
                            )
                        }
                    }
                }
                item(key = "words") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = state.picks.text,
                            // Some keyboards send Enter as a new line even with a Search action set.
                            onValueChange = { words ->
                                taste.type(words.replace("\n", ""))
                                if ('\n' in words) find()
                            },
                            readOnly = !state.aiAvailable,
                            placeholder = {
                                Text(
                                    if (state.aiAvailable) "e.g. calm jazz like a Tokyo café at night"
                                    else "Your choices appear here"
                                )
                            },
                            maxLines = 3,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { find() }),
                            modifier = Modifier
                                .weight(1f)
                                .semantics { contentDescription = "What you want to hear" }
                        )
                        Button(onClick = { find() }, enabled = !state.searching) { Text("Find") }
                    }
                }
                item(key = "status") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (state.searching || state.adding) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                        Text(
                            state.status,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        )
                    }
                }
                state.groups.forEach { group ->
                    item(key = "group:${group.name}") {
                        GroupHeader(
                            group = group,
                            checked = group.stations.all { it.streamUrl in state.selected },
                            enabled = !state.adding,
                            onChange = { taste.setGroupSelected(group, it) }
                        )
                    }
                    items(group.stations, key = { "station:${it.streamUrl}" }) { station ->
                        val url = station.streamUrl
                        TasteRow(
                            station = station,
                            checked = url in state.selected,
                            enabled = !state.adding,
                            previewStatus = preview.statusOf(url),
                            onChange = { taste.setSelected(url, it) },
                            onPreview = { preview.toggle(url, url) }
                        )
                    }
                }
            }
        }
    }
}

/** A playlist-to-be: its box ticks or unticks every station under it. */
@Composable
private fun GroupHeader(group: TasteGroup, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
            .padding(horizontal = 10.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(
            "${group.name} (${group.stations.size})",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold
        )
    }
}

/** A tap on the row ticks it; ⓘ and ▶ are their own targets. */
@Composable
private fun TasteRow(
    station: RadioBrowserStation,
    checked: Boolean,
    enabled: Boolean,
    previewStatus: PreviewStatus,
    onChange: (Boolean) -> Unit,
    onPreview: () -> Unit
) {
    var expanded by rememberSaveable(station.streamUrl) { mutableStateOf(false) }
    OutlinedCard(
        border = if (expanded) BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
        else CardDefaults.outlinedCardBorder()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(end = 4.dp)
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
                    .padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                Box(modifier = Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    var iconFailed by remember(station.favicon) { mutableStateOf(false) }
                    if (station.favicon.isNotBlank() && !iconFailed) {
                        AsyncImage(
                            model = station.favicon,
                            contentDescription = null,
                            modifier = Modifier.size(32.dp).clip(MaterialTheme.shapes.small),
                            contentScale = ContentScale.Fit,
                            onError = { iconFailed = true }
                        )
                    } else {
                        Icon(
                            Icons.Outlined.Radio,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        station.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val code = station.countryCode.orEmpty()
                    val meta = listOfNotNull(
                        "${countryFlag(code)} $code".trim().ifEmpty { null },
                        station.codec.ifBlank { null },
                        station.bitrate.takeIf { it > 0 }?.let { "${it}k" },
                        station.votes.takeIf { it > 0 }?.let { "${formatCount(it)} votes" },
                        "✓".takeIf { station.lastCheckOk == 1 }
                    ).joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(
                            meta,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    // The model wrote this: plain text, never a link.
                    station.aiWhy?.takeIf { it.isNotBlank() }?.let { why ->
                        Text(
                            why,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            IconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(40.dp)) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = if (expanded) "Hide station details" else "Station details",
                    tint = if (expanded) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // No preview while the stations are being added: it would pause the one just started.
            IconButton(onClick = onPreview, enabled = enabled, modifier = Modifier.size(40.dp)) {
                when (previewStatus) {
                    PreviewStatus.Loading -> CircularProgressIndicator(
                        modifier = Modifier
                            .size(20.dp)
                            .semantics { contentDescription = "Connecting, tap to cancel preview" },
                        strokeWidth = 2.dp
                    )
                    PreviewStatus.Playing -> Icon(Icons.Filled.Stop, contentDescription = "Stop preview")
                    PreviewStatus.Idle -> Icon(Icons.Filled.PlayArrow, contentDescription = "Preview this station")
                }
            }
        }
        if (expanded) StationDetails(station, onTag = {}, showTags = false)
    }
}
