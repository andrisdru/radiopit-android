package com.radiopit.ui.screens

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import com.radiopit.ui.theme.Glass
import com.radiopit.ui.theme.GlassBorder
import com.radiopit.ui.theme.PrimaryHover
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Radio
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import android.view.ContextThemeWrapper
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import androidx.appcompat.R as AppCompatR
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.radiopit.R
import com.radiopit.ui.cast.rememberCastState
import com.radiopit.data.feedback.FeedbackPrompter
import com.radiopit.data.model.Playlist
import com.radiopit.data.model.RadioBrowserStation
import com.radiopit.data.model.Station
import com.radiopit.data.util.StreamInfo
import com.radiopit.data.util.streamInfoLabel
import com.radiopit.usb.DacFormat
import com.radiopit.ui.viewmodel.RadioViewModel
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

/** The steps for deleting an account, on the web player's privacy page. Google Play links there too. */
private const val DELETE_ACCOUNT_PATH = "/privacy/#delete-account"

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    viewModel: RadioViewModel,
    onAddStation: (playlistId: String?) -> Unit,
    onSearchTag: (tag: String, playlistId: String?) -> Unit,
    onEditStation: (String) -> Unit,
    onAddPlaylist: () -> Unit,
    onEditPlaylist: (String) -> Unit,
    onAbout: () -> Unit,
    onHistory: () -> Unit,
    onEqualizer: () -> Unit,
    onVisualizer: () -> Unit,
    onNowPlaying: () -> Unit,
    onSettings: () -> Unit,
    onLogout: () -> Unit
) {
    val playlists by viewModel.playlists.collectAsState()
    val filteredStations by viewModel.filteredStations.collectAsState()
    val selectedPlaylistId by viewModel.selectedPlaylistId.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    // "Shown" = this phone's playback, or the selected remote player's when there is one.
    val currentStation by viewModel.shownStation.collectAsState()
    val isPlaying by viewModel.shownIsPlaying.collectAsState()
    val remoteDevice by viewModel.remote.activeDevice.collectAsState()
    val isReconnecting by viewModel.isReconnecting.collectAsState()
    val hasPlaybackError by viewModel.hasPlaybackError.collectAsState()
    val usbDirectFormat by viewModel.usbDirectFormat.collectAsState()
    val streamInfo by viewModel.streamInfo.collectAsState()
    val isBuffering by viewModel.shownIsBuffering.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val apiKey by viewModel.apiKey.collectAsState()
    val streamTitle by viewModel.streamTitle.collectAsState()
    val streamArtworkUrl by viewModel.streamArtworkUrl.collectAsState()
    val showAddTip by viewModel.showAddTip.collectAsState()
    val showKeyReminder by viewModel.showKeyReminder.collectAsState()
    val isKeyPending by viewModel.isKeyPending.collectAsState()
    val sleepRemainingMs by viewModel.sleepTimerRemainingMs.collectAsState()
    val browserResults by viewModel.browserResults.collectAsState()
    val isSearchingBrowser by viewModel.isSearchingBrowser.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    // ── Cast state ─────────────────────────────────────────────────────────
    val castState = rememberCastState(
        onSessionStarted = {
            // A remote player is already the output; casting too would play on both.
            if (viewModel.remote.active() != null) viewModel.refuseCastWhileRemote()
            else viewModel.currentStation.value?.let { viewModel.castStation(it) }
        }
    )
    val isCasting = castState.isCasting
    val castDeviceName = castState.deviceName

    val sharedPlaylistPreview by viewModel.sharedPlaylistPreview.collectAsState()
    val isPreviewLoading by viewModel.isPreviewLoading.collectAsState()
    val pendingImportToken by viewModel.pendingImportToken.collectAsState()

    var showSearch by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var deletePlaylistTarget by remember { mutableStateOf<Playlist?>(null) }
    var deleteStationTarget by remember { mutableStateOf<Station?>(null) }
    var infoStationTarget by remember { mutableStateOf<Station?>(null) }
    var playlistMenuTarget by remember { mutableStateOf<Playlist?>(null) }
    // The menu is only composed on the selected pill. If the selection moves without a tap (a playlist
    // deleted from another device, a new one created) a stale target would reopen it unasked the next
    // time that playlist is selected.
    LaunchedEffect(selectedPlaylistId) { playlistMenuTarget = null }
    var sharePlaylistTarget by remember { mutableStateOf<Playlist?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    var importToken by remember { mutableStateOf("") }
    var importHasSearched by remember { mutableStateOf(false) }
    var showSleepDialog by remember { mutableStateOf(false) }
    var showKeyDialog by remember { mutableStateOf(false) }
    var showLogoutConfirm by remember { mutableStateOf(false) }

    // Ask what they think of RadioPit, once nothing else wants attention on this screen.
    val feedback by viewModel.feedback.state.collectAsState()
    val canShowFeedback = rememberCanAskForFeedback()
    val feedbackCard = feedback.card.takeIf { canShowFeedback }
    // Losing the window's focus covers what this screen does not know of: a station's own menu, the
    // "Playing on" sheet, the Cast dialog.
    val canAsk = canShowFeedback && LocalWindowInfo.current.isWindowFocused && !showSearch && !showMenu &&
        !showImportDialog && !showSleepDialog && !showKeyDialog && !showLogoutConfirm && !showKeyReminder &&
        deletePlaylistTarget == null && deleteStationTarget == null && infoStationTarget == null &&
        playlistMenuTarget == null && sharePlaylistTarget == null
    LaunchedEffect(feedback.due, canAsk) { if (feedback.due && canAsk) viewModel.feedback.ask() }

    // Auto-open import dialog when a share link is opened
    LaunchedEffect(pendingImportToken) {
        pendingImportToken?.let { token ->
            importToken = token
            importHasSearched = true
            viewModel.clearSharedPlaylistPreview()
            showImportDialog = true
            viewModel.consumePendingImportToken()
            viewModel.previewSharedPlaylist(token)
        }
    }

    LaunchedEffect(showImportDialog) {
        if (!showImportDialog) {
            importToken = ""
            importHasSearched = false
            viewModel.clearSharedPlaylistPreview()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarMessage.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val lazyListState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(lazyListState) { from, to ->
        viewModel.reorderStations(from.index, to.index)
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        if (showSearch) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { viewModel.setSearchQuery(it) },
                                placeholder = { Text("Filter your stations...") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                shape = CircleShape,
                                colors = OutlinedTextFieldDefaults.colors(
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                                    focusedContainerColor = MaterialTheme.colorScheme.surface
                                )
                            )
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Image(
                                    painter = painterResource(R.drawable.ic_radiopit_logo),
                                    contentDescription = null,
                                    modifier = Modifier.size(32.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("RadioPit Player", fontWeight = FontWeight.Bold)
                            }
                        }
                    },
                    actions = {
                        // "Playing on…" — draws nothing unless a remote player is online.
                        RemoteDeviceButton(viewModel)
                        // Cast button — hidden automatically when no Cast devices are on the network.
                        // ContextThemeWrapper is required: Compose context has transparent colorBackground
                        // which causes MediaRouteButton to crash with "background can not be translucent".
                        AndroidView(
                            factory = { ctx ->
                                val styledCtx = ContextThemeWrapper(ctx, AppCompatR.style.Theme_AppCompat)
                                MediaRouteButton(styledCtx).also { btn ->
                                    try { CastButtonFactory.setUpMediaRouteButton(ctx.applicationContext, btn) }
                                    catch (_: Exception) {}
                                }
                            },
                            modifier = Modifier.size(48.dp)
                        )
                        IconButton(onClick = {
                            showSearch = !showSearch
                            if (!showSearch) viewModel.setSearchQuery("")
                        }) {
                            Icon(
                                if (showSearch) Icons.Default.Close else Icons.Default.FilterList,
                                contentDescription = if (showSearch) "Close filter" else "Filter your stations"
                            )
                        }
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "Menu")
                        }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("Your Key…") },
                                leadingIcon = { Icon(Icons.Default.Key, null) },
                                onClick = { showMenu = false; showKeyDialog = true }
                            )
                            DropdownMenuItem(
                                text = { Text("Import Playlist") },
                                leadingIcon = { Icon(Icons.Default.Download, null) },
                                onClick = { showMenu = false; showImportDialog = true }
                            )
                            DropdownMenuItem(
                                text = { Text("Refresh") },
                                leadingIcon = { Icon(Icons.Default.Refresh, null) },
                                onClick = { showMenu = false; viewModel.loadData() }
                            )
                            DropdownMenuItem(
                                text = { Text("Equalizer") },
                                leadingIcon = { Icon(Icons.Default.Tune, null) },
                                onClick = { showMenu = false; onEqualizer() }
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(if (sleepRemainingMs != null) "Sleep Timer (on)" else "Sleep Timer")
                                },
                                leadingIcon = { Icon(Icons.Default.Bedtime, null) },
                                onClick = { showMenu = false; showSleepDialog = true }
                            )
                            DropdownMenuItem(
                                text = { Text("Web Player") },
                                leadingIcon = { Icon(Icons.Default.OpenInBrowser, null) },
                                onClick = {
                                    showMenu = false
                                    // No browser installed, or one that refuses the link: do nothing, do not crash.
                                    runCatching { uriHandler.openUri("${viewModel.webBaseUrl}/#login=$apiKey") }
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Song History") },
                                leadingIcon = { Icon(Icons.Default.History, null) },
                                onClick = { showMenu = false; onHistory() }
                            )
                            DropdownMenuItem(
                                text = { Text("Settings") },
                                leadingIcon = { Icon(Icons.Default.Settings, null) },
                                onClick = { showMenu = false; onSettings() }
                            )
                            DropdownMenuItem(
                                text = { Text("About / FAQ") },
                                leadingIcon = { Icon(Icons.Default.Info, null) },
                                onClick = { showMenu = false; onAbout() }
                            )
                            DropdownMenuItem(
                                text = { Text("Send feedback") },
                                leadingIcon = { Icon(Icons.Default.Feedback, null) },
                                onClick = {
                                    showMenu = false
                                    viewModel.feedback.openForm(FeedbackPrompter.VIA_MENU)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Rate on Google Play") },
                                leadingIcon = { Icon(Icons.Default.StarRate, null) },
                                onClick = {
                                    showMenu = false
                                    // Opens the Play app, or the browser without it; with neither, nothing.
                                    runCatching { uriHandler.openUri(PLAY_LISTING_URL) }
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("Logout", color = MaterialTheme.colorScheme.error) },
                                leadingIcon = {
                                    Icon(Icons.Default.Logout, null, tint = MaterialTheme.colorScheme.error)
                                },
                                onClick = {
                                    showMenu = false
                                    // An unsaved key exists only on this device — logging out strands the library.
                                    if (isKeyPending) showLogoutConfirm = true else { viewModel.logout(); onLogout() }
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Delete account", color = MaterialTheme.colorScheme.error) },
                                leadingIcon = {
                                    Icon(Icons.Default.DeleteForever, null, tint = MaterialTheme.colorScheme.error)
                                },
                                onClick = {
                                    showMenu = false
                                    val url = viewModel.webBaseUrl + DELETE_ACCOUNT_PATH
                                    // Without a browser the address is shown instead: this must not fail silently.
                                    // (Android TV's stub browser takes the link and shows its own message.)
                                    runCatching { uriHandler.openUri(url) }.onFailure {
                                        scope.launch {
                                            snackbarHostState.showSnackbar(
                                                "To delete your account, visit ${url.removePrefix("https://")}",
                                                duration = SnackbarDuration.Long
                                            )
                                        }
                                    }
                                }
                            )
                        }
                    },
                    // The web header is transparent: the page background shows through.
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
                )

                if (showKeyReminder) {
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Your library is saved on this device. Save your key to keep it and use it on your other devices.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { showKeyDialog = true }) { Text("Save key") }
                            IconButton(onClick = { viewModel.snoozeKeyReminder() }) {
                                Icon(Icons.Default.Close, contentDescription = "Not now")
                            }
                        }
                    }
                }

                // Playlist tabs
                // Pills, like the web player's playlist row; still one horizontally scrolling strip.
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PlaylistPill(
                        selected = selectedPlaylistId == null,
                        onClick = { viewModel.selectPlaylist(null) }
                    ) {
                        Text("All")
                    }
                    playlists.forEachIndexed { _, playlist ->
                        // The options button lives on the selected pill only. On every pill it was a
                        // 16 dp target right beside the name, so tapping a short name often hit the
                        // dots and opened a menu instead of switching playlist.
                        val isSelected = selectedPlaylistId == playlist.id
                        // The app opens on the playlist shown last time, and an import selects its own.
                        // With that pill out of sight to the right, it would look like a library that
                        // has lost stations.
                        val intoView = remember { BringIntoViewRequester() }
                        LaunchedEffect(playlist.id, isSelected) {
                            if (isSelected) {
                                withFrameNanos { } // laid out only after the first frame
                                intoView.bringIntoView()
                            }
                        }
                        PlaylistPill(
                            selected = isSelected,
                            onClick = { viewModel.selectPlaylist(playlist.id) },
                            modifier = Modifier.bringIntoViewRequester(intoView),
                            // The button brings its own padding, so the pill's end padding shrinks to match.
                            trailingPadding = if (isSelected) 4.dp else 14.dp
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(playlist.name)
                                if (playlist.isPublic) {
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(
                                        Icons.Default.Public,
                                        contentDescription = "Public",
                                        modifier = Modifier.size(12.dp),
                                        tint = if (selectedPlaylistId == playlist.id) Color.White
                                        else MaterialTheme.colorScheme.primary
                                    )
                                }
                                if (isSelected) Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .size(width = 36.dp, height = 40.dp)
                                        // Round ripple: the pill clips it, and a rectangle's corners look odd there.
                                        .clip(CircleShape)
                                        .clickable(role = Role.Button, onClickLabel = "Playlist options") {
                                            playlistMenuTarget = playlist
                                        }
                                ) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = "Playlist options",
                                        modifier = Modifier.size(18.dp)
                                    )
                                    DropdownMenu(
                                        expanded = playlistMenuTarget?.id == playlist.id,
                                        onDismissRequest = { playlistMenuTarget = null }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("Edit") },
                                            leadingIcon = { Icon(Icons.Default.Edit, null) },
                                            onClick = {
                                                playlistMenuTarget = null
                                                onEditPlaylist(playlist.id)
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text(if (playlist.isPublic) "Manage Share" else "Share") },
                                            leadingIcon = { Icon(Icons.Default.Share, null) },
                                            onClick = {
                                                playlistMenuTarget = null
                                                sharePlaylistTarget = playlist
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                                            leadingIcon = {
                                                Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error)
                                            },
                                            onClick = {
                                                playlistMenuTarget = null
                                                deletePlaylistTarget = playlist
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    PlaylistPill(selected = false, onClick = onAddPlaylist) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = "Add playlist",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        },
        floatingActionButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (showAddTip) {
                    Surface(
                        color = MaterialTheme.colorScheme.inverseSurface,
                        shape = MaterialTheme.shapes.extraLarge
                    ) {
                        Text(
                            text = "hey, add some radio stations!",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }
                FloatingActionButton(
                    onClick = {
                        viewModel.dismissAddTip()
                        onAddStation(selectedPlaylistId)
                    },
                    shape = CircleShape,
                    containerColor = Color.Transparent,
                    contentColor = Color.White,
                    modifier = Modifier.background(AccentBrush, CircleShape)
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Add station")
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        // Nothing at all when there is nothing to show: Scaffold keeps the + button and the list clear of
        // the system's navigation bar only without a bottom bar, and an empty Column counts as one.
        bottomBar = { if (feedbackCard != null || currentStation != null) Column {
            feedbackCard?.let { prompt ->
                FeedbackCard(
                    prompt = prompt,
                    onAnswer = { viewModel.feedback.openForm(FeedbackPrompter.VIA_CARD) },
                    onLater = { viewModel.feedback.later() },
                    onNever = { viewModel.feedback.never() },
                    // The player bar below keeps clear of the system's bar; without one, this must.
                    modifier = if (currentStation == null) Modifier.navigationBarsPadding() else Modifier
                )
            }
            if (currentStation != null) {
                // Title, artwork, codec and DAC badge describe this phone's stream; with a remote
                // player selected none of them is true, so they are left out.
                val local = remoteDevice == null
                PlayerBar(
                    station = currentStation!!,
                    isPlaying = isPlaying,
                    isBuffering = isBuffering,
                    streamTitle = if (local) streamTitle else null,
                    streamArtworkUrl = if (local) streamArtworkUrl else null,
                    isCasting = isCasting && local,
                    castDeviceName = castDeviceName,
                    sleepRemainingMs = sleepRemainingMs,
                    usbDirectFormat = if (local) usbDirectFormat else null,
                    streamInfo = if (local) streamInfo else null,
                    remoteStatus = remoteDevice?.let { remoteStatusLine(it) },
                    // "Reconnecting…" describes this phone's own stream, not a remote player's.
                    isReconnecting = isReconnecting && local && !isCasting,
                    hasError = hasPlaybackError && local && !isCasting,
                    onRetryNow = { viewModel.retryNow() },
                    onTogglePlayPause = { viewModel.togglePlayPause() },
                    onStop = { viewModel.stopPlayback() },
                    onStopCast = { viewModel.stopCast() },
                    onVisualizer = onVisualizer,
                    onNowPlaying = onNowPlaying
                )
            }
        } }
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = isLoading,
            onRefresh = { viewModel.loadData() },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (filteredStations.isEmpty() && !isLoading && searchQuery.isBlank()) {
                EmptyState(
                    modifier = Modifier.align(Alignment.Center),
                    hasSearch = false
                )
            } else {
                LazyColumn(
                    state = lazyListState,
                    contentPadding = PaddingValues(vertical = 8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(filteredStations, key = { it.id }) { station ->
                        ReorderableItem(reorderState, key = station.id) { isDragging ->
                            val elevation by animateDpAsState(if (isDragging) 8.dp else 0.dp, label = "elevation")
                            StationItem(
                                station = station,
                                isCurrentStation = currentStation?.id == station.id,
                                isPlaying = isPlaying && currentStation?.id == station.id,
                                isBuffering = isBuffering && currentStation?.id == station.id,
                                modifier = Modifier.shadow(elevation),
                                dragModifier = Modifier.draggableHandle(),
                                onPlay = {
                                    if (isCasting && remoteDevice == null) viewModel.castStation(station)
                                    else viewModel.playStation(station)
                                },
                                onInfo = { infoStationTarget = station },
                                onEdit = { onEditStation(station.id) },
                                onDelete = { deleteStationTarget = station }
                            )
                        }
                    }

                    // Unified search: Radio Browser directory results
                    if (searchQuery.isNotBlank()) {
                        item {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Radio,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "From Radio Browser directory",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                if (isSearchingBrowser) {
                                    Spacer(Modifier.width(8.dp))
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(14.dp),
                                        strokeWidth = 2.dp
                                    )
                                }
                            }
                        }
                        if (!isSearchingBrowser && browserResults.isEmpty()) {
                            item {
                                Text(
                                    "No directory matches",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                                )
                            }
                        }
                        items(browserResults, key = { "rb_" + it.id }) { result ->
                            BrowserResultItem(
                                result = result,
                                onAdd = { viewModel.addStationFromBrowser(result, selectedPlaylistId) },
                                onPlay = {
                                    val url = result.urlResolved.ifBlank { result.url }
                                    if (url.isNotBlank()) {
                                        viewModel.playStation(
                                            Station(id = "rb_" + result.id, name = result.name, url = url, iconUrl = result.favicon.ifBlank { null })
                                        )
                                    }
                                }
                            )
                        }
                    }

                    item {
                        Text(
                            text = "Made with ♥ · contact@radiopit.fm",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 20.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            }
        }
    }

    FeedbackDialog(
        state = feedback,
        onSend = { text, email -> viewModel.sendFeedback(text, email) },
        onDismiss = { viewModel.feedback.closeForm() }
    )

    if (showKeyDialog) {
        KeyDialog(
            apiKey = apiKey,
            onCopy = {
                clipboard.setText(AnnotatedString(apiKey))
                scope.launch { snackbarHostState.showSnackbar("Key copied") }
            },
            onDone = { viewModel.markKeySaved(); showKeyDialog = false },
            onDismiss = { showKeyDialog = false }
        )
    }

    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            title = { Text("Log out without saving your key?") },
            text = { Text("You haven't saved your key yet. If you log out, this library can't be recovered.") },
            confirmButton = {
                TextButton(onClick = { showLogoutConfirm = false; viewModel.logout(); onLogout() }) {
                    Text("Log out", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirm = false; showKeyDialog = true }) {
                    Text("Save key first")
                }
            }
        )
    }

    infoStationTarget?.let { station ->
        StationInfoDialog(
            station = station,
            onTag = { tag -> infoStationTarget = null; onSearchTag(tag, selectedPlaylistId) },
            onDismiss = { infoStationTarget = null }
        )
    }

    // Confirm delete station dialog
    deleteStationTarget?.let { station ->
        AlertDialog(
            onDismissRequest = { deleteStationTarget = null },
            title = { Text("Delete Station") },
            text = { Text("Delete \"${station.name}\"?") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteStation(station.id)
                    deleteStationTarget = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteStationTarget = null }) { Text("Cancel") }
            }
        )
    }

    // Confirm delete playlist dialog
    deletePlaylistTarget?.let { playlist ->
        AlertDialog(
            onDismissRequest = { deletePlaylistTarget = null },
            title = { Text("Delete Playlist") },
            text = { Text("Delete \"${playlist.name}\"? Stations in this playlist will become uncategorized.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deletePlaylist(playlist.id)
                    deletePlaylistTarget = null
                }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deletePlaylistTarget = null }) { Text("Cancel") }
            }
        )
    }

    // Share playlist dialog
    sharePlaylistTarget?.let { playlist ->
        // Keep target in sync with live playlist state (isPublic/shareToken can change)
        val livePlaylist = playlists.find { it.id == playlist.id } ?: playlist
        val shareUrl = livePlaylist.shareToken?.let { "${viewModel.webBaseUrl}/share/$it" }
        AlertDialog(
            onDismissRequest = { sharePlaylistTarget = null },
            title = { Text("Share Playlist") },
            text = {
                Column {
                    Text(
                        livePlaylist.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (livePlaylist.isPublic && shareUrl != null) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text("Share Link", style = MaterialTheme.typography.labelSmall)
                        Spacer(modifier = Modifier.height(4.dp))
                        OutlinedTextField(
                            value = shareUrl,
                            onValueChange = {},
                            readOnly = true,
                            trailingIcon = {
                                IconButton(onClick = {
                                    clipboard.setText(AnnotatedString(shareUrl))
                                    scope.launch { snackbarHostState.showSnackbar("Share link copied") }
                                }) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = "Copy link")
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "Anyone with this link can view and import this playlist.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        TextButton(
                            onClick = {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    putExtra(Intent.EXTRA_TEXT, shareUrl)
                                    type = "text/plain"
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Share playlist link"))
                            },
                            modifier = Modifier.align(Alignment.End)
                        ) {
                            Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Share link")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.togglePlaylistShare(livePlaylist.id)
                }) {
                    Text(if (livePlaylist.isPublic) "Make Private" else "Make Public")
                }
            },
            dismissButton = {
                TextButton(onClick = { sharePlaylistTarget = null }) { Text("Close") }
            }
        )
    }

    // Import playlist dialog
    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = { Text("Import Playlist") },
            text = {
                Column {
                    OutlinedTextField(
                        value = importToken,
                        onValueChange = {
                            importToken = it
                            importHasSearched = false
                            viewModel.clearSharedPlaylistPreview()
                        },
                        label = { Text("Share Link or Token") },
                        placeholder = { Text("Paste share link or token") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    if (isPreviewLoading) {
                        Spacer(modifier = Modifier.height(12.dp))
                        CircularProgressIndicator(
                            modifier = Modifier
                                .size(24.dp)
                                .align(Alignment.CenterHorizontally),
                            strokeWidth = 2.dp
                        )
                    }
                    if (importHasSearched && sharedPlaylistPreview == null && !isPreviewLoading) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            "Playlist not found or not public",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    sharedPlaylistPreview?.let { preview ->
                        Spacer(modifier = Modifier.height(12.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(preview.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${preview.stations.size} station(s)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (sharedPlaylistPreview != null) {
                    TextButton(onClick = {
                        val token = extractShareToken(importToken)
                        viewModel.importPlaylist(token) { showImportDialog = false }
                    }) { Text("Import") }
                } else {
                    TextButton(
                        onClick = {
                            importHasSearched = true
                            val token = extractShareToken(importToken)
                            if (token.isNotBlank()) viewModel.previewSharedPlaylist(token)
                        },
                        enabled = importToken.isNotBlank() && !isPreviewLoading
                    ) { Text("Preview") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) { Text("Cancel") }
            }
        )
    }

    // Sleep timer dialog
    if (showSleepDialog) {
        AlertDialog(
            onDismissRequest = { showSleepDialog = false },
            title = { Text("Sleep Timer") },
            text = {
                Column {
                    if (sleepRemainingMs != null) {
                        Text(
                            "Stops in ${formatRemaining(sleepRemainingMs!!)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    listOf(15, 30, 45, 60, 90).forEach { minutes ->
                        DropdownMenuItem(
                            text = { Text("$minutes minutes") },
                            onClick = {
                                viewModel.startSleepTimer(minutes)
                                showSleepDialog = false
                            }
                        )
                    }
                }
            },
            confirmButton = {
                if (sleepRemainingMs != null) {
                    TextButton(onClick = {
                        viewModel.cancelSleepTimer()
                        showSleepDialog = false
                    }) { Text("Turn off", color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = {
                TextButton(onClick = { showSleepDialog = false }) { Text("Close") }
            }
        )
    }
}

private fun formatRemaining(ms: Long): String {
    val totalSec = ms / 1000
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

private fun extractShareToken(input: String): String {
    val trimmed = input.trim()
    val regex = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", RegexOption.IGNORE_CASE)
    return regex.find(trimmed)?.value ?: trimmed
}

// The web's linear-gradient(135deg, var(--accent), var(--accent-2)) and the slate tile behind a
// station's logo (.station-play-area).
private val AccentBrush = Brush.linearGradient(listOf(Color(0xFF6366F1), Color(0xFF22D3EE)))
private val SlateBrush = Brush.linearGradient(listOf(Color(0xFF334155), Color(0xFF0F172A)))

/** One playlist in the strip under the top bar: a pill, filled with the accent while selected. */
@Composable
private fun PlaylistPill(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingPadding: Dp = 14.dp,
    content: @Composable RowScope.() -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = CircleShape,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
        contentColor = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(
            1.dp,
            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        // A fixed 40 dp height (not vertical padding) so the selected pill, which carries the
        // 40 dp options button, is no taller than the others.
        Row(
            modifier = Modifier
                .heightIn(min = 40.dp)
                .padding(start = 14.dp, end = trailingPadding),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )
    }
}

@Composable
private fun StationItem(
    station: Station,
    isCurrentStation: Boolean,
    isPlaying: Boolean,
    isBuffering: Boolean,
    modifier: Modifier = Modifier,
    dragModifier: Modifier = Modifier,
    onPlay: () -> Unit,
    onInfo: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showMenu by remember { mutableStateOf(false) }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 5.dp)
            .clickable { onPlay() },
        shape = MaterialTheme.shapes.medium,
        // The playing card gets an accent outline, as .station-item.current does on the web.
        border = BorderStroke(
            1.dp,
            if (isCurrentStation) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outlineVariant
        ),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Drag handle
            Icon(
                Icons.Default.DragHandle,
                contentDescription = "Drag to reorder",
                modifier = dragModifier
                    .padding(end = 8.dp)
                    .size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Art tile: play indicator, station icon, or radio icon fallback. Dark slate normally,
            // the indigo-to-cyan gradient for the current station (.station-play-area on the web).
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isCurrentStation) AccentBrush else SlateBrush),
                contentAlignment = Alignment.Center
            ) {
                if (isBuffering) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                        color = Color.White
                    )
                } else if (isPlaying) {
                    Icon(
                        Icons.Default.GraphicEq,
                        contentDescription = "Playing",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                } else if (!station.iconUrl.isNullOrBlank()) {
                    var iconFailed by remember(station.id) { mutableStateOf(false) }
                    if (iconFailed) {
                        Icon(
                            Icons.Outlined.Radio,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(28.dp)
                        )
                    } else {
                        AsyncImage(
                            model = station.iconUrl,
                            contentDescription = null,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(4.dp)
                                .clip(MaterialTheme.shapes.extraSmall),
                            contentScale = ContentScale.Fit,
                            onError = { iconFailed = true }
                        )
                    }
                } else {
                    Icon(
                        Icons.Outlined.Radio,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = station.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface
                )
                station.streamInfoLabel()?.let { info ->
                    Text(
                        text = info,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Options")
                }
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    // In the menu, not on the tile as on the web: a missed tap on a phone would
                    // start the station instead.
                    DropdownMenuItem(
                        text = { Text("Station info") },
                        leadingIcon = { Icon(Icons.Default.Info, null) },
                        onClick = { showMenu = false; onInfo() }
                    )
                    DropdownMenuItem(
                        text = { Text("Edit") },
                        leadingIcon = { Icon(Icons.Default.Edit, null) },
                        onClick = { showMenu = false; onEdit() }
                    )
                    DropdownMenuItem(
                        text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = {
                            Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error)
                        },
                        onClick = { showMenu = false; onDelete() }
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowserResultItem(
    result: RadioBrowserStation,
    onAdd: () -> Unit,
    onPlay: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 5.dp)
            .clickable { onPlay() },
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(modifier = Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                if (result.favicon.isNotBlank()) {
                    AsyncImage(
                        model = result.favicon,
                        contentDescription = null,
                        modifier = Modifier
                            .size(36.dp)
                            .clip(MaterialTheme.shapes.small),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    Icon(
                        Icons.Outlined.Radio,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = result.name.ifBlank { "Unnamed station" },
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val meta = listOfNotNull(
                    result.country.ifBlank { null },
                    result.codec.ifBlank { null },
                    if (result.bitrate > 0) "${result.bitrate} kbps" else null
                ).joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(onClick = onAdd) {
                Icon(Icons.Default.AddCircleOutline, contentDescription = "Add to my stations")
            }
        }
    }
}

/**
 * Stand-in for the player bar's artwork slot when the station has no icon, or its icon fails to
 * load. The logo is a full-colour tile rather than a glyph, so it is drawn as an image at the same
 * size and corner radius as real artwork instead of a tinted icon.
 */
@Composable
private fun PlayerFallbackArt() {
    Image(
        painter = painterResource(R.drawable.ic_radiopit_logo),
        contentDescription = null,
        modifier = Modifier
            .size(46.dp)
            .clip(MaterialTheme.shapes.small)
    )
}

@Composable
private fun PlayerBar(
    station: Station,
    isPlaying: Boolean,
    isBuffering: Boolean,
    streamTitle: String?,
    streamArtworkUrl: String?,
    isCasting: Boolean,
    castDeviceName: String?,
    sleepRemainingMs: Long?,
    usbDirectFormat: DacFormat?,
    streamInfo: StreamInfo?,
    /** Set while a remote player is selected: replaces the Playing/Paused line. */
    remoteStatus: String? = null,
    /** The service is between attempts at getting the stream back; replaces "Connecting…". */
    isReconnecting: Boolean = false,
    /** The stream failed for good (not a network drop): say so instead of "Paused". */
    hasError: Boolean = false,
    onRetryNow: () -> Unit = {},
    onTogglePlayPause: () -> Unit,
    onStop: () -> Unit,
    onStopCast: () -> Unit,
    onVisualizer: () -> Unit,
    onNowPlaying: () -> Unit
) {
    // A floating glass pill like the web player's bar, inset from the screen edges. Compose has no
    // backdrop blur, so the translucent fill stands in for it.
    Surface(
        color = if (isCasting) MaterialTheme.colorScheme.secondaryContainer else Glass,
        shape = MaterialTheme.shapes.extraLarge,
        border = BorderStroke(1.dp, GlassBorder),
        shadowElevation = 12.dp,
        modifier = Modifier
            .navigationBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Artwork and text open the full-screen Now Playing view; the transport buttons to
            // the right keep their own actions, so the tap target stops before them.
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onNowPlaying),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Leading icon: cast icon when casting, artwork/station icon otherwise
                if (isCasting) {
                    Icon(
                        Icons.Default.CastConnected,
                        contentDescription = "Casting",
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(32.dp)
                    )
                } else if (streamArtworkUrl != null) {
                    AsyncImage(
                        model = streamArtworkUrl,
                        contentDescription = "Album art",
                        modifier = Modifier
                            .size(46.dp)
                            .clip(MaterialTheme.shapes.small),
                        contentScale = ContentScale.Crop
                    )
                } else if (!station.iconUrl.isNullOrBlank()) {
                    var playerIconFailed by remember(station.id) { mutableStateOf(false) }
                    if (playerIconFailed) {
                        PlayerFallbackArt()
                    } else {
                        AsyncImage(
                            model = station.iconUrl,
                            contentDescription = null,
                            modifier = Modifier
                                .size(46.dp)
                                .clip(MaterialTheme.shapes.small),
                            contentScale = ContentScale.Fit,
                            onError = { playerIconFailed = true }
                        )
                    }
                } else {
                    PlayerFallbackArt()
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = station.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (isCasting) {
                        Text(
                            text = if (castDeviceName != null) "Casting to $castDeviceName" else "Casting…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else {
                        if (streamTitle != null) {
                            Text(
                                text = streamTitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = PrimaryHover,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = remoteStatus ?: if (isReconnecting) {
                                    "Reconnecting…"
                                } else if (isBuffering) {
                                    "Connecting..."
                                } else if (hasError) {
                                    "Stream unavailable"
                                } else {
                                    (if (isPlaying) "Playing" else "Paused") +
                                        (streamInfo?.let { " · ${it.label}" } ?: "")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (hasError && !isReconnecting && !isBuffering && remoteStatus == null) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (isReconnecting && remoteStatus == null) {
                                // A real 48 dp touch target (it sits on the status line, which makes
                                // the bar a little taller while reconnecting), and its own click
                                // target inside the row that opens Now Playing.
                                TextButton(
                                    onClick = onRetryNow,
                                    contentPadding = PaddingValues(horizontal = 12.dp),
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text("Retry now", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }
                    // Cast sends the stream to the receiver, so our output path is irrelevant there.
                    if (usbDirectFormat != null && !isCasting) {
                        Spacer(Modifier.height(3.dp))
                        DacDirectBadge(usbDirectFormat, compact = true)
                    }
                    if (sleepRemainingMs != null) {
                        Text(
                            text = "🌙 ${formatRemaining(sleepRemainingMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
            if (isCasting) {
                IconButton(onClick = onStopCast) {
                    Icon(
                        Icons.Default.CastConnected,
                        contentDescription = "Stop casting",
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(28.dp)
                    )
                }
            } else {
                // The visualizer reads this phone's audio, which a remote player is not feeding.
                if (remoteStatus == null) {
                    IconButton(onClick = onVisualizer) {
                        Icon(Icons.Default.GraphicEq, contentDescription = "Visualizer", modifier = Modifier.size(26.dp))
                    }
                }
                if (isBuffering) {
                    CircularProgressIndicator(modifier = Modifier.size(36.dp), strokeWidth = 2.dp)
                } else {
                    // The one filled control, as in the web player's bar.
                    FilledIconButton(
                        onClick = onTogglePlayPause,
                        modifier = Modifier.size(46.dp)
                    ) {
                        Icon(
                            if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
                // A remote player has no stop, only pause, which the button beside this one is.
                if (remoteStatus == null) {
                    IconButton(onClick = onStop) {
                        Icon(Icons.Default.Stop, contentDescription = "Stop", modifier = Modifier.size(28.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyState(modifier: Modifier = Modifier, hasSearch: Boolean) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            Icons.Outlined.Radio,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = if (hasSearch) "No stations match your filter" else "No stations yet",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!hasSearch) {
            Text(
                text = "Tap + to add your first station",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
            )
        }
    }
}

/**
 * The key, explained once, with the one thing that matters: it is the only way back
 * into this library. Done is enabled only once they tick that they saved it, and
 * clears the reminder for good.
 */
@Composable
private fun KeyDialog(apiKey: String, onCopy: () -> Unit, onDone: () -> Unit, onDismiss: () -> Unit) {
    var saved by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Your RadioPit key") },
        text = {
            // Scrolls: on a small screen or with large fonts the checkbox that enables
            // Done would otherwise be cut off, and the reminder could never be cleared.
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "This key gives you access to your library on every device.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        apiKey,
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(12.dp)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = onCopy, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Copy key")
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    "There's no email or password, so this key is also how you get your library back. Save it in your password manager, notes, or another safe place. If you lose it, RadioPit cannot recover your library.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = saved, onCheckedChange = { saved = it })
                    Text("I've saved my key", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone, enabled = saved) { Text("Done") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}
