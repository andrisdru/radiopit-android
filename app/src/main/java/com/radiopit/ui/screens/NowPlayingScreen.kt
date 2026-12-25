package com.radiopit.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.radiopit.ui.theme.PrimaryHover
import com.radiopit.R
import com.radiopit.data.model.Station
import com.radiopit.data.util.StreamInfo
import com.radiopit.usb.DacFormat
import com.radiopit.ui.cast.rememberCastState
import com.radiopit.ui.theme.ShowcaseBackground
import com.radiopit.ui.viewmodel.RadioViewModel

/**
 * Full-screen Now Playing: album art at the size of the display, the current artist and title, and
 * controls big enough to hit without aiming.
 *
 * The audience this is shaped for is a car head unit, which drives three decisions:
 *
 * - **The layout follows the aspect ratio, not the device class.** Head units are wide and short,
 *   so a portrait column would leave the art the height of a postage stamp between the text and the
 *   buttons. `BoxWithConstraints` picks a row layout whenever the window is wider than it is tall,
 *   which also covers a landscape phone and a tablet.
 * - **Touch targets are oversized** (`PLAY_BUTTON`/`STEP_BUTTON` below, against Material's 48dp
 *   minimum). A control you have to look at to hit is one you should not be hitting while driving.
 * - **Previous/next step between stations**, not tracks: a live stream has nothing to skip within.
 *   They walk `filteredStations`, so the order is the one the user sees on the home screen.
 */

// Deliberately larger than Material's 48dp minimum touch target — see the comment above.
private val PLAY_BUTTON = 96.dp
private val STEP_BUTTON = 72.dp

@Composable
fun NowPlayingScreen(viewModel: RadioViewModel, onBack: () -> Unit, onHistory: () -> Unit) {
    // "Shown" = this phone's playback, or the selected remote player's when there is one.
    val station by viewModel.shownStation.collectAsState()
    val isPlaying by viewModel.shownIsPlaying.collectAsState()
    val isBuffering by viewModel.shownIsBuffering.collectAsState()
    val remoteDevice by viewModel.remote.activeDevice.collectAsState()
    val localStreamTitle by viewModel.streamTitle.collectAsState()
    val localStreamInfo by viewModel.streamInfo.collectAsState()
    val localUsbDirectFormat by viewModel.usbDirectFormat.collectAsState()
    val localArtworkUrl by viewModel.streamArtworkUrl.collectAsState()
    // Title, artwork, codec and DAC badge describe this phone's stream, which is not what a remote
    // player is playing, so they are left out while one is selected.
    val streamTitle = if (remoteDevice == null) localStreamTitle else null
    val streamInfo = if (remoteDevice == null) localStreamInfo else null
    val usbDirectFormat = if (remoteDevice == null) localUsbDirectFormat else null
    val artworkUrl = if (remoteDevice == null) localArtworkUrl else null
    val remoteLine = remoteDevice?.let { remoteStatusLine(it) }
    // The service is between attempts at getting this phone's own stream back.
    val reconnecting = viewModel.isReconnecting.collectAsState().value && remoteDevice == null
    val castState = rememberCastState()
    val isCasting = castState.isCasting && remoteDevice == null
    // The stream failed for good (not a network drop that is being reconnected): say so.
    val hasError = viewModel.hasPlaybackError.collectAsState().value &&
        remoteDevice == null && !isCasting && !reconnecting
    val castDeviceName = castState.deviceName
    val stations by viewModel.filteredStations.collectAsState()

    // Stopping playback leaves nothing to be "now playing" — the home screen drops its player bar
    // in the same situation, and a screen showing the art of a stream that is no longer running is
    // worse than no screen.
    LaunchedEffect(station) { if (station == null) onBack() }
    val current = station ?: return

    // This is the screen you leave propped up on a dashboard, so it holds the display awake for as
    // long as it is open. Scoped to the composable rather than the activity: everywhere else in the
    // app the screen times out normally.
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    val canStep = stations.size > 1 && !isCasting

    Surface(color = ShowcaseBackground) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
        ) {
            val landscape = maxWidth > maxHeight

            // Drawn first, so everything else sits on top of it. Sized off the *longer* edge
            // rather than the shorter one: the album art already fills most of the short
            // dimension, and a watermark the same size as the art would be completely hidden
            // behind it. This way it spills past the art and reads as a backdrop.
            Image(
                painter = painterResource(R.drawable.ic_radiopit_logo),
                contentDescription = null,
                modifier = Modifier
                    .size(maxOf(maxWidth, maxHeight) * 0.9f)
                    .align(Alignment.Center)
                    .alpha(0.07f)
            )

            // Leave room for the text block and the controls; the art takes what is left, square.
            val artSize: Dp = if (landscape) maxHeight - 32.dp
                              else minOf(maxWidth - 48.dp, maxHeight - PLAY_BUTTON - 200.dp)

            if (landscape) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Artwork(current, artworkUrl, artSize)
                    Spacer(Modifier.width(24.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        TrackText(current, streamTitle, streamInfo, usbDirectFormat, isPlaying, isBuffering, isCasting, castDeviceName, remoteLine, reconnecting, viewModel::retryNow, hasError)
                        Spacer(Modifier.height(24.dp))
                        Controls(viewModel, isPlaying, isBuffering, isCasting, canStep)
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Artwork(current, artworkUrl, artSize)
                    Spacer(Modifier.height(32.dp))
                    TrackText(current, streamTitle, streamInfo, usbDirectFormat, isPlaying, isBuffering, isCasting, castDeviceName, remoteLine, reconnecting, viewModel::retryNow, hasError)
                    Spacer(Modifier.height(32.dp))
                    Controls(viewModel, isPlaying, isBuffering, isCasting, canStep)
                }
            }

            AppMark(modifier = Modifier.align(Alignment.BottomEnd))

            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .size(56.dp)
            ) {
                Icon(
                    Icons.Default.KeyboardArrowDown,
                    contentDescription = "Back to stations",
                    modifier = Modifier.size(36.dp)
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // "Playing on…" — draws nothing unless a remote player is online.
                RemoteDeviceButton(viewModel, buttonSize = 56.dp, iconSize = 36.dp)
                IconButton(
                    onClick = onHistory,
                    modifier = Modifier.size(56.dp)
                ) {
                    Icon(
                        Icons.Default.History,
                        contentDescription = "Song history",
                        modifier = Modifier.size(36.dp)
                    )
                }
            }
        }
    }
}

/**
 * Cover art, falling back the same way the player bar does: the song's artwork, then the station's
 * own icon, then the RadioPit tile. Talk radio and station idents rarely match anything in the
 * iTunes catalogue, so the fallbacks are the common case for a good part of the day, not an edge.
 */
@Composable
private fun Artwork(station: Station, artworkUrl: String?, size: Dp) {
    val box = Modifier
        .size(size.coerceAtLeast(120.dp))
        .clip(MaterialTheme.shapes.large)
    val tinted = box.background(MaterialTheme.colorScheme.surfaceVariant)

    when {
        artworkUrl != null -> AsyncImage(
            model = artworkUrl,
            contentDescription = "Album art",
            contentScale = ContentScale.Crop,
            modifier = tinted
        )
        !station.iconUrl.isNullOrBlank() -> {
            var iconFailed by remember(station.id) { mutableStateOf(false) }
            if (iconFailed) {
                FallbackArt(box)
            } else {
                AsyncImage(
                    model = station.iconUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    onError = { iconFailed = true },
                    modifier = tinted.padding(24.dp)
                )
            }
        }
        else -> FallbackArt(box)
    }
}

/**
 * The quiet "this is RadioPit" mark in the bottom corner, matching the one the Cast receiver puts
 * on a TV. It is deliberately understated — this screen is for looking at the album art, and a
 * player that shouts its own name over the artwork is a worse player. Held at 45% so it reads as a
 * signature rather than a label, the same weight the receiver uses.
 *
 * The logo tile is the same colour as the backdrop, so what actually shows here is the white arcs
 * on their own, with no visible square around them.
 */
@Composable
private fun AppMark(modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .alpha(0.45f)
    ) {
        Image(
            painter = painterResource(R.drawable.ic_radiopit_logo),
            contentDescription = null,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(8.dp))
        Column {
            Text(
                text = "RadioPit",
                style = MaterialTheme.typography.labelMedium,
                color = Color.White
            )
            Text(
                text = "radiopit.fm",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.copy(alpha = 0.6f)
            )
        }
    }
}

/**
 * The RadioPit tile, filling the art square. It is painted on [ShowcaseBackground] rather than on
 * the surface tint the other two cases use, because the tile baked into the drawable carries its
 * own 20% corner radius — far rounder than the `shapes.large` clip around it — so any colour behind
 * it shows through as four wedges in the corners. On the backdrop colour the tile edge vanishes
 * altogether and only the white arcs read, the same way the mark does on the Cast receiver.
 */
@Composable
private fun FallbackArt(modifier: Modifier) {
    Image(
        painter = painterResource(R.drawable.ic_radiopit_logo),
        contentDescription = null,
        modifier = modifier.background(ShowcaseBackground)
    )
}

/**
 * Station, then track. The ICY convention is "Artist - Title", so it is split on the first such
 * separator to give the title its own line at display size — but only when the split leaves two
 * non-empty halves, since plenty of stations send a bare programme name that would otherwise be
 * chopped at an unrelated hyphen.
 */
@Composable
private fun TrackText(
    station: Station,
    streamTitle: String?,
    streamInfo: StreamInfo?,
    usbDirectFormat: DacFormat?,
    isPlaying: Boolean,
    isBuffering: Boolean,
    isCasting: Boolean,
    castDeviceName: String?,
    /** Set while a remote player is selected: replaces the Playing/Paused line. */
    remoteLine: String? = null,
    /** Replaces "Connecting…" and offers a Retry now button. */
    reconnecting: Boolean = false,
    onRetryNow: () -> Unit = {},
    /** The stream failed for good: says so instead of "Paused". */
    hasError: Boolean = false
) {
    val parts = streamTitle?.split(" - ", limit = 2)?.map { it.trim() }
    val artist = parts?.takeIf { p -> p.size == 2 && p.none { it.isEmpty() } }?.first()
    val title = if (artist != null) parts!![1] else streamTitle

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = station.name,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = title ?: "—",
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        if (artist != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = artist,
                style = MaterialTheme.typography.titleLarge,
                color = PrimaryHover,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = when {
                remoteLine != null -> remoteLine
                isCasting && castDeviceName != null -> "Casting to $castDeviceName"
                isCasting -> "Casting…"
                reconnecting -> "Reconnecting…"
                isBuffering -> "Connecting…"
                hasError -> "Stream unavailable"
                else -> (if (isPlaying) "Playing" else "Paused") +
                    (streamInfo?.let { " · ${it.label}" } ?: "")
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (reconnecting && remoteLine == null && !isCasting) {
            TextButton(onClick = onRetryNow) { Text("Retry now") }
        }
        // The output side of the chain, under the source side above it.
        if (usbDirectFormat != null && !isCasting) {
            Spacer(Modifier.height(8.dp))
            DacDirectBadge(usbDirectFormat)
        }
    }
}

@Composable
private fun Controls(
    viewModel: RadioViewModel,
    isPlaying: Boolean,
    isBuffering: Boolean,
    isCasting: Boolean,
    canStep: Boolean
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (isCasting) {
            // Nothing on this device is playing during a cast, so play/pause and station stepping
            // would be lying about what they control. Ending the cast is the one useful action.
            IconButton(onClick = { viewModel.stopCast() }, modifier = Modifier.size(PLAY_BUTTON)) {
                Icon(
                    Icons.Default.CastConnected,
                    contentDescription = "Stop casting",
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(48.dp)
                )
            }
            return@Row
        }

        IconButton(
            onClick = { viewModel.playAdjacentStation(-1) },
            enabled = canStep,
            modifier = Modifier.size(STEP_BUTTON)
        ) {
            Icon(
                Icons.Default.SkipPrevious,
                contentDescription = "Previous station",
                modifier = Modifier.size(44.dp)
            )
        }

        if (isBuffering) {
            Box(modifier = Modifier.size(PLAY_BUTTON), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(52.dp), strokeWidth = 3.dp)
            }
        } else {
            IconButton(
                onClick = { viewModel.togglePlayPause() },
                modifier = Modifier.size(PLAY_BUTTON)
            ) {
                Icon(
                    if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    tint = PrimaryHover,
                    modifier = Modifier.size(64.dp)
                )
            }
        }

        IconButton(
            onClick = { viewModel.playAdjacentStation(1) },
            enabled = canStep,
            modifier = Modifier.size(STEP_BUTTON)
        ) {
            Icon(
                Icons.Default.SkipNext,
                contentDescription = "Next station",
                modifier = Modifier.size(44.dp)
            )
        }

        Spacer(Modifier.width(8.dp))
        IconButton(
            onClick = { viewModel.stopPlayback() },
            modifier = Modifier.size(STEP_BUTTON)
        ) {
            Icon(
                Icons.Default.Stop,
                contentDescription = "Stop",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(36.dp)
            )
        }
    }
}
