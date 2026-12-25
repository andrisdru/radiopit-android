package com.radiopit.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Radio
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import com.radiopit.data.api.AiEvent
import com.radiopit.data.api.AiSearchClient
import com.radiopit.data.api.ApiClient
import com.radiopit.data.api.RadioBrowserApiClient
import com.radiopit.data.model.RadioBrowserCategory
import com.radiopit.data.model.RadioBrowserStation
import com.radiopit.data.util.CountryOption
import com.radiopit.data.util.SearchQuality
import com.radiopit.data.util.countryFlag
import com.radiopit.data.util.countryOptions
import com.radiopit.data.util.countrySuggestions
import com.radiopit.data.util.homepageLabel
import com.radiopit.data.util.isLossless
import com.radiopit.data.util.resolveCountry
import com.radiopit.data.util.safeHomepage
import com.radiopit.ui.viewmodel.RadioViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.Collator

private const val RB_LIMIT = 50

// The tabs, in the order they are shown. Ask AI sits between Search and Browse, as on the web, and
// only appears when the server has it on (`aiAvailable`), so these are names, not positions to count.
private const val TAB_SEARCH = 0
private const val TAB_AI = 1
private const val TAB_BROWSE = 2
private const val TAB_MANUAL = 3

// Ask AI's example chips: what the chip says, and the sentence it asks. The web's are the same four.
private val AI_EXAMPLES = listOf(
    "Smooth jazz, rainy evening" to "smooth jazz for a rainy evening",
    "Japanese city pop" to "Japanese city pop",
    "Upbeat 80s hits" to "upbeat 80s hits",
    "Calm for studying" to "calm music for studying"
)

// Search as you type: how long the text fields wait after the last keystroke. Same as the web player.
private const val RB_TYPE_DELAY_MS = 400L

// Auto-load starts the next page when the last row on screen is this close to the end of the list.
private const val AUTO_LOAD_AHEAD = 4

/**
 * Presses "Load more" for the user: calls [loadMore] whenever the list is scrolled to within
 * [AUTO_LOAD_AHEAD] rows of its end and [canLoad] says a page may be fetched. The button stays as
 * the fallback — [canLoad] goes false after a failed page, so a dead API is not retried in a loop.
 */
@Composable
private fun AutoLoadMore(listState: LazyListState, canLoad: () -> Boolean, loadMore: () -> Unit) {
    val currentCanLoad by rememberUpdatedState(canLoad)
    val currentLoadMore by rememberUpdatedState(loadMore)
    LaunchedEffect(listState) {
        // Re-evaluated whenever the scroll position or any state canLoad() reads changes; it goes
        // false while a page loads, so a page that still leaves the end in view loads the next.
        snapshotFlow {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: return@snapshotFlow false
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 1 - AUTO_LOAD_AHEAD && currentCanLoad()
        }
            .distinctUntilChanged()
            .collect { if (it) currentLoadMore() }
    }
}

// One tag is worth finding without typing: "lossless", which the directory mirror derives at sync
// time. It has about a hundred stations, just under the top-100 cutoff of the plain tag list, so
// the list is given it explicitly and shows it first (A-Z mode files it under L as usual).
private const val FEATURED_TAG = "lossless"

// How long the list waits for that extra request before showing without it.
private const val FEATURED_WAIT_MS = 1_500L

private suspend fun fetchFeaturedTag(): RadioBrowserCategory? = try {
    val params = mapOf(
        "order" to "stationcount", "reverse" to "true", "limit" to "100", "hidebroken" to "true"
    )
    RadioBrowserApiClient.service.getCategoriesFiltered("tags", FEATURED_TAG, params)
        .body()?.firstOrNull { it.name == FEATURED_TAG && it.stationCount > 0 }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null // best effort: the list is fine without it
}

/** Leading letter used to group a name in A–Z mode; anything non-alphabetic buckets under "#". */
private fun browseLetter(name: String): String {
    val ch = name.trim().firstOrNull()?.uppercaseChar() ?: return "#"
    return if (ch.isLetter()) ch.toString() else "#"
}

internal fun formatCount(n: Int): String = when {
    n >= 1000 -> "${n / 1000}.${(n % 1000) / 100}k"
    else -> n.toString()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun AddEditStationScreen(
    viewModel: RadioViewModel,
    stationId: String?,
    preselectedPlaylistId: String? = null,
    // A tag tapped in a library station's "Station info": open on Search with that tag searched.
    initialTag: String? = null,
    onDone: () -> Unit
) {
    val stations by viewModel.stations.collectAsState()
    val playlists by viewModel.playlists.collectAsState()

    val existingStation = remember(stationId, stations) {
        stationId?.let { id -> stations.find { it.id == id } }
    }

    var name by remember(existingStation) { mutableStateOf(existingStation?.name ?: "") }
    var url by remember(existingStation) { mutableStateOf(existingStation?.url ?: "") }
    var iconUrl by remember(existingStation) { mutableStateOf(existingStation?.iconUrl ?: "") }
    var selectedPlaylistId by remember(existingStation) { mutableStateOf(existingStation?.playlistId ?: preselectedPlaylistId) }
    // The directory result the form was filled from; its codec/bitrate seed the new station's info line.
    var pickedStation by remember { mutableStateOf<RadioBrowserStation?>(null) }
    var showPlaylistDropdown by remember { mutableStateOf(false) }
    var nameError by remember { mutableStateOf(false) }
    var urlError by remember { mutableStateOf(false) }

    val isEditing = existingStation != null
    val selectedPlaylistName = playlists.find { it.id == selectedPlaylistId }?.name ?: "None"

    // Tabs (see TAB_*): Search, Ask AI (when the server has it), Browse, Manual; only when adding
    var selectedTab by remember { mutableStateOf(TAB_SEARCH) }

    // ── Search state ──────────────────────────────────────────────────────────
    var rbName by remember { mutableStateOf("") }
    var rbTag by remember { mutableStateOf("") }
    var rbLanguage by remember { mutableStateOf("") }
    var rbQuality by remember { mutableStateOf(SearchQuality.ANY) }
    var rbResults by remember { mutableStateOf<List<RadioBrowserStation>>(emptyList()) }
    var rbIsLoading by remember { mutableStateOf(false) }
    var rbHasMore by remember { mutableStateOf(false) }
    var rbOffset by remember { mutableStateOf(0) }
    var rbLastParams by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var rbStatusMsg by remember { mutableStateOf("") }
    // One job for every search request (first page, Load more, Popular). A new one cancels the one
    // in flight, so with search as you type an older, slower answer can never land on a newer one.
    var rbJob by remember { mutableStateOf<Job?>(null) }
    // The query of the last search started, so the typing debounce does not repeat it.
    var rbLastQuery by remember { mutableStateOf<Map<String, String>?>(null) }
    // Set when a "Load more" page failed: auto-load stops until the next search; the button stays.
    var rbAutoLoadBlocked by remember { mutableStateOf(false) }
    val rbListState = rememberLazyListState()

    // ── Ask AI state ──────────────────────────────────────────────────────────
    val apiKey by viewModel.apiKey.collectAsState()
    // Whether this server has Ask AI on (GET api/ai-search/status); the tab exists only then.
    var aiEnabled by remember { mutableStateOf(false) }
    var aiQuery by remember { mutableStateOf("") }
    var aiResults by remember { mutableStateOf<List<RadioBrowserStation>>(emptyList()) }
    var aiRunning by remember { mutableStateOf(false) }
    var aiStatus by remember { mutableStateOf("") }
    var aiJob by remember { mutableStateOf<Job?>(null) }
    val aiListState = rememberLazyListState()
    // The tab needs a real account (the endpoint wants a key) and the server's say-so.
    val aiAvailable = !isEditing && aiEnabled && apiKey.isNotEmpty()

    // ── Country: a list of codes, not free text ───────────────────────────────
    // The field filters the directory's country list; picking one sends its ISO code
    // (`countrycode`). Free text sent as `country` was a substring match on spelled-out names.
    var rbCountryText by remember { mutableStateOf("") }
    var rbCountryCode by remember { mutableStateOf<String?>(null) }
    var countryList by remember { mutableStateOf<List<CountryOption>>(emptyList()) }
    var countriesLoaded by remember { mutableStateOf(false) }
    var showCountryDropdown by remember { mutableStateOf(false) }
    val filteredCountries = remember(rbCountryText, countryList) { countrySuggestions(rbCountryText, countryList) }

    // Stream URLs already in the library, for the "In library" mark on results.
    val libraryUrls = remember(stations) { stations.map { it.url }.toSet() }
    fun inLibrary(st: RadioBrowserStation) = st.urlResolved in libraryUrls || st.url in libraryUrls

    // ── Browse state ──────────────────────────────────────────────────────────
    var browseSubCat by remember { mutableStateOf("tags") }
    var browseCatItems by remember { mutableStateOf<List<RadioBrowserCategory>>(emptyList()) }
    var browseIsLoadingCats by remember { mutableStateOf(false) }
    var browseSelectedValue by remember { mutableStateOf<String?>(null) }
    var browseStations by remember { mutableStateOf<List<RadioBrowserStation>>(emptyList()) }
    var browseIsLoadingStations by remember { mutableStateOf(false) }
    var browseOffset by remember { mutableStateOf(0) }
    var browseHasMore by remember { mutableStateOf(false) }
    var browseCatsLoaded by remember { mutableStateOf(false) }
    // One filter box drives whichever list is on screen: the category list by name
    // (asked of the directory, so it reaches past the top 100), or a category's
    // stations by station name. Two fields so Back restores what was typed on the
    // category list.
    var browseCatFilter by remember { mutableStateOf("") }
    var browseStationFilter by remember { mutableStateOf("") }
    var browseCatStatus by remember { mutableStateOf("") }
    // The category's station count from the list, for "Showing 50 of 1,523".
    var browseSelectedCount by remember { mutableStateOf(0) }
    // One job per list. A new request cancels the one in flight, which is both the
    // typing debounce and the guard against an older, broader answer landing last.
    var browseCatJob by remember { mutableStateOf<Job?>(null) }
    var browseStationJob by remember { mutableStateOf<Job?>(null) }
    // Same as rbAutoLoadBlocked, for a category's station list.
    var browseAutoLoadBlocked by remember { mutableStateOf(false) }
    val browseListState = rememberLazyListState()
    // false = station-count order as returned by the API, true = alphabetical.
    val browseSortAz by viewModel.browseSortAz.collectAsState()
    // Same toggle for the station list inside a category: false = most voted, true = A–Z.
    val browseStationSortAz by viewModel.browseStationSortAz.collectAsState()

    // Sorting is local — the full category list is already in memory, so the
    // toggle never costs another API round-trip.
    val browseDisplayItems = remember(browseCatItems, browseSortAz) {
        if (browseSortAz) {
            val collator = Collator.getInstance().apply { strength = Collator.PRIMARY }
            browseCatItems.sortedWith(compareBy(collator) { it.name })
        } else {
            browseCatItems
        }
    }
    val browseLetterGroups = remember(browseDisplayItems, browseSortAz) {
        if (browseSortAz) browseDisplayItems.groupBy { browseLetter(it.name) } else emptyMap()
    }

    val scope = rememberCoroutineScope()

    // Listen-before-adding for the result rows. Released with the screen, and stopped when the
    // app leaves the foreground: it has no service behind it, so it must not outlive the screen.
    val context = LocalContext.current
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
    LaunchedEffect(selectedTab) { preview.stop() }
    // A new search or category replaces the rows; a preview whose row is gone has no button left
    // to stop it. ("Load more" only appends, so the previewed row survives that.)
    LaunchedEffect(rbResults, browseStations, aiResults) {
        val id = preview.activeId
        if (id != null && rbResults.none { it.id == id } && browseStations.none { it.id == id } &&
            aiResults.none { it.id == id }
        ) preview.stop()
    }

    // ── Ask AI ────────────────────────────────────────────────────────────────
    // Separate from Search on purpose, as on the web: its own list, status and job, so a form
    // search, Popular, a ✕ or Reset can neither cancel nor wipe a run that is costing money. Only
    // the row (StationResultItem) and the add form are shared.
    // The run is collected in `scope`, which ends with the screen, and the flow's cancellation
    // cancels the HTTP call; that is what tells the server to stop (see AiSearchClient).
    fun cancelAi() {
        aiJob?.cancel()
        aiJob = null
        aiRunning = false
        aiStatus = ""
    }

    fun doAsk(sentence: String = aiQuery) {
        val text = sentence.trim()
        // While a run is going a second Ask is ignored: restarting would abort a paid run.
        if (text.isEmpty() || aiRunning) return
        aiQuery = text
        aiResults = emptyList()
        aiStatus = "Thinking…"
        aiRunning = true
        aiJob = scope.launch {
            try {
                AiSearchClient.ask(ApiClient.getBaseUrl(), apiKey, text).collect { event ->
                    when (event) {
                        is AiEvent.Progress -> aiStatus = event.text
                        is AiEvent.Result -> {
                            aiResults = event.picks
                            aiStatus = when {
                                event.picks.isNotEmpty() -> "${event.picks.size} suggestions"
                                event.message.isNotBlank() -> event.message
                                else -> "No stations found. Try describing it differently."
                            }
                            aiListState.requestScrollToItem(0)
                        }
                        is AiEvent.Failed -> aiStatus = event.message
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                aiStatus = "Something went wrong. Please try again."
            }
            aiRunning = false
        }
    }

    fun selectStation(station: RadioBrowserStation) {
        preview.stop()
        name = station.name
        url = station.urlResolved.ifBlank { station.url }
        iconUrl = station.favicon
        pickedStation = station
        nameError = false
        urlError = false
        selectedTab = TAB_MANUAL
    }

    // Old results stay on screen until the new ones arrive (typing a word letter by letter should
    // not blank the list each time). A first page replaces them and scrolls back to the top.
    // `rbIsLoading = false` is set on each finished path, not in `finally`: a cancelled job's
    // `finally` runs after its replacement has started and would clear the new job's spinner.
    fun doSearchPage(params: Map<String, String>, offset: Int, append: Boolean) {
        rbJob?.cancel()
        rbIsLoading = true
        rbJob = scope.launch {
            try {
                val fullParams = params + mapOf(
                    "limit" to RB_LIMIT.toString(),
                    "offset" to offset.toString(),
                    "hidebroken" to "true",
                    "order" to "votes",
                    "reverse" to "true"
                )
                val response = RadioBrowserApiClient.service.searchStations(fullParams)
                if (response.isSuccessful) {
                    val results = response.body() ?: emptyList()
                    // distinctBy: a nightly re-sync between two pages can return a station twice,
                    // and a repeated key crashes the LazyColumn.
                    rbResults = if (append) (rbResults + results).distinctBy { it.id } else results
                    rbHasMore = results.size >= RB_LIMIT
                    rbOffset = offset + results.size
                    rbLastParams = params
                    rbStatusMsg = if (rbResults.isEmpty()) "No stations found." else "${rbResults.size} result${if (rbResults.size != 1) "s" else ""}"
                    rbAutoLoadBlocked = false
                    // requestScrollToItem, not scrollToItem: the suspending one waits for the
                    // list's first layout, which never comes when the answer is empty (the list
                    // is not shown), so the code after it, rbIsLoading = false, never ran.
                    if (!append) rbListState.requestScrollToItem(0)
                } else {
                    rbStatusMsg = "Search failed (${response.code()})"
                    if (append) rbAutoLoadBlocked = true else rbResults = emptyList()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rbStatusMsg = "Search failed: ${e.message}"
                if (append) rbAutoLoadBlocked = true else rbResults = emptyList()
            }
            rbIsLoading = false
        }
    }

    // The form as directory query parameters, or null when it asks for nothing. The web player's
    // twin is rbFormParams() in web/public/app.js.
    fun searchParams(): Map<String, String>? {
        val name = rbName.trim()
        val tag = rbTag.trim()
        val language = rbLanguage.trim()
        val countryText = rbCountryText.trim()
        if (name.isEmpty() && tag.isEmpty() && language.isEmpty() && countryText.isEmpty() &&
            rbQuality == SearchQuality.ANY
        ) return null
        return buildMap {
            if (name.isNotEmpty()) put("name", name)
            if (tag.isNotEmpty()) put("tag", tag)
            if (language.isNotEmpty()) put("language", language)
            if (countryText.isNotEmpty()) {
                // Picked from the list, or typed text that clearly names one ("uk", "Germany");
                // otherwise the old substring search, rather than a guess.
                val code = rbCountryCode ?: resolveCountry(countryText, countryList)?.code
                if (code != null) put("countrycode", code) else put("country", countryText)
            }
            putAll(rbQuality.params)
        }
    }

    fun doSearch() {
        val params = searchParams()
        if (params == null) {
            rbStatusMsg = "Enter at least one search term."
            return
        }
        rbLastQuery = params
        doSearchPage(params, 0, false)
    }

    fun doPopular() {
        rbJob?.cancel()
        rbIsLoading = true
        // The form as it stands counts as searched, so a typing debounce still waiting does
        // not wake up and replace the Popular list.
        rbLastQuery = searchParams()
        rbJob = scope.launch {
            rbStatusMsg = ""
            try {
                val response = RadioBrowserApiClient.service.getTopStations()
                if (response.isSuccessful) {
                    val results = response.body() ?: emptyList()
                    rbResults = results
                    rbHasMore = false
                    rbStatusMsg = "Top ${results.size} stations by votes"
                    rbListState.requestScrollToItem(0)
                } else {
                    rbStatusMsg = "Failed to load popular stations (${response.code()})"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                rbStatusMsg = "Failed: ${e.message}"
            }
            rbIsLoading = false
        }
    }

    // A tag tapped in a result's details: a fresh search for it, on the Search tab (the result
    // may be on Browse). Quality stays, as on the web: it is a filter the user chose.
    fun searchByTag(tag: String) {
        rbName = ""
        rbTag = tag
        rbLanguage = ""
        rbCountryText = ""
        rbCountryCode = null
        selectedTab = TAB_SEARCH
        doSearch()
    }

    // The quiet empty state shared by Reset and a ✕ that empties the form: no request, no
    // "Enter at least one search term" prompt. The job in flight is cancelled and its spinner
    // cleared here, since a cancelled job never reaches its own `rbIsLoading = false`.
    fun clearSearchResults() {
        rbJob?.cancel()
        rbIsLoading = false
        rbResults = emptyList()
        rbHasMore = false
        rbStatusMsg = ""
        rbLastQuery = null
    }

    // After a ✕ (the field is already emptied). A tap is deliberate, unlike backspacing: with
    // something left in the form, search for that at once, as the country list does; with
    // nothing left, clear quietly. The twin of rbClearField() in web/public/app.js.
    fun afterFieldCleared() {
        if (searchParams() != null) doSearch() else clearSearchResults()
    }

    // Reset: every field back to its default and the results gone. The web's Reset also
    // forgets the remembered search; this screen remembers none yet (ROADMAP).
    fun resetSearch() {
        rbName = ""
        rbTag = ""
        rbLanguage = ""
        rbCountryText = ""
        rbCountryCode = null
        showCountryDropdown = false
        rbQuality = SearchQuality.ANY
        clearSearchResults()
    }

    // Keyed on Unit, so it runs once per visit and a recomposition never re-runs the search.
    LaunchedEffect(Unit) {
        if (stationId == null && !initialTag.isNullOrBlank()) searchByTag(initialTag)
    }

    // Search as you type. Text fields wait for a pause; the country list and Quality call
    // doSearch() themselves, and then this sees the same query and does not repeat it.
    // The country *text* is not a key: a half-typed name is not a search, a picked one is.
    // Compared after the wait, so a search key pressed meanwhile is not repeated.
    LaunchedEffect(rbName, rbTag, rbLanguage, rbCountryCode, rbQuality) {
        if (searchParams() == null) return@LaunchedEffect // emptied: keep the old results
        delay(RB_TYPE_DELAY_MS)
        val params = searchParams() ?: return@LaunchedEffect
        if (params == rbLastQuery) return@LaunchedEffect
        doSearch()
    }

    // `debounceMs` is set when the call comes from typing: the job waits first, and the
    // next keystroke cancels it before it has asked anything.
    fun loadBrowseCategories(subCat: String, filter: String = browseCatFilter.trim(), debounceMs: Long = 0) {
        browseCatJob?.cancel()
        // Set now, not inside the coroutine: that is dispatched a frame later, and
        // the empty-state text would flash in between.
        if (debounceMs == 0L) browseIsLoadingCats = true
        browseCatJob = scope.launch {
            if (debounceMs > 0) delay(debounceMs)
            browseIsLoadingCats = true
            browseCatStatus = ""
            // Runs alongside the list instead of after it.
            val featured = if (subCat == "tags" && filter.isEmpty()) async { fetchFeaturedTag() } else null
            try {
                val response = if (filter.isEmpty()) {
                    when (subCat) {
                        "countries" -> RadioBrowserApiClient.service.getCountries()
                        "languages" -> RadioBrowserApiClient.service.getLanguages()
                        else -> RadioBrowserApiClient.service.getTags()
                    }
                } else {
                    // Same ordering and limit as the unfiltered calls. Countries omit
                    // hidebroken there too, so the counts match either way.
                    val params = buildMap {
                        put("order", "stationcount")
                        put("reverse", "true")
                        put("limit", "100")
                        if (subCat != "countries") put("hidebroken", "true")
                    }
                    RadioBrowserApiClient.service.getCategoriesFiltered(subCat, filter, params)
                }
                if (response.isSuccessful) {
                    val items = (response.body() ?: emptyList()).filter { it.stationCount > 0 }
                    // Assigned once, so the list does not appear and then jump when the tag arrives.
                    val tag = featured?.let { withTimeoutOrNull(FEATURED_WAIT_MS) { it.await() } }
                    browseCatItems = if (tag != null && items.none { it.name == tag.name }) listOf(tag) + items else items
                    if (filter.isNotEmpty() && browseCatItems.isEmpty()) {
                        browseCatStatus = "Nothing matches “$filter”."
                    }
                } else {
                    browseCatItems = emptyList()
                    browseCatStatus = "Failed to load (${response.code()})"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                browseCatItems = emptyList()
                browseCatStatus = "Failed to load: ${e.message}"
            }
            browseIsLoadingCats = false
            browseCatsLoaded = true
        }
    }

    // `sortAz` is passed in rather than read from the collected flow: the toggle writes the
    // preference asynchronously, so the flow would still hold the old value at call time.
    fun loadBrowseStations(
        subCat: String, value: String, offset: Int, append: Boolean, sortAz: Boolean,
        debounceMs: Long = 0
    ) {
        browseStationJob?.cancel()
        // Set now, not inside the coroutine: that is dispatched a frame later, and
        // the empty-state text would flash in between.
        if (debounceMs == 0L) browseIsLoadingStations = true
        browseStationJob = scope.launch {
            if (debounceMs > 0) delay(debounceMs)
            browseIsLoadingStations = true
            if (!append) {
                browseStations = emptyList()
                browseHasMore = false
                browseAutoLoadBlocked = false
            }
            try {
                val paramKey = when (subCat) {
                    "countries" -> "country"
                    "languages" -> "language"
                    else -> "tag"
                }
                val name = browseStationFilter.trim()
                val params = buildMap {
                    put(paramKey, value)
                    // Exact, not substring: the list said "pop — 6k", so the stations
                    // behind it must be the ones tagged exactly pop, not k-pop and
                    // synthpop besides — and "of N" is only true for the exact match.
                    put("${paramKey}Exact", "true")
                    if (name.isNotEmpty()) put("name", name)
                    put("hidebroken", "true")
                    // Paged results, so the ordering has to come from the API, not a local sort.
                    put("order", if (sortAz) "name" else "votes")
                    put("reverse", (!sortAz).toString())
                    put("limit", RB_LIMIT.toString())
                    put("offset", offset.toString())
                }
                val response = RadioBrowserApiClient.service.searchStations(params)
                if (response.isSuccessful) {
                    val results = response.body() ?: emptyList()
                    browseStations = if (append) (browseStations + results).distinctBy { it.id } else results
                    browseHasMore = results.size >= RB_LIMIT
                    browseOffset = offset + results.size
                    if (append) browseAutoLoadBlocked = false
                    else browseListState.requestScrollToItem(0)
                } else if (append) {
                    browseAutoLoadBlocked = true // the Load more button stays for a retry
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (append) browseAutoLoadBlocked = true
            }
            browseIsLoadingStations = false
        }
    }

    // Asked once per screen (the answer is kept for the process); a failed check just leaves the tab out.
    // Not when editing a station: the tab never shows there.
    LaunchedEffect(Unit) {
        if (!isEditing) aiEnabled = AiSearchClient.isEnabled(ApiClient.getBaseUrl()) == true
    }
    // If the tab goes away while it is selected (the key vanishing), land on Search, not on nothing.
    LaunchedEffect(aiAvailable) { if (!aiAvailable && selectedTab == TAB_AI) selectedTab = TAB_SEARCH }

    LaunchedEffect(selectedTab) {
        // Leaving the tab stops a run in flight: nobody is waiting for it, and it costs money.
        if (selectedTab != TAB_AI && aiRunning) cancelAi()
        if (selectedTab == TAB_SEARCH && !countriesLoaded) {
            countriesLoaded = true
            try {
                // All of them (getCountries() stops at 100), most stations first.
                val params = mapOf("order" to "stationcount", "reverse" to "true", "hidebroken" to "true")
                val response = RadioBrowserApiClient.service.getCountryList(params)
                if (response.isSuccessful) countryList = countryOptions(response.body() ?: emptyList())
                else countriesLoaded = false // try again next time the tab opens
            } catch (e: CancellationException) {
                countriesLoaded = false
                throw e
            } catch (_: Exception) {
                countriesLoaded = false
            }
        }
        if (selectedTab == TAB_BROWSE && !browseCatsLoaded) {
            loadBrowseCategories(browseSubCat)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isEditing) "Edit Station" else "Add Station") },
                navigationIcon = {
                    IconButton(onClick = onDone) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (!isEditing) {
                // TabRow wants a position, and without Ask AI the others sit one place earlier, so
                // the position is looked up from what is shown, not taken from the TAB_* value.
                val shownTabs = buildList {
                    add(TAB_SEARCH to "Search")
                    if (aiAvailable) add(TAB_AI to "Ask AI")
                    add(TAB_BROWSE to "Browse")
                    add(TAB_MANUAL to "Manual")
                }
                TabRow(selectedTabIndex = shownTabs.indexOfFirst { it.first == selectedTab }.coerceAtLeast(0)) {
                    shownTabs.forEach { (id, label) ->
                        Tab(selected = selectedTab == id, onClick = { selectedTab = id }, text = { Text(label) })
                    }
                }
            }

            // ── Search tab ────────────────────────────────────────────────────
            if (!isEditing && selectedTab == TAB_SEARCH) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = "Station data provided by radio-browser.info. Streams are community-maintained — we can't guarantee every link is active.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = rbName,
                            onValueChange = { rbName = it },
                            label = { Text("Name") },
                            placeholder = { Text("e.g. BBC") },
                            trailingIcon = if (rbName.isNotEmpty()) {
                                {
                                    IconButton(onClick = { rbName = ""; afterFieldCleared() }) {
                                        Icon(Icons.Default.Close, contentDescription = "Clear name")
                                    }
                                }
                            } else null,
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { doSearch() })
                        )
                        OutlinedTextField(
                            value = rbTag,
                            onValueChange = { rbTag = it },
                            label = { Text("Genre") },
                            placeholder = { Text("e.g. jazz") },
                            trailingIcon = if (rbTag.isNotEmpty()) {
                                {
                                    IconButton(onClick = { rbTag = ""; afterFieldCleared() }) {
                                        Icon(Icons.Default.Close, contentDescription = "Clear genre")
                                    }
                                }
                            } else null,
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { doSearch() })
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ExposedDropdownMenuBox(
                            expanded = showCountryDropdown && filteredCountries.isNotEmpty(),
                            onExpandedChange = { showCountryDropdown = it },
                            modifier = Modifier.weight(1f)
                        ) {
                            OutlinedTextField(
                                value = rbCountryText,
                                // Editing the text drops the picked country; the search then
                                // resolves the text itself (see searchParams()).
                                onValueChange = {
                                    val hadCode = rbCountryCode != null
                                    rbCountryText = it
                                    rbCountryCode = null
                                    showCountryDropdown = true
                                    // The country text is not a key of the typing search, so an
                                    // emptied field would leave the old country filtering.
                                    if (it.isBlank() && !hadCode && searchParams() != null) doSearch()
                                },
                                label = { Text("Country") },
                                placeholder = { Text("e.g. Germany") },
                                leadingIcon = rbCountryCode?.let { code -> { Text(countryFlag(code)) } },
                                trailingIcon = if (rbCountryText.isNotEmpty()) {
                                    {
                                        IconButton(onClick = {
                                            rbCountryText = ""
                                            rbCountryCode = null
                                            showCountryDropdown = false
                                            afterFieldCleared()
                                        }) {
                                            Icon(Icons.Default.Close, contentDescription = "Clear country")
                                        }
                                    }
                                } else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .menuAnchor(MenuAnchorType.PrimaryEditable),
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = {
                                    showCountryDropdown = false
                                    doSearch()
                                })
                            )
                            ExposedDropdownMenu(
                                expanded = showCountryDropdown && filteredCountries.isNotEmpty(),
                                onDismissRequest = { showCountryDropdown = false }
                            ) {
                                filteredCountries.forEach { country ->
                                    DropdownMenuItem(
                                        text = {
                                            Text("${countryFlag(country.code)}  ${country.name}  (${"%,d".format(country.stationCount)})")
                                        },
                                        onClick = {
                                            rbCountryText = country.name
                                            rbCountryCode = country.code
                                            showCountryDropdown = false
                                            doSearch()
                                        }
                                    )
                                }
                            }
                        }
                        OutlinedTextField(
                            value = rbLanguage,
                            onValueChange = { rbLanguage = it },
                            label = { Text("Language") },
                            placeholder = { Text("e.g. english") },
                            trailingIcon = if (rbLanguage.isNotEmpty()) {
                                {
                                    IconButton(onClick = { rbLanguage = ""; afterFieldCleared() }) {
                                        Icon(Icons.Default.Close, contentDescription = "Clear language")
                                    }
                                }
                            } else null,
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { doSearch() })
                        )
                    }
                    // Quality: picking one searches at once.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState())
                    ) {
                        Text(
                            "Quality",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        SearchQuality.entries.forEach { q ->
                            FilterChip(
                                selected = rbQuality == q,
                                onClick = {
                                    if (rbQuality != q) {
                                        rbQuality = q
                                        if (searchParams() != null) doSearch()
                                    }
                                },
                                label = { Text(q.label) }
                            )
                        }
                    }
                    // Both stay enabled while a search runs: a new one cancels the one in flight.
                    // Half the default side padding pays for the Reset icon, so "Searching…" and
                    // its spinner still fit on a 360 dp phone.
                    val compactButtonPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { doSearch() },
                            modifier = Modifier.weight(1f),
                            contentPadding = compactButtonPadding
                        ) {
                            if (rbIsLoading && rbResults.isEmpty()) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            Text(if (rbIsLoading && rbResults.isEmpty()) "Searching…" else "Search")
                        }
                        OutlinedButton(
                            onClick = { doPopular() },
                            modifier = Modifier.weight(1f),
                            contentPadding = compactButtonPadding
                        ) {
                            Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Popular")
                        }
                        // An icon, not a labelled button: a third label would not fit this row on a
                        // narrow phone (the web instead moves Reset to its own line below 400 px).
                        IconButton(onClick = { resetSearch() }) {
                            Icon(Icons.Default.RestartAlt, contentDescription = "Reset search")
                        }
                    }
                    if (rbStatusMsg.isNotEmpty()) {
                        Text(
                            rbStatusMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (rbResults.isNotEmpty()) {
                        AutoLoadMore(
                            listState = rbListState,
                            canLoad = { rbHasMore && !rbIsLoading && !rbAutoLoadBlocked && rbResults.isNotEmpty() },
                            loadMore = { doSearchPage(rbLastParams, rbOffset, true) }
                        )
                        LazyColumn(
                            state = rbListState,
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(rbResults, key = { it.id }) { station ->
                                StationResultItem(
                                    station = station,
                                    previewStatus = preview.statusOf(station.id),
                                    inLibrary = inLibrary(station),
                                    onPreview = { preview.toggle(station.id, station.urlResolved.ifBlank { station.url }) },
                                    onTag = { searchByTag(it) },
                                    onClick = { selectStation(station) }
                                )
                            }
                            if (rbHasMore) {
                                item {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (rbIsLoading) {
                                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                        } else {
                                            OutlinedButton(onClick = { doSearchPage(rbLastParams, rbOffset, true) }) {
                                                Text("Load more")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ── Ask AI tab ────────────────────────────────────────────────────
            if (aiAvailable && selectedTab == TAB_AI) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = "Describe what you want to hear in your own words. An AI looks through our station " +
                                "catalogue and, when that is thin, the web, and checks that the streams really play. " +
                                "Your sentence is sent to an AI service, and suggestions can be wrong.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                        )
                    }
                    OutlinedTextField(
                        value = aiQuery,
                        onValueChange = { aiQuery = it.take(AiSearchClient.MAX_QUERY) },
                        label = { Text("What do you feel like hearing?") },
                        placeholder = { Text("e.g. calm jazz for a rainy evening") },
                        trailingIcon = if (aiQuery.isNotEmpty()) {
                            {
                                IconButton(onClick = { aiQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "Clear")
                                }
                            }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { doAsk() })
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AI_EXAMPLES.forEach { (label, sentence) ->
                            // Ignored while a run is going, like Ask: a restart would abort a paid run.
                            AssistChip(
                                onClick = { doAsk(sentence) },
                                label = { Text(label) },
                                enabled = !aiRunning
                            )
                        }
                    }
                    Button(
                        onClick = { doAsk() },
                        enabled = !aiRunning && aiQuery.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (aiRunning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(if (aiRunning) "Asking…" else "Ask AI")
                    }
                    if (aiStatus.isNotEmpty()) {
                        Text(
                            aiStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (aiResults.isNotEmpty()) {
                        LazyColumn(
                            state = aiListState,
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(aiResults, key = { it.id }) { station ->
                                StationResultItem(
                                    station = station,
                                    previewStatus = preview.statusOf(station.id),
                                    inLibrary = inLibrary(station),
                                    onPreview = { preview.toggle(station.id, station.urlResolved.ifBlank { station.url }) },
                                    onTag = { searchByTag(it) },
                                    onClick = { selectStation(station) }
                                )
                            }
                        }
                    }
                }
            }

            // ── Browse tab ────────────────────────────────────────────────────
            if (!isEditing && selectedTab == TAB_BROWSE) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (browseSelectedValue == null) {
                        // Sub-category chips
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf("tags" to "Tags", "countries" to "Countries", "languages" to "Languages").forEach { (key, label) ->
                                FilterChip(
                                    selected = browseSubCat == key,
                                    onClick = {
                                        if (browseSubCat != key) {
                                            browseSubCat = key
                                            browseCatsLoaded = false
                                            browseCatItems = emptyList()
                                            // A term typed for genres means nothing to countries.
                                            browseCatFilter = ""
                                            loadBrowseCategories(key, "")
                                        }
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                        // Sort toggle — purely local, no refetch.
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                        ) {
                            Text(
                                "Sort",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            listOf(false to "Popular", true to "A–Z").forEach { (az, label) ->
                                FilterChip(
                                    selected = browseSortAz == az,
                                    onClick = { viewModel.setBrowseSortAz(az) },
                                    label = { Text(label) }
                                )
                            }
                        }
                        BrowseFilterField(
                            value = browseCatFilter,
                            placeholder = "Filter " + when (browseSubCat) {
                                "countries" -> "countries"
                                "languages" -> "languages"
                                else -> "tags"
                            } + "…",
                            onChange = {
                                browseCatFilter = it
                                loadBrowseCategories(browseSubCat, it.trim(), debounceMs = 350)
                            },
                            onSubmit = { loadBrowseCategories(browseSubCat) },
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                        )
                        if (browseCatStatus.isNotEmpty() && !browseIsLoadingCats) {
                            Text(
                                browseCatStatus,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                            )
                        }
                        HorizontalDivider()
                        // Category list
                        if (browseIsLoadingCats) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        } else {
                            val onCatClick: (RadioBrowserCategory) -> Unit = { cat ->
                                browseSelectedValue = cat.name
                                browseSelectedCount = cat.stationCount
                                browseStationFilter = ""
                                browseOffset = 0
                                browseHasMore = false
                                loadBrowseStations(browseSubCat, cat.name, 0, false, browseStationSortAz)
                            }
                            LazyColumn(modifier = Modifier.weight(1f)) {
                                if (browseSortAz) {
                                    browseLetterGroups.forEach { (letter, entries) ->
                                        stickyHeader(key = "letter-$letter") {
                                            Text(
                                                letter,
                                                style = MaterialTheme.typography.labelLarge,
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                                    .padding(horizontal = 16.dp, vertical = 4.dp)
                                            )
                                        }
                                        items(entries, key = { it.name }) { cat ->
                                            BrowseCategoryRow(cat = cat, onClick = { onCatClick(cat) })
                                        }
                                    }
                                } else {
                                    items(browseDisplayItems, key = { it.name }) { cat ->
                                        BrowseCategoryRow(cat = cat, onClick = { onCatClick(cat) })
                                    }
                                }
                            }
                        }
                    } else {
                        // Back header + station list for selected category
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    // The category list and its filter are still in
                                    // memory, so Back shows them exactly as they were.
                                    browseStationJob?.cancel()
                                    browseIsLoadingStations = false
                                    browseStationFilter = ""
                                    browseSelectedValue = null
                                    browseStations = emptyList()
                                    browseOffset = 0
                                    browseHasMore = false
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                        ) {
                            Icon(
                                Icons.Default.ArrowBack,
                                contentDescription = "Back",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                browseSelectedValue ?: "",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        // Sort toggle for the station list — refetches, since results are paged.
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                        ) {
                            Text(
                                "Sort",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            listOf(false to "Popular", true to "A–Z").forEach { (az, label) ->
                                FilterChip(
                                    selected = browseStationSortAz == az,
                                    onClick = {
                                        if (browseStationSortAz != az) {
                                            viewModel.setBrowseStationSortAz(az)
                                            browseOffset = 0
                                            browseHasMore = false
                                            loadBrowseStations(browseSubCat, browseSelectedValue!!, 0, false, az)
                                        }
                                    },
                                    label = { Text(label) }
                                )
                            }
                        }
                        BrowseFilterField(
                            value = browseStationFilter,
                            placeholder = "Search in ${browseSelectedValue ?: ""}…",
                            onChange = {
                                browseStationFilter = it
                                loadBrowseStations(browseSubCat, browseSelectedValue!!, 0, false, browseStationSortAz, debounceMs = 350)
                            },
                            onSubmit = {
                                loadBrowseStations(browseSubCat, browseSelectedValue!!, 0, false, browseStationSortAz)
                            },
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                        )
                        if (!browseIsLoadingStations || browseStations.isNotEmpty()) {
                            val shown = browseStations.size
                            val term = browseStationFilter.trim()
                            val status = when {
                                shown == 0 && term.isNotEmpty() -> "No stations in $browseSelectedValue match “$term”."
                                shown == 0 -> "No stations found."
                                term.isNotEmpty() -> "$shown${if (browseHasMore) "+" else ""} matching “$term”"
                                browseSelectedCount > shown ->
                                    "Showing $shown of ${"%,d".format(browseSelectedCount)} — type above to narrow it down"
                                else -> "$shown station${if (shown != 1) "s" else ""}"
                            }
                            Text(
                                status,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                            )
                        }
                        HorizontalDivider()
                        if (browseIsLoadingStations && browseStations.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator()
                            }
                        } else {
                            AutoLoadMore(
                                listState = browseListState,
                                canLoad = {
                                    browseHasMore && !browseIsLoadingStations && !browseAutoLoadBlocked &&
                                        browseStations.isNotEmpty() && browseSelectedValue != null
                                },
                                loadMore = {
                                    browseSelectedValue?.let {
                                        loadBrowseStations(browseSubCat, it, browseOffset, true, browseStationSortAz)
                                    }
                                }
                            )
                            LazyColumn(
                                state = browseListState,
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                            ) {
                                items(browseStations, key = { it.id }) { station ->
                                    StationResultItem(
                                        station = station,
                                        previewStatus = preview.statusOf(station.id),
                                        inLibrary = inLibrary(station),
                                        onPreview = { preview.toggle(station.id, station.urlResolved.ifBlank { station.url }) },
                                        onTag = { searchByTag(it) },
                                        onClick = { selectStation(station) }
                                    )
                                }
                                if (browseHasMore) {
                                    item {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(8.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (browseIsLoadingStations) {
                                                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                            } else {
                                                OutlinedButton(onClick = {
                                                    loadBrowseStations(browseSubCat, browseSelectedValue!!, browseOffset, true, browseStationSortAz)
                                                }) {
                                                    Text("Load more")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ── Manual tab ────────────────────────────────────────────────────
            if (isEditing || selectedTab == TAB_MANUAL) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it; nameError = false },
                        label = { Text("Station Name") },
                        placeholder = { Text("e.g. BBC World Service") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        isError = nameError,
                        supportingText = if (nameError) ({ Text("Name is required") }) else null
                    )
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it; urlError = false },
                        label = { Text("Stream URL") },
                        placeholder = { Text("https://stream.example.com/radio") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        isError = urlError,
                        supportingText = if (urlError) ({ Text("URL is required") }) else null
                    )
                    // Icon URL field with live preview
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = iconUrl,
                            onValueChange = { iconUrl = it },
                            label = { Text("Icon URL") },
                            placeholder = { Text("https://…") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
                        )
                        if (iconUrl.isNotBlank()) {
                            var previewFailed by remember(iconUrl) { mutableStateOf(false) }
                            if (!previewFailed) {
                                AsyncImage(
                                    model = iconUrl,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(MaterialTheme.shapes.small),
                                    contentScale = ContentScale.Fit,
                                    onError = { previewFailed = true }
                                )
                            } else {
                                Icon(
                                    Icons.Outlined.Radio,
                                    contentDescription = null,
                                    modifier = Modifier.size(48.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    ExposedDropdownMenuBox(
                        expanded = showPlaylistDropdown,
                        onExpandedChange = { showPlaylistDropdown = it }
                    ) {
                        OutlinedTextField(
                            value = selectedPlaylistName,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Playlist") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(showPlaylistDropdown) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor()
                        )
                        ExposedDropdownMenu(
                            expanded = showPlaylistDropdown,
                            onDismissRequest = { showPlaylistDropdown = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("None") },
                                onClick = { selectedPlaylistId = null; showPlaylistDropdown = false }
                            )
                            playlists.forEach { playlist ->
                                DropdownMenuItem(
                                    text = { Text(playlist.name) },
                                    onClick = { selectedPlaylistId = playlist.id; showPlaylistDropdown = false }
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            nameError = name.isBlank()
                            urlError = url.isBlank()
                            if (nameError || urlError) return@Button
                            if (isEditing) {
                                viewModel.updateStation(
                                    existingStation!!.id,
                                    name.trim(),
                                    url.trim(),
                                    selectedPlaylistId,
                                    iconUrl.trim().ifBlank { null }
                                )
                            } else {
                                // Only while the URL is still the one the directory gave us.
                                val picked = pickedStation?.takeIf {
                                    url.trim() == it.urlResolved.ifBlank { it.url }
                                }
                                viewModel.addStation(
                                    name.trim(),
                                    url.trim(),
                                    selectedPlaylistId,
                                    iconUrl.trim().ifBlank { null },
                                    codec = picked?.codec,
                                    bitrate = picked?.bitrate,
                                    lossless = picked?.isLossless()
                                )
                            }
                            onDone()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isEditing) "Save Changes" else "Add Station")
                    }
                }
            }
        }
    }
}

/**
 * The Browse tab's filter box. [onChange] fires per keystroke (callers debounce),
 * [onSubmit] on the keyboard's search key and on clear, so both skip the wait.
 */
@Composable
private fun BrowseFilterField(
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        placeholder = { Text(placeholder) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = if (value.isNotEmpty()) {
            {
                IconButton(onClick = { onChange(""); onSubmit() }) {
                    Icon(Icons.Default.Close, contentDescription = "Clear filter")
                }
            }
        } else null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
private fun BrowseCategoryRow(cat: RadioBrowserCategory, onClick: () -> Unit) {
    ListItem(
        headlineContent = {
            Text(cat.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    formatCount(cat.stationCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    Icons.Default.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        modifier = Modifier.clickable(onClick = onClick)
    )
    HorizontalDivider(thickness = 0.5.dp)
}

@Composable
private fun StationResultItem(
    station: RadioBrowserStation,
    previewStatus: PreviewStatus,
    inLibrary: Boolean,
    onPreview: () -> Unit,
    onTag: (String) -> Unit,
    onClick: () -> Unit
) {
    // Saveable, keyed by station: survives the row scrolling out of the list and back.
    var expanded by rememberSaveable(station.id) { mutableStateOf(false) }
    // Not OutlinedCard(onClick): only the top row adds the station, so a tap anywhere in the
    // details panel (a tag, the website link, the text) never opens the add form.
    OutlinedCard(
        border = if (expanded) BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
        else CardDefaults.outlinedCardBorder()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(modifier = Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                var iconFailed by remember(station.id) { mutableStateOf(false) }
                if (station.favicon.isNotBlank() && !iconFailed) {
                    AsyncImage(
                        model = station.favicon,
                        contentDescription = null,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(MaterialTheme.shapes.small),
                        contentScale = ContentScale.Fit,
                        onError = { iconFailed = true }
                    )
                } else {
                    Icon(
                        Icons.Outlined.Radio,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    station.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val meta = listOf(station.country, station.tags.take(40))
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                if (meta.isNotEmpty()) {
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                // Ask AI rows only (both fields are null in Search and Browse). The model wrote the
                // "why": plain Text, never a link, and capped so one long answer cannot fill the row.
                station.aiWhy?.takeIf { it.isNotBlank() }?.let { why ->
                    Text(
                        why,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (station.aiSource == "web") {
                    Text(
                        "From the web · stream checked",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (inLibrary) {
                    Text(
                        "In library",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (station.bitrate > 0) {
                Text(
                    "${station.bitrate}k",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // Own click targets, so these never open the add form.
            IconButton(onClick = { expanded = !expanded }, modifier = Modifier.size(40.dp)) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = if (expanded) "Hide station details" else "Station details",
                    tint = if (expanded) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onPreview, modifier = Modifier.size(40.dp)) {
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
        if (expanded) StationDetails(station, onTag)
    }
}

/**
 * What the directory knows about a result, under its row. radio-browser has no description field,
 * so this is everything it does have that a listener could care about. Every value is
 * community-submitted: plain text only, and the website goes through [safeHomepage].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StationDetails(
    station: RadioBrowserStation,
    onTag: (String) -> Unit,
    // In "Station info" the dialog is the frame: no divider or side padding, which are there to
    // set the panel off from a result row.
    inDialog: Boolean = false,
    // The genre picker leaves the tags out: it has nowhere to search them.
    showTags: Boolean = true
) {
    val uriHandler = LocalUriHandler.current
    val home = remember(station.homepage) { safeHomepage(station.homepage) }
    val place = listOf(station.state.orEmpty(), station.country).filter { it.isNotBlank() }.joinToString(", ")
    val languages = station.language.split(',').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ")
    val stream = listOfNotNull(
        station.codec.takeIf { it.isNotBlank() },
        station.bitrate.takeIf { it > 0 }?.let { "$it kbps" },
        "HLS".takeIf { station.hls == 1 },
        "lossless".takeIf { station.isLossless() }
    ).joinToString(" · ")
    val popularity = listOfNotNull(
        station.votes.takeIf { it > 0 }?.let { "${formatCount(it)} votes" },
        // clickcount is the last 24 hours, not an all-time total.
        station.clickCount.takeIf { it > 0 }?.let { "${formatCount(it)} plays today" }
    ).joinToString(" · ")
    val checked = station.lastCheckTimeIso.orEmpty().take(10).let { if (it.isNotBlank()) " ($it)" else "" }
    val lastCheck = when (station.lastCheckOk) {
        1 -> "Working$checked"
        0 -> "Failed$checked"
        else -> ""
    }
    val tags = if (!showTags) emptyList()
    else station.tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(15)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (inDialog) Modifier else Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp)),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (!inDialog) HorizontalDivider(thickness = 0.5.dp)
        if (home != null) {
            val label = homepageLabel(home)
            DetailRow("Website") {
                Text(
                    "$label ↗",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable(role = Role.Button) {
                            // No browser installed, or one that refuses the link: do nothing, do not crash.
                            runCatching { uriHandler.openUri(home) }
                        }
                        .semantics { contentDescription = "Open the station website, $label" }
                )
            }
        }
        if (place.isNotEmpty()) DetailRow("Location", "${countryFlag(station.countryCode.orEmpty())} $place".trim())
        if (languages.isNotEmpty()) DetailRow("Language", languages)
        if (stream.isNotEmpty()) DetailRow("Stream", stream)
        if (popularity.isNotEmpty()) DetailRow("Popularity", popularity)
        if (lastCheck.isNotEmpty()) DetailRow("Last check", lastCheck)
        if (tags.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                tags.forEach { tag ->
                    SuggestionChip(
                        onClick = { onTag(tag) },
                        label = { Text(tag, style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.semantics { contentDescription = "Search stations tagged $tag" }
                    )
                }
            }
        }
        if (home == null && place.isEmpty() && languages.isEmpty() && stream.isEmpty() &&
            popularity.isEmpty() && lastCheck.isEmpty() && tags.isEmpty()
        ) {
            Text(
                "The directory has no further details for this station.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) = DetailRow(label) {
    Text(value, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun DetailRow(label: String, content: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(84.dp)
        )
        Box(modifier = Modifier.weight(1f)) { content() }
    }
}
