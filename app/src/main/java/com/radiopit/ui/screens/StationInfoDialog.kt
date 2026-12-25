package com.radiopit.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.radiopit.data.api.RadioBrowserApiClient
import com.radiopit.data.model.RadioBrowserStation
import com.radiopit.data.model.Station
import com.radiopit.data.util.streamInfoLabel
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * "Station info" from a library tile's ⋮ menu: the same details as a search result
 * ([StationDetails]), for a saved station. The web player shows them under an ⓘ on the tile;
 * here they sit behind the menu, because a tap that misses a small button on a phone would
 * start the station instead.
 *
 * A saved station keeps only its stream URL, so the directory record is looked up by URL
 * (/json/stations/byurl). Answers are kept for the life of the process; the directory changes
 * once a night at most. A failure is not kept, so reopening the dialog tries again.
 */
private object StationInfoCache {
    /** Stream URL -> the record to show, or null for "not in the directory". */
    val byUrl = ConcurrentHashMap<String, Optional>()
    class Optional(val station: RadioBrowserStation?)
}

/**
 * Several directory entries can share one stream (duplicate submissions, a station re-listed
 * under a new name); the server already returns only exact matches. Takes the first, as
 * libPickMatch() in web/public/app.js does today — when that one learns to rank, do the same here.
 */
private fun pickDirectoryMatch(candidates: List<RadioBrowserStation>): RadioBrowserStation? =
    candidates.firstOrNull()

private sealed interface InfoState {
    data object Loading : InfoState
    data class Found(val station: RadioBrowserStation) : InfoState
    data object NotFound : InfoState
    data object Failed : InfoState
}

@Composable
fun StationInfoDialog(station: Station, onTag: (String) -> Unit, onDismiss: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    // Keyed by directory host too: a custom server setting moves the directory.
    val cacheKey = RadioBrowserApiClient.baseUrl + "|" + station.url
    // The dialog lingers a frame after a tag tap; a second tap must not navigate twice.
    var tagTapped by remember { mutableStateOf(false) }
    var state by remember(cacheKey) {
        mutableStateOf<InfoState>(
            StationInfoCache.byUrl[cacheKey]?.let { c -> c.station?.let { InfoState.Found(it) } ?: InfoState.NotFound }
                ?: InfoState.Loading
        )
    }

    LaunchedEffect(station.url, attempt) {
        if (state != InfoState.Loading) return@LaunchedEffect
        state = try {
            val response = RadioBrowserApiClient.service.stationsByUrl(station.url)
            if (!response.isSuccessful) InfoState.Failed
            else {
                val match = pickDirectoryMatch(response.body() ?: emptyList())
                StationInfoCache.byUrl[cacheKey] = StationInfoCache.Optional(match)
                match?.let { InfoState.Found(it) } ?: InfoState.NotFound
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            InfoState.Failed
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(station.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Box(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                when (val s = state) {
                    InfoState.Loading -> CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center).padding(16.dp).size(32.dp)
                    )
                    is InfoState.Found -> StationDetails(
                        s.station,
                        onTag = { tag -> if (!tagTapped) { tagTapped = true; onTag(tag) } },
                        inDialog = true
                    )
                    InfoState.NotFound -> Text(
                        "This stream is not in the station directory." +
                            (station.streamInfoLabel()?.let { " Stream: $it." } ?: ""),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    InfoState.Failed -> Text(
                        "Could not reach the station directory.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = if (state == InfoState.Failed) {
            { TextButton(onClick = { state = InfoState.Loading; attempt++ }) { Text("Retry") } }
        } else null
    )
}
