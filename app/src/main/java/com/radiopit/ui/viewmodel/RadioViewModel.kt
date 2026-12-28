package com.radiopit.ui.viewmodel

import android.app.Application
import android.content.ComponentName
import android.os.Build
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata as CastMediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.common.images.WebImage
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.radiopit.usb.DacFormat
import com.radiopit.usb.UsbDirectController
import com.radiopit.R
import com.radiopit.data.api.AiEvent
import com.radiopit.data.api.AiSearchClient
import com.radiopit.data.api.ApiClient
import com.radiopit.data.api.RadioBrowserApiClient
import com.radiopit.data.util.PlaylistResolver
import com.radiopit.data.util.isLossless
import com.radiopit.data.util.StreamProxy
import com.radiopit.data.api.WebSocketManager
import com.radiopit.data.feedback.FeedbackBackend
import com.radiopit.data.feedback.FeedbackPrompter
import com.radiopit.data.model.*
import com.radiopit.data.preferences.UserPreferences
import com.radiopit.data.remote.LocalPlayback
import com.radiopit.data.remote.LocalPlayerHooks
import com.radiopit.data.remote.RemoteController
import com.radiopit.data.repository.RadioRepository
import com.radiopit.data.taste.TASTE_AI_MAX
import com.radiopit.data.taste.TasteBackend
import com.radiopit.data.taste.TasteBuilder
import com.radiopit.data.taste.WelcomeGate
import com.radiopit.service.RadioPlayerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.math.roundToInt

/** How long a cast waits for its history ticket before starting without one. */
private const val CAST_TICKET_TIMEOUT_MS = 3_000L

/** ExoPlayer volume below which a user starting playback here gets it put back to full. */
private const val QUIET_VOLUME = 0.05f
// Same shape the server accepts (CODEC_RE in backend/src/lib/stream-info.js).
private val STREAM_CODEC_RE = Regex("^[A-Z0-9][A-Z0-9+. -]{0,11}$")

class RadioViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = UserPreferences(application)
    private val repository = RadioRepository()
    private val gson = Gson()
    private val serverUrl = application.getString(R.string.server_url)
    val serverBaseUrl: String = serverUrl
    val webBaseUrl: String = application.getString(R.string.web_url)

    private var webSocketManager: WebSocketManager? = null
    private var mediaController: MediaController? = null
    private var reorderJob: Job? = null
    private var playJob: Job? = null

    // --- State ---

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists = _playlists.asStateFlow()

    private val _stations = MutableStateFlow<List<Station>>(emptyList())
    val stations = _stations.asStateFlow()

    // The playlist last chosen, null = All. Remembered across starts, so it can be one that is not in
    // [_playlists]: an offline start has an older cached library, or none.
    private val _selectedPlaylistId = MutableStateFlow<String?>(null)

    /** The one on show: the chosen playlist if it is here, else All, so a missing one hides nothing. */
    val selectedPlaylistId: StateFlow<String?> = combine(_playlists, _selectedPlaylistId, ::shownPlaylistId)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private fun shownPlaylistId(playlists: List<Playlist>, chosen: String?): String? =
        chosen?.takeIf { id -> playlists.any { it.id == id } }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    val filteredStations: StateFlow<List<Station>> = combine(
        _stations, _playlists, _selectedPlaylistId, _searchQuery
    ) { stations, playlists, chosen, query ->
        val playlistId = shownPlaylistId(playlists, chosen)
        stations
            .filter { s -> playlistId == null || s.playlistId == playlistId }
            .filter { s -> query.isBlank() || s.name.contains(query, ignoreCase = true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _currentStation = MutableStateFlow<Station?>(null)
    val currentStation = _currentStation.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering = _isBuffering.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading = _isLoading.asStateFlow()

    private val _snackbarMessage = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val snackbarMessage = _snackbarMessage.asSharedFlow()

    private val _isAuthenticated = MutableStateFlow(false)
    val isAuthenticated = _isAuthenticated.asStateFlow()

    private val _apiKey = MutableStateFlow("")
    val apiKey = _apiKey.asStateFlow()

    private val _streamTitle = MutableStateFlow<String?>(null)
    val streamTitle = _streamTitle.asStateFlow()

    private val _streamArtworkUrl = MutableStateFlow<String?>(null)
    val streamArtworkUrl = _streamArtworkUrl.asStateFlow()

    /** Codec and bitrate of the stream now playing, from the player service. */
    val streamInfo = RadioPlayerService.streamInfo

    private var castCallback: RemoteMediaClient.Callback? = null

    // --- Remote control: this phone as the controller of a player elsewhere ---
    //
    // With no player selected every `shown*` flow below is just its local counterpart, and every
    // transport function falls through to what it always did.

    val remote = RemoteController(
        scope = viewModelScope,
        prefs = prefs,
        ownName = Build.MODEL ?: "",
        notify = { _snackbarMessage.tryEmit(it) }
    )

    /** The station the player bar and Now Playing show: the remote player's when one is selected. */
    val shownStation: StateFlow<Station?> = combine(_currentStation, remote.activeDevice, _stations) { local, device, stations ->
        if (device == null) local
        else device.state?.stationId?.let { id ->
            stations.firstOrNull { it.id == id } ?: Station(id = id, name = "A station on ${device.name}")
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val shownIsPlaying: StateFlow<Boolean> = combine(_isPlaying, remote.activeDevice) { local, device ->
        if (device == null) local else device.state?.state == "playing"
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // The player is IDLE for the 2-20 s between two reconnect attempts, which would read as "paused";
    // while the service is reconnecting this phone is "connecting" for every purpose below.
    val isReconnecting: StateFlow<Boolean> = RadioPlayerService.reconnecting

    val shownIsBuffering: StateFlow<Boolean> =
        combine(_isBuffering, RadioPlayerService.reconnecting, remote.activeDevice) { local, reconnecting, device ->
            if (device == null) local || reconnecting else device.state?.state == "connecting"
        }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** "Retry now": skip what is left of the backoff and reconnect immediately. */
    fun retryNow() {
        RadioPlayerService.requestRetryNow()
    }

    // --- Remote control: this phone as a player a browser tab can steer ---

    /** Playback failed on this phone (a stream error, or a command named a station we do not have). */
    private val _playerError = MutableStateFlow(false)

    /** The stream failed and is not being reconnected (or has not been yet): worth saying so. */
    val hasPlaybackError: StateFlow<Boolean> = _playerError.asStateFlow()

    /** ExoPlayer's own volume, 0..100. The app has no in-app volume; the hardware keys set the system one. */
    private val _playerVolume = MutableStateFlow(100)

    /** What is reported to the account. Debounced so a volume drag, or the "paused" an instant before "connecting" when a station starts, goes out as one message. */
    @OptIn(FlowPreview::class)
    private val localPlayback: Flow<LocalPlayback> = combine(
        _currentStation, _stations, _isPlaying, _isBuffering, _playerError, _playerVolume,
        RadioPlayerService.reconnecting
    ) { values ->
        val station = values[0] as Station?
        @Suppress("UNCHECKED_CAST") val library = values[1] as List<Station>
        val playing = values[2] as Boolean
        val buffering = values[3] as Boolean
        val failed = values[4] as Boolean
        val volume = values[5] as Int
        val reconnecting = values[6] as Boolean
        LocalPlayback(
            stationId = station?.id?.takeIf { id -> library.any { it.id == id } },
            state = when {
                // Before "error": a failed attempt is followed by a retry, and a controller should
                // see one steady "connecting", not error, paused and connecting in turn.
                reconnecting -> "connecting"
                failed -> "error"
                buffering -> "connecting"
                playing -> "playing"
                station != null -> "paused"
                else -> "stopped"
            },
            volume = volume
        )
    }.debounce(250)

    /** The ways another device can act on this phone's player. Every one plays locally and sends nothing. */
    private val playerHooks = object : LocalPlayerHooks {
        override fun playOrResume() {
            val controller = mediaController ?: return
            // Already trying to get the stream back: a second start would only restart the attempt.
            if (RadioPlayerService.reconnecting.value) {
                RadioPlayerService.requestRetryNow()
                return
            }
            // A player that was stopped, or hit a stream error, is IDLE with its media item still
            // set, and play() on it does nothing. Only a loaded, live player is simply resumed.
            val loaded = controller.currentMediaItem != null &&
                controller.playbackState != Player.STATE_IDLE && !_playerError.value
            if (loaded) {
                controller.play()
                return
            }
            // Nothing usable is loaded: start the current station, else the one last played, else
            // the first in the library.
            viewModelScope.launch {
                val station = _currentStation.value
                    ?: prefs.getLastStationId().let { id -> _stations.value.firstOrNull { it.id == id } }
                    ?: _stations.value.minByOrNull { it.order }
                station?.let { playStationLocal(it) }
            }
        }

        override fun pausePlayback() {
            playJob?.cancel()
            mediaController?.pause()
        }

        override fun setPlayerVolume(percent: Int) {
            mediaController?.takeIf { it.isCommandAvailable(Player.COMMAND_SET_VOLUME) }
                ?.volume = percent.coerceIn(0, 100) / 100f
        }

        override fun playSavedStation(stationId: String): Boolean {
            val station = _stations.value.firstOrNull { it.id == stationId }
            if (station == null) {
                // A stray id must not turn a healthy, playing phone into an "error" that only a
                // pause and a play would clear; it is worth reporting only when nothing is playing.
                val busy = _isPlaying.value || _isBuffering.value || RadioPlayerService.reconnecting.value
                if (!busy) _playerError.value = true
                return false
            }
            playStationLocal(station)
            return true
        }

        override fun isCasting(): Boolean = isCastSessionActive()
    }

    /**
     * Points playback at a remote player, or back at this phone (null). Moving to a player silences
     * this phone — two places playing at once is noise — but moving back never restarts it: the
     * listener may have walked away from the phone on purpose.
     */
    fun selectRemote(deviceId: String?) {
        if (deviceId != null) {
            playJob?.cancel()
            mediaController?.takeIf { it.isPlaying }?.pause()
            if (isCastSessionActive()) stopCast()
        }
        remote.select(deviceId)
    }

    /**
     * A Cast session and a remote player at once would put the station on two outputs. The Cast
     * button cannot be intercepted (the framework owns its dialog), so a session that starts anyway
     * is ended again and the user told why.
     */
    fun refuseCastWhileRemote() {
        stopCast()
        _snackbarMessage.tryEmit("Stop the remote player first")
    }

    /**
     * Whenever a remote player becomes the active one — picked just now, or re-attached after a
     * reconnect or an app start — this phone goes quiet. Without it, something started on the phone
     * while the connection was down would keep playing next to the player once it came back.
     */
    private fun silenceLocalWhileRemote() {
        viewModelScope.launch {
            remote.activeDevice
                .map { it?.deviceId }
                .distinctUntilChanged()
                .filterNotNull()
                .collect {
                    playJob?.cancel()
                    mediaController?.takeIf { c -> c.isPlaying }?.pause()
                }
        }
    }

    private fun isCastSessionActive(): Boolean = try {
        CastContext.getSharedInstance(getApplication()).sessionManager.currentCastSession != null
    } catch (_: Exception) {
        false
    }

    /** Only stations in the library can be played remotely: the player looks them up by id. */
    private fun playOnRemote(station: Station, device: RemoteDevice) {
        if (_stations.value.none { it.id == station.id }) {
            _snackbarMessage.tryEmit("Add \"${station.name}\" to your stations to play it on ${device.name}")
            return
        }
        remote.setStation(station.id)
    }

    // --- First-run genre picker ---
    //
    // Shown once, right after this app creates a brand-new account (see WelcomeGate). The rules
    // live in data/taste; this is only its way into the library and the player.

    private val welcomeGate = WelcomeGate()

    private val tasteBackend = object : TasteBackend {
        override suspend fun isAiAvailable(): Boolean =
            AiSearchClient.isEnabled(ApiClient.getBaseUrl()) == true

        override fun askAi(query: String): Flow<AiEvent> =
            // web = false: this step stays in the catalogue, which costs a fraction.
            AiSearchClient.ask(ApiClient.getBaseUrl(), _apiKey.value, query, web = false, max = TASTE_AI_MAX)

        override suspend fun searchDirectory(params: Map<String, String>): List<RadioBrowserStation> {
            val response = RadioBrowserApiClient.service.searchStations(params)
            if (!response.isSuccessful) error("Server error: ${response.code()}")
            return response.body().orEmpty()
        }

        override fun libraryUrls(): Set<String> = _stations.value.mapTo(mutableSetOf()) { it.url }

        override fun playlistId(name: String): String? =
            _playlists.value.firstOrNull { it.name == name }?.id

        override suspend fun createPlaylist(name: String): String? =
            repository.createPlaylist(CreatePlaylistRequest(name)).getOrNull()?.also { playlist ->
                if (_playlists.value.none { it.id == playlist.id }) {
                    _playlists.value = (_playlists.value + playlist).sortedBy { it.order }
                }
            }?.id

        override suspend fun createStation(request: CreateStationRequest): Station? =
            repository.createStation(request).getOrNull()?.also { station ->
                if (_stations.value.none { it.id == station.id }) {
                    _stations.value = (_stations.value + station).sortedBy { it.order }
                }
            }

        override suspend fun deletePlaylistIfEmpty(id: String) {
            // A station whose answer was lost may still have arrived over the socket.
            if (_stations.value.any { it.playlistId == id }) return
            repository.deletePlaylist(id).onSuccess {
                _playlists.value = _playlists.value.filter { it.id != id }
            }
        }

        override fun play(station: Station) {
            // Unsaved stations all have a blank id, so playStationLocal would take a second one
            // (a retry) for "already playing" and keep the first.
            _currentStation.value?.let { if (it.id.isBlank() && it.url != station.url) _currentStation.value = null }
            if (isCastSessionActive()) castStation(station) else playStation(station)
        }

        override fun adopt(saved: Station) {
            val current = _currentStation.value ?: return
            if (current.id.isNotBlank() || current.url != saved.url) return
            _currentStation.value = saved
            val starting = playJob
            viewModelScope.launch {
                // The start in flight stores the unsaved station as "last played"; write after it.
                starting?.join()
                if (_currentStation.value?.id == saved.id) prefs.setLastStation(saved.id, saved.name, saved.url)
            }
        }

        override fun libraryChanged() {
            noteLibraryChange()
            viewModelScope.launch { saveCache() }
        }
    }

    val taste = TasteBuilder(viewModelScope, tasteBackend)

    // --- Feedback --- (when to ask is in data/feedback, whom to ask is the server's decision)

    val feedback = FeedbackPrompter(viewModelScope, object : FeedbackBackend {
        override suspend fun prompt() = repository.getFeedbackPrompt()
        override suspend fun answer(answer: String) = repository.answerFeedbackPrompt(answer)
        override suspend fun send(text: String, email: String, via: String) = repository.sendFeedback(text, email, via)
    })

    fun sendFeedback(text: String, email: String) = feedback.send(text, email) {
        _snackbarMessage.tryEmit("Thank you! I read every message.")
    }

    // --- Sleep timer ---
    private var sleepTimerJob: Job? = null
    private val _sleepTimerRemainingMs = MutableStateFlow<Long?>(null) // null = inactive
    val sleepTimerRemainingMs = _sleepTimerRemainingMs.asStateFlow()

    // --- Song history (server-backed, account-scoped) ---
    private val _history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val history = _history.asStateFlow()
    private val _isHistoryLoading = MutableStateFlow(false)
    val isHistoryLoading = _isHistoryLoading.asStateFlow()
    private val _saveHistory = MutableStateFlow(true)
    val saveHistory = _saveHistory.asStateFlow()

    /** At most one title's history row can be "awaiting art" at a time — mirrors the web player's
     *  local `pending = { id, artUrl }` object per title. Not a StateFlow: nothing renders it. */
    private data class PendingHistoryEntry(val title: String, var id: String? = null, var artUrl: String? = null)
    private var pendingHistoryEntry: PendingHistoryEntry? = null

    // --- Visualizer (local pref) + audio session passthrough ---
    val vizMode: StateFlow<String> = prefs.vizModeFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "bars")
    val audioSessionId: StateFlow<Int> = RadioPlayerService.audioSessionId
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    // --- Streaming (local pref) ---
    val proxyStreams: StateFlow<Boolean> = prefs.proxyStreamsFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Takes effect on the next station start; the current stream keeps its existing connection. */
    fun setProxyStreams(enabled: Boolean) {
        viewModelScope.launch { prefs.setProxyStreams(enabled) }
    }

    /** Format being sent to the DAC while audio goes straight to it, else null. */
    val usbDirectFormat: StateFlow<DacFormat?> = UsbDirectController.state
        .map { it.activeFormat }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val usbDirect: StateFlow<Boolean> = prefs.usbDirectFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** The app (RadioApplication) watches the pref and applies it, so this only persists the choice. */
    fun setUsbDirect(enabled: Boolean) {
        viewModelScope.launch { prefs.setUsbDirect(enabled) }
    }

    fun setVizMode(mode: String) {
        viewModelScope.launch { prefs.setVizMode(mode) }
    }

    // --- Browse directory (local pref) ---
    val browseSortAz: StateFlow<Boolean> = prefs.browseSortAzFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val browseStationSortAz: StateFlow<Boolean> = prefs.browseStationSortAzFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setBrowseStationSortAz(az: Boolean) {
        viewModelScope.launch { prefs.setBrowseStationSortAz(az) }
    }

    fun setBrowseSortAz(az: Boolean) {
        viewModelScope.launch { prefs.setBrowseSortAz(az) }
    }

    // --- Unified search: Radio Browser directory results ---
    private val _browserResults = MutableStateFlow<List<RadioBrowserStation>>(emptyList())
    val browserResults = _browserResults.asStateFlow()
    private val _isSearchingBrowser = MutableStateFlow(false)
    val isSearchingBrowser = _isSearchingBrowser.asStateFlow()
    private var browserSearchJob: Job? = null

    val showAddTip: StateFlow<Boolean> = prefs.hasSeenAddTipFlow()
        .map { !it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun dismissAddTip() {
        viewModelScope.launch { prefs.markAddTipSeen() }
    }

    // --- Key reminder ---
    //
    // "Start listening" creates an account without showing its key, so until the user
    // copies it somewhere the key exists only on this device. They are asked once there
    // is something worth keeping — a station or playlist of their own — not before
    // they have heard a note. "Not now" hides the banner until this ViewModel is
    // cleared — backing out of the app and opening it again brings it back, which is
    // the Android equivalent of the web app's per-tab snooze.

    /** Eager, not WhileSubscribed: logout reads .value to decide whether to warn. */
    val isKeyPending: StateFlow<Boolean> = prefs.keyPendingFlow()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _keyReminderSnoozed = MutableStateFlow(false)

    val showKeyReminder: StateFlow<Boolean> =
        combine(prefs.keyPendingFlow(), prefs.keyNudgeFlow(), _keyReminderSnoozed) { pending, nudge, snoozed ->
            pending && nudge && !snoozed
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun snoozeKeyReminder() { _keyReminderSnoozed.value = true }

    fun markKeySaved() {
        viewModelScope.launch { prefs.clearKeyReminder() }
    }

    private fun noteLibraryChange() {
        viewModelScope.launch { prefs.markKeyNudgeIfPending() }
    }

    // Relay ICY metadata from the player service (MediaController doesn't forward it)
    private fun collectStreamTitle() {
        viewModelScope.launch {
            RadioPlayerService.streamTitle.collect { rawTitle ->
                val stationName = _currentStation.value?.name
                val title = rawTitle?.takeIf { it != stationName }
                _streamTitle.value = title
                if (title != null) recordHistoryEntry(title)
            }
        }
        viewModelScope.launch {
            RadioPlayerService.streamArtworkUrl.collect { url ->
                _streamArtworkUrl.value = url
                val pending = pendingHistoryEntry
                if (url != null && pending != null) {
                    pending.artUrl = url
                    attachPendingArtIfReady(pending)
                }
            }
        }
    }

    // --- Song history ---

    fun loadHistory() {
        viewModelScope.launch {
            _isHistoryLoading.value = true
            repository.getHistory()
                .onSuccess { _history.value = it }
                .onFailure { _snackbarMessage.tryEmit("Failed to load history") }
            _isHistoryLoading.value = false
        }
    }

    fun clearHistory() {
        viewModelScope.launch {
            repository.clearHistory()
                .onSuccess { _history.value = emptyList() }
                .onFailure { _snackbarMessage.tryEmit("Failed to clear history") }
        }
    }

    /** Optimistic, matching the web player's `saveSaveHistory` — failure is silent/best-effort. */
    fun setSaveHistory(enabled: Boolean) {
        _saveHistory.value = enabled
        viewModelScope.launch { repository.updateSaveHistory(enabled) }
    }

    private fun recordHistoryEntry(title: String) {
        if (!_saveHistory.value) return
        val station = _currentStation.value ?: return
        val pending = PendingHistoryEntry(title)
        pendingHistoryEntry = pending
        viewModelScope.launch {
            repository.createHistoryEntry(
                CreateHistoryEntryRequest(
                    stationId = station.id.takeIf { it.isNotBlank() },
                    stationName = station.name,
                    stationUrl = station.url,
                    title = title,
                    source = "android"
                )
            ).onSuccess { entry ->
                if (pendingHistoryEntry === pending) {
                    pending.id = entry.id
                    attachPendingArtIfReady(pending)
                }
            }
            // onFailure swallowed: a missed history row isn't worth surfacing to the user.
        }
    }

    private fun attachPendingArtIfReady(pending: PendingHistoryEntry) {
        val id = pending.id ?: return
        val art = pending.artUrl ?: return
        viewModelScope.launch { repository.updateHistoryArt(id, art) } // best-effort
        if (pendingHistoryEntry === pending) pendingHistoryEntry = null
    }

    // --- Player listener ---

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            if (isPlaying) {
                _playerError.value = false
                errorSnackbarShown = false // recovered: the next outage may speak up again
            }
        }
        override fun onVolumeChanged(volume: Float) {
            _playerVolume.value = (volume * 100).roundToInt().coerceIn(0, 100)
        }
        override fun onPlaybackStateChanged(state: Int) {
            _isBuffering.value = state == Player.STATE_BUFFERING
        }
        override fun onPlayerError(error: PlaybackException) {
            _isBuffering.value = false
            _playerError.value = true
            val message = when (val cause = error.cause) {
                is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException ->
                    "Stream unavailable (HTTP ${cause.responseCode})"
                is java.net.UnknownHostException -> "Cannot reach server: ${cause.message}"
                is java.net.SocketTimeoutException -> "Connection timed out"
                else -> "Playback error: ${error.message}"
            }
            // The service retries on its own and every failed attempt lands here, so only the first
            // error of an outage is worth a message; "Reconnecting…" in the player says the rest.
            if (!errorSnackbarShown) {
                errorSnackbarShown = true
                _snackbarMessage.tryEmit(message)
            }
        }
    }

    // True once this outage has already shown its error message.
    private var errorSnackbarShown = false

    // --- Init ---

    init {
        // The station directory lives on the same host as the rest of the API
        // (see RadioBrowserApiClient), so it follows server_url rather than
        // carrying a second hardcoded host. Set outside the coroutine: the Add
        // Station screen reads the service directly and may open before any
        // stored key has been loaded.
        RadioBrowserApiClient.configure(serverUrl)
        reportMeasuredStreamInfo()

        viewModelScope.launch {
            val storedKey = prefs.getApiKey()
            val userId = prefs.getUserId()
            if (storedKey.isNotEmpty()) {
                _apiKey.value = storedKey
                ApiClient.configure(serverUrl, storedKey)
                _isAuthenticated.value = true
                // Before any station is shown, so the list does not start on All and then jump.
                _selectedPlaylistId.value = prefs.getSelectedPlaylistId()
                loadCache() // show last-known stations immediately, even offline
                loadDataSuspend()
                if (userId.isNotEmpty()) connectWebSocket(serverUrl, userId)
                restoreLastStation()
            }
        }
        initializeMediaController()
        collectStreamTitle()
        silenceLocalWhileRemote()
        remote.attachPlayer(playerHooks, localPlayback)
    }

    private fun initializeMediaController() {
        val sessionToken = SessionToken(
            getApplication(),
            ComponentName(getApplication(), RadioPlayerService::class.java)
        )
        val future = MediaController.Builder(getApplication(), sessionToken).buildAsync()
        future.addListener({
            runCatching {
                mediaController = future.get()
                mediaController?.addListener(playerListener)
                mediaController?.let { _playerVolume.value = (it.volume * 100).roundToInt().coerceIn(0, 100) }
            }
        }, ContextCompat.getMainExecutor(getApplication()))
    }

    private suspend fun restoreLastStation() {
        val id = prefs.getLastStationId()
        val name = prefs.getLastStationName()
        val url = prefs.getLastStationUrl()
        if (id.isNotEmpty() && url.isNotEmpty()) {
            _currentStation.value = Station(id = id, name = name, url = url)
        }
    }

    // --- Data loading ---

    fun loadData() {
        viewModelScope.launch { loadDataSuspend() }
    }

    private suspend fun loadDataSuspend() {
        _isLoading.value = true
        var playlistsOk = false
        var stationsOk = false
        try {
            repository.getPlaylists()
                .onSuccess { playlists ->
                    _playlists.value = playlists
                    playlistsOk = true
                    // Deleted on another device meanwhile. Only the server's list can say so: a
                    // failed load keeps the choice.
                    val chosen = _selectedPlaylistId.value
                    if (chosen != null && shownPlaylistId(playlists, chosen) == null) selectPlaylist(null)
                }
                .onFailure { if (_playlists.value.isEmpty()) _snackbarMessage.tryEmit("Failed to load playlists") }

            repository.getStations()
                .onSuccess { _stations.value = it; stationsOk = true }
                .onFailure { if (_stations.value.isEmpty()) _snackbarMessage.tryEmit("Failed to load stations") }

            // Silent on failure — leaves _saveHistory at its current value (true by default)
            // rather than failing closed, since flipping this off on a flaky launch-time network
            // call would be a more surprising regression than leaving it as-is.
            repository.getUserSettings().onSuccess { _saveHistory.value = it.saveHistory }
        } finally {
            _isLoading.value = false
        }
        if (playlistsOk && stationsOk) saveCache()
    }

    // --- Offline cache ---

    private suspend fun loadCache() {
        runCatching {
            val stationsJson = prefs.getCachedStations()
            val playlistsJson = prefs.getCachedPlaylists()
            if (playlistsJson.isNotEmpty() && _playlists.value.isEmpty()) {
                val type = object : TypeToken<List<Playlist>>() {}.type
                gson.fromJson<List<Playlist>>(playlistsJson, type)?.let { _playlists.value = it }
            }
            if (stationsJson.isNotEmpty() && _stations.value.isEmpty()) {
                val type = object : TypeToken<List<Station>>() {}.type
                gson.fromJson<List<Station>>(stationsJson, type)?.let { _stations.value = it }
            }
        }
    }

    private suspend fun saveCache() {
        runCatching {
            prefs.setCache(gson.toJson(_stations.value), gson.toJson(_playlists.value))
        }
    }

    // --- Playback ---

    fun playStation(station: Station) {
        remote.active()?.let { device ->
            playOnRemote(station, device)
            return
        }
        restoreLocalVolume()
        playStationLocal(station)
    }

    /**
     * Gets this phone out of a silence a controller may have put it in. The app has no volume
     * control of its own (the hardware keys set the system stream volume), so a remote `SET_VOLUME 0`
     * would otherwise leave it mute with nothing here to undo it. A user starting playback here
     * brings it back to full only when it is practically inaudible (below [QUIET_VOLUME]): a 20 %
     * set by a controller is a choice, and survives a tap on the next station. Logout resets it
     * whatever it is ([force]). Never called for a command that arrived over the socket.
     */
    private fun restoreLocalVolume(force: Boolean = false) {
        mediaController
            ?.takeIf { it.isCommandAvailable(Player.COMMAND_SET_VOLUME) }
            ?.takeIf { if (force) it.volume != 1f else it.volume < QUIET_VOLUME }
            ?.volume = 1f
    }

    /** Starts [station] on this phone. Also what a command from another device ends up calling. */
    private fun playStationLocal(station: Station) {
        // Re-tapping the station that's already playing would needlessly tear down a healthy stream.
        if (_currentStation.value?.id == station.id && mediaController?.isPlaying == true) return
        // A rapid second tap / station switch must not leave two resolve+prepare cycles racing:
        // overlapping prepares open two connections to the same stream, which stalls buffering and
        // leaves the "Connecting…" spinner stuck. Cancel any in-flight play before starting a new one.
        playJob?.cancel()
        _playerError.value = false
        // A new station (also one a controller asked for) starts a new outage story: if it is
        // broken, that should be reported even though the last station's failure already was.
        errorSnackbarShown = false
        _currentStation.value = station
        _streamTitle.value = null
        _streamArtworkUrl.value = null
        // A pending entry from the station just left behind must not catch the new station's
        // first (possibly in-band, same-tick) artwork update.
        pendingHistoryEntry = null
        playJob = viewModelScope.launch {
            val resolvedUrl = try {
                PlaylistResolver.resolve(station.url)
            } catch (e: Exception) {
                station.url
            }
            val streamUrl = StreamProxy.maybeWrap(prefs.getProxyStreams(), webBaseUrl, resolvedUrl)
            val mediaItem = MediaItem.Builder()
                .setUri(streamUrl)
                .setMimeType(StreamProxy.mimeTypeFor(webBaseUrl, streamUrl))
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(station.name)
                        .setArtist("Radio Player")
                        .apply {
                            station.iconUrl?.takeIf { it.isNotBlank() }?.let { setArtworkUri(Uri.parse(it)) }
                        }
                        .build()
                )
                .build()
            mediaController?.apply {
                setMediaItem(mediaItem)
                prepare()
                play()
            }
            prefs.setLastStation(station.id, station.name, station.url)
        }
    }

    /**
     * Station stepping for the Now Playing screen. Live radio has nothing to seek or skip within a
     * stream, so "previous/next" means the neighbouring station — and it steps through
     * `filteredStations`, the same list the home screen is showing, so the order matches what the
     * user last arranged or filtered to rather than some hidden second ordering.
     *
     * Wraps around, and falls back to the first station when the current one is not in the list
     * (it was filtered out, or playback was restored from a previous session before the list
     * loaded), so the button never does nothing.
     */
    fun playAdjacentStation(offset: Int) {
        val list = filteredStations.value
        if (list.isEmpty()) return
        // With a remote player selected, "current" is whatever that player reports.
        val device = remote.active()
        val currentId = if (device != null) device.state?.stationId else _currentStation.value?.id
        val index = list.indexOfFirst { it.id == currentId }
        val next = if (index < 0) list.first()
                   else list[((index + offset) % list.size + list.size) % list.size]
        // playStation() no-ops when handed the station already playing, which a single-station
        // list would do on every press; stopping short here keeps that intent explicit.
        if (next.id == currentId) return
        playStation(next)
    }

    fun togglePlayPause() {
        remote.active()?.let { device ->
            if (device.state?.state == "playing") remote.pause() else remote.play()
            return
        }
        val controller = mediaController ?: return
        if (controller.isPlaying) {
            controller.pause()
            return
        }
        restoreLocalVolume()
        // Nothing loaded yet (fresh process with a restored station) — start it.
        if (controller.currentMediaItem == null) {
            _currentStation.value?.let { playStation(it) }
            return
        }
        controller.play()
    }

    /**
     * Search-result preview support (see StationPreview). A preview has to sound like the real
     * thing, so the URL goes through the same playlist resolving and "Proxy streams" wrapping as
     * [playStation] — but it never touches [_currentStation], the notification or the metadata
     * polling, because the station is not in the library yet.
     */
    suspend fun previewMediaItem(url: String): MediaItem {
        val resolvedUrl = try {
            PlaylistResolver.resolve(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            url
        }
        val streamUrl = StreamProxy.maybeWrap(prefs.getProxyStreams(), webBaseUrl, resolvedUrl)
        return MediaItem.Builder()
            .setUri(streamUrl)
            .setMimeType(StreamProxy.mimeTypeFor(webBaseUrl, streamUrl))
            .build()
    }

    /** Two streams at once is noise, so a preview pauses the real player (it is not stopped). */
    fun pauseForPreview() {
        mediaController?.takeIf { it.isPlaying }?.pause()
    }

    fun stopPlayback() {
        // A remote player has no "stop" command; pausing is the closest it understands.
        if (remote.active() != null) {
            remote.pause()
            return
        }
        playJob?.cancel()
        _playerError.value = false
        errorSnackbarShown = false // a failure after this Stop is a new outage and should be reported
        mediaController?.stop()
        _currentStation.value = null
    }

    // --- Sleep timer ---

    fun startSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        val totalMs = minutes * 60_000L
        _sleepTimerRemainingMs.value = totalMs
        sleepTimerJob = viewModelScope.launch {
            var remaining = totalMs
            while (remaining > 0) {
                delay(1000)
                remaining -= 1000
                _sleepTimerRemainingMs.value = remaining.coerceAtLeast(0)
            }
            stopPlayback()
            _sleepTimerRemainingMs.value = null
            _snackbarMessage.tryEmit("Sleep timer ended — playback stopped")
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _sleepTimerRemainingMs.value = null
    }

    fun castStation(station: Station) {
        if (remote.active() != null) {
            refuseCastWhileRemote()
            return
        }
        viewModelScope.launch {
            try {
                val castContext = CastContext.getSharedInstance(getApplication())
                val remoteMediaClient = castContext.sessionManager.currentCastSession?.remoteMediaClient
                    ?: run {
                        _snackbarMessage.tryEmit("No active Cast session")
                        return@launch
                    }

                // Listen for ICY metadata / artwork updates from the Cast receiver
                castCallback?.let { remoteMediaClient.unregisterCallback(it) }
                val callback = object : RemoteMediaClient.Callback() {
                    private fun syncMetadata() {
                        val status = remoteMediaClient.mediaStatus
                        if (status?.playerState == com.google.android.gms.cast.MediaStatus.PLAYER_STATE_IDLE &&
                            status.idleReason == com.google.android.gms.cast.MediaStatus.IDLE_REASON_ERROR) {
                            viewModelScope.launch {
                                _snackbarMessage.tryEmit("Cast: stream could not be loaded on TV")
                            }
                            return
                        }
                        val meta = status?.mediaInfo?.metadata ?: return
                        val subtitle = meta.getString(CastMediaMetadata.KEY_SUBTITLE)
                        _streamTitle.value = subtitle?.takeIf { it.isNotBlank() && it != station.name }
                        val imageUrl = meta.images.firstOrNull()?.url?.toString()
                        if (!imageUrl.isNullOrBlank()) _streamArtworkUrl.value = imageUrl
                    }
                    override fun onMetadataUpdated() = syncMetadata()
                    override fun onStatusUpdated() = syncMetadata()
                }
                remoteMediaClient.registerCallback(callback)
                castCallback = callback

                val resolved = withContext(Dispatchers.IO) {
                    PlaylistResolver.resolveStream(station.url)
                }
                android.util.Log.d("CastStation", "Resolved: url=${resolved.url} mimeType=${resolved.mimeType}")

                // HLS streams need CORS headers that the Cast receiver's origin (gstatic.com) may
                // not have from the upstream server.
                //
                // fMP4/CMAF HLS: the Default Media Receiver's hls.js stalls on audio-only CMAF,
                // so convert to a progressive audio/mp4 stream via /fmp4-stream.
                //
                // Regular HLS (TS / raw AAC segments): pass the ORIGINAL station URL (master
                // playlist) to /hls-proxy rather than the resolved media-playlist URL.  Some
                // servers (e.g. Wowza) embed a dynamic session token in the chunklist filename
                // (e.g. chunklist_w1603651550.m3u8); resolving to that specific URL and handing
                // it to the Cast receiver means it polls a URL that may expire if the stream
                // restarts.  Passing the master lets hls.js re-resolve the current chunklist on
                // every manifest refresh.
                val castUrl: String
                val castMimeType: String
                if (resolved.mimeType == "application/x-mpegURL") {
                    if (resolved.isCmaf) {
                        // CMAF: use the resolved media playlist URL (master already followed)
                        val encoded = java.net.URLEncoder.encode(resolved.url, "UTF-8")
                        castUrl = "$webBaseUrl/fmp4-stream?url=$encoded"
                        castMimeType = "audio/mp4"
                    } else if (resolved.isRawAac) {
                        // Raw ADTS AAC segments (.aac): bypass hls.js the same way as fMP4 —
                        // concatenate segments into a continuous audio/aac stream.
                        val hlsUrl = if (station.url.substringBefore('?')
                                .endsWith(".m3u8", ignoreCase = true)) station.url
                            else resolved.url
                        val encoded = java.net.URLEncoder.encode(hlsUrl, "UTF-8")
                        castUrl = "$webBaseUrl/aac-stream?url=$encoded"
                        castMimeType = "audio/aac"
                    } else {
                        // TS-based HLS: pass master playlist URL to hls-proxy so hls.js handles
                        // variant selection and dynamic URL tokens (e.g. Wowza w-token).
                        val hlsUrl = if (station.url.substringBefore('?')
                                .endsWith(".m3u8", ignoreCase = true)) station.url
                            else resolved.url
                        val encoded = java.net.URLEncoder.encode(hlsUrl, "UTF-8")
                        castUrl = "$webBaseUrl/hls-proxy?url=$encoded"
                        castMimeType = "application/x-mpegURL"
                    }
                } else {
                    // Plain streams follow the same "proxy streams" setting as local playback, so
                    // a station that only plays through the proxy also plays on the TV. The MIME
                    // type is the origin's: the proxy relays the stream's own Content-Type.
                    // An HLS-looking URL that still ended up here (a .pls that redirected twice)
                    // is left alone: wrapping it would pick /hls-proxy under an audio/mpeg type.
                    castUrl = if (StreamProxy.isHls(resolved.url)) resolved.url
                        else StreamProxy.maybeWrap(prefs.getProxyStreams(), webBaseUrl, resolved.url)
                    castMimeType = resolved.mimeType
                }
                android.util.Log.d("CastStation", "Cast URL: $castUrl ($castMimeType, cmaf=${resolved.isCmaf})")

                val castMeta = CastMediaMetadata(CastMediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                    putString(CastMediaMetadata.KEY_TITLE, station.name)
                    putString(CastMediaMetadata.KEY_SUBTITLE, "Live Radio")
                    station.iconUrl?.takeIf { it.isNotBlank() }?.let {
                        addImage(WebImage(Uri.parse(it), 512, 512))
                    }
                }
                val mediaInfo = MediaInfo.Builder(station.id)
                    .setContentUrl(castUrl)
                    .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
                    .setContentType(castMimeType)
                    .setMetadata(castMeta)
                    .build()
                // On the load request, not on MediaInfo: media info is echoed to every sender that
                // joins the session, the request's customData is not.
                val history = castHistoryFor(station)
                remoteMediaClient.load(
                    MediaLoadRequestData.Builder()
                        .setMediaInfo(mediaInfo)
                        .setAutoplay(true)
                        .apply { if (history != null) setCustomData(JSONObject().put("history", history)) }
                        .build()
                )
                mediaController?.pause()
                _currentStation.value = station
                _streamTitle.value = null
                _streamArtworkUrl.value = null
            } catch (e: Exception) {
                _snackbarMessage.tryEmit("Cast failed: ${e.message}")
            }
        }
    }

    /**
     * The `history` block the Cast receiver reads from the LOAD request (see cast-receiver.html), or
     * null when history saving is off or no ticket could be had — the cast still starts either way.
     *
     * A fresh ticket per cast, so the TV always gets the full day; a reused one could have an hour
     * left. The phone itself never records history from a cast (titles arrive through the
     * RemoteMediaClient callback, not RadioPlayerService), so there is no second writer to silence.
     */
    private suspend fun castHistoryFor(station: Station): JSONObject? {
        if (!_saveHistory.value) return null
        // Bounded: OkHttp's defaults would let a bad network hold the cast up for ~20s.
        val ticket = withTimeoutOrNull(CAST_TICKET_TIMEOUT_MS) { repository.createCastTicket() }
            ?.getOrNull()?.ticket?.takeIf { it.isNotBlank() }
            ?: return null
        return JSONObject()
            .put("ticket", ticket)
            .put("stationId", station.id.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
            .put("stationName", station.name)
            .put("stationUrl", station.url)
    }

    fun stopCast() {
        try {
            val castContext = CastContext.getSharedInstance(getApplication())
            castCallback?.let {
                castContext.sessionManager.currentCastSession?.remoteMediaClient?.unregisterCallback(it)
            }
            castCallback = null
            castContext.sessionManager.endCurrentSession(true)
        } catch (_: Exception) {}
        _streamTitle.value = null
        _streamArtworkUrl.value = null
    }

    // --- Filter ---

    /** Null is All. Remembered on this device, so the next start opens on it. */
    fun selectPlaylist(playlistId: String?) {
        _selectedPlaylistId.value = playlistId
        viewModelScope.launch { prefs.setSelectedPlaylistId(playlistId) }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        browserSearchJob?.cancel()
        val q = query.trim()
        if (q.length < 2) {
            _browserResults.value = emptyList()
            _isSearchingBrowser.value = false
            return
        }
        browserSearchJob = viewModelScope.launch {
            delay(450) // debounce keystrokes before hitting the directory API
            _isSearchingBrowser.value = true
            runCatching {
                val resp = RadioBrowserApiClient.service.searchStations(
                    mapOf(
                        "name" to q,
                        "limit" to "30",
                        "order" to "votes",
                        "reverse" to "true",
                        "hidebroken" to "true"
                    )
                )
                if (resp.isSuccessful) resp.body().orEmpty() else emptyList()
            }.onSuccess { _browserResults.value = it }
                .onFailure { _browserResults.value = emptyList() }
            _isSearchingBrowser.value = false
        }
    }

    /**
     * Teaches the server what the playing stream really is, so every device's tile shows the
     * measured codec and bitrate instead of the catalogue's claim. Only a library station of this
     * account is reported, and only when the measurement differs from what is stored: most
     * connects end in no request at all. The server compares again and answers with the station
     * (and broadcasts STATION_UPDATED) only if it changed something.
     */
    private fun reportMeasuredStreamInfo() {
        viewModelScope.launch {
            // Collect the stream info alone and read the station when it arrives: the info is
            // cleared only after the player switches, so pairing the two flows would briefly
            // hand the previous stream's codec to the new station.
            streamInfo.collect { info ->
                val current = _currentStation.value
                if (info == null || current == null || isCastSessionActive()) return@collect
                // Re-read from the library: _currentStation is a snapshot from when playback began.
                val station = _stations.value.firstOrNull { it.id == current.id } ?: return@collect
                // Mirror the server's sanitising, or a codec it rejects would be re-sent on every track change.
                val codec = info.codec.trim().uppercase()
                if (!STREAM_CODEC_RE.matches(codec)) return@collect
                // An unknown bitrate must not erase one the catalogue knew for the same codec.
                val knownBitrate = if (station.codec.equals(codec, ignoreCase = true)) station.bitrate else null
                val bitrate = if (info.lossless) null else info.bitrateKbps ?: knownBitrate
                val same = station.streamInfoSource == "stream" &&
                    station.codec.equals(codec, ignoreCase = true) &&
                    station.bitrate == bitrate && station.lossless == info.lossless
                if (same) return@collect
                repository.updateStreamInfo(station.id, StreamInfoRequest(codec, bitrate, info.lossless))
                    .onSuccess { updated ->
                        _stations.value = _stations.value.map { if (it.id == updated.id) updated else it }
                    }
            }
        }
    }

    /** Add a Radio Browser directory result as a user station. */
    fun addStationFromBrowser(result: RadioBrowserStation, playlistId: String?) {
        val url = result.urlResolved.ifBlank { result.url }
        if (url.isBlank()) {
            _snackbarMessage.tryEmit("That station has no stream URL")
            return
        }
        addStation(
            result.name, url, playlistId, result.favicon.ifBlank { null },
            codec = result.codec, bitrate = result.bitrate, lossless = result.isLossless()
        )
        _snackbarMessage.tryEmit("Added \"${result.name}\"")
    }

    // --- Station CRUD ---

    fun addStation(
        name: String, url: String, playlistId: String?, iconUrl: String? = null,
        codec: String? = null, bitrate: Int? = null, lossless: Boolean? = null
    ) {
        viewModelScope.launch {
            // Radio Browser reports 0 when it doesn't know; "0 kbps" must not be stored.
            val request = CreateStationRequest(
                name, url, playlistId, iconUrl?.takeIf { it.isNotBlank() },
                codec = codec?.trim()?.takeIf { it.isNotEmpty() },
                bitrate = bitrate?.takeIf { it > 0 },
                lossless = lossless
            )
            repository.createStation(request)
                .onSuccess { station ->
                    if (_stations.value.none { it.id == station.id }) {
                        _stations.value = (_stations.value + station).sortedBy { it.order }
                    }
                    noteLibraryChange()
                }
                .onFailure { _snackbarMessage.tryEmit("Failed to add station: ${it.message}") }
        }
    }

    fun updateStation(id: String, name: String, url: String, playlistId: String?, iconUrl: String? = null) {
        viewModelScope.launch {
            repository.updateStation(id, CreateStationRequest(name, url, playlistId, iconUrl?.takeIf { it.isNotBlank() }))
                .onSuccess { updated ->
                    _stations.value = _stations.value.map { if (it.id == id) updated else it }
                }
                .onFailure { _snackbarMessage.tryEmit("Failed to update station: ${it.message}") }
        }
    }

    fun deleteStation(id: String) {
        viewModelScope.launch {
            repository.deleteStation(id)
                .onSuccess {
                    _stations.value = _stations.value.filter { it.id != id }
                    if (_currentStation.value?.id == id) stopPlayback()
                }
                .onFailure { _snackbarMessage.tryEmit("Failed to delete station: ${it.message}") }
        }
    }

    /**
     * [from]/[to] are indices into [filteredStations], which may be a playlist- or search-filtered
     * subset. The move is applied to the visible subset and then written back into the slots that
     * subset occupies in the full list, so stations hidden by the current filter keep their place.
     * `order` is renumbered across the *whole* list — renumbering only the subset would make its
     * values collide with the hidden stations' and the server's `sort('order')` would scramble them.
     */
    fun reorderStations(from: Int, to: Int) {
        val filtered = filteredStations.value.toMutableList()
        if (from == to || from !in filtered.indices || to !in filtered.indices) return

        val all = _stations.value.toMutableList()
        // Slots in the full list that the visible subset occupies, in list order.
        val visibleIds = filtered.mapTo(mutableSetOf()) { it.id }
        val slots = all.indices.filter { all[it].id in visibleIds }
        if (slots.size != filtered.size) return

        filtered.add(to, filtered.removeAt(from))
        slots.forEachIndexed { i, slot -> all[slot] = filtered[i] }

        val reordered = all.mapIndexed { i, s -> s.copy(order = i) }
        _stations.value = reordered

        reorderJob?.cancel()
        reorderJob = viewModelScope.launch {
            delay(500)
            repository.reorderStations(ReorderRequest(reordered.map { ReorderItem(it.id, it.order) }))
                .onFailure { _snackbarMessage.tryEmit("Failed to save order: ${it.message}") }
        }
    }

    // --- Playlist CRUD ---

    fun addPlaylist(name: String) {
        viewModelScope.launch {
            repository.createPlaylist(CreatePlaylistRequest(name))
                .onSuccess { playlist ->
                    if (_playlists.value.none { it.id == playlist.id }) {
                        _playlists.value = (_playlists.value + playlist).sortedBy { it.order }
                    }
                    noteLibraryChange()
                }
                .onFailure { _snackbarMessage.tryEmit("Failed to add playlist: ${it.message}") }
        }
    }

    fun updatePlaylist(id: String, name: String) {
        viewModelScope.launch {
            repository.updatePlaylist(id, CreatePlaylistRequest(name))
                .onSuccess { updated ->
                    _playlists.value = _playlists.value.map { if (it.id == id) updated else it }
                }
                .onFailure { _snackbarMessage.tryEmit("Failed to update playlist: ${it.message}") }
        }
    }

    fun deletePlaylist(id: String) {
        viewModelScope.launch {
            repository.deletePlaylist(id)
                .onSuccess {
                    _playlists.value = _playlists.value.filter { it.id != id }
                    _stations.value = _stations.value.map {
                        if (it.playlistId == id) it.copy(playlistId = null) else it
                    }
                    if (_selectedPlaylistId.value == id) selectPlaylist(null)
                }
                .onFailure { _snackbarMessage.tryEmit("Failed to delete playlist: ${it.message}") }
        }
    }

    fun reorderPlaylists(from: Int, to: Int) {
        val list = _playlists.value.toMutableList()
        if (from == to || from !in list.indices || to !in list.indices) return

        list.add(to, list.removeAt(from))
        val reordered = list.mapIndexed { i, p -> p.copy(order = i) }
        _playlists.value = reordered

        viewModelScope.launch {
            repository.reorderPlaylists(ReorderRequest(reordered.map { ReorderItem(it.id, it.order) }))
                .onFailure { _snackbarMessage.tryEmit("Failed to save order: ${it.message}") }
        }
    }

    // --- Playlist sharing / import ---

    private val _pendingImportToken = MutableStateFlow<String?>(null)
    val pendingImportToken = _pendingImportToken.asStateFlow()

    fun setPendingImportToken(token: String) {
        // Someone with a shared playlist to import came for that, not for the genre picker.
        welcomeGate.cancel()
        // The import dialog lives on Home, which the picker stands in for. While stations are being
        // added the picker is left to finish; it closes by itself and the dialog opens then.
        if (!taste.state.value.adding) taste.dismiss()
        _pendingImportToken.value = token
    }
    fun consumePendingImportToken() { _pendingImportToken.value = null }

    private val _sharedPlaylistPreview = MutableStateFlow<com.radiopit.data.model.SharedPlaylistResponse?>(null)
    val sharedPlaylistPreview = _sharedPlaylistPreview.asStateFlow()

    private val _isPreviewLoading = MutableStateFlow(false)
    val isPreviewLoading = _isPreviewLoading.asStateFlow()

    fun togglePlaylistShare(id: String) {
        viewModelScope.launch {
            repository.togglePlaylistShare(id)
                .onSuccess { updated ->
                    _playlists.value = _playlists.value.map { if (it.id == id) updated else it }
                }
                .onFailure { _snackbarMessage.tryEmit("Failed to update share settings") }
        }
    }

    fun previewSharedPlaylist(token: String) {
        viewModelScope.launch {
            _isPreviewLoading.value = true
            _sharedPlaylistPreview.value = null
            repository.getSharedPlaylist(token)
                .onSuccess { _sharedPlaylistPreview.value = it }
                .onFailure { _sharedPlaylistPreview.value = null }
            _isPreviewLoading.value = false
        }
    }

    fun clearSharedPlaylistPreview() {
        _sharedPlaylistPreview.value = null
        _isPreviewLoading.value = false
    }

    fun importPlaylist(token: String, onDone: () -> Unit) {
        viewModelScope.launch {
            repository.importPlaylist(token)
                .onSuccess { result ->
                    if (_playlists.value.none { it.id == result.playlist.id }) {
                        _playlists.value = (_playlists.value + result.playlist).sortedBy { it.order }
                    }
                    result.stations.forEach { s ->
                        if (_stations.value.none { it.id == s.id }) {
                            _stations.value = (_stations.value + s).sortedBy { it.order }
                        }
                    }
                    selectPlaylist(result.playlist.id)
                    noteLibraryChange()
                    _snackbarMessage.tryEmit("Imported \"${result.playlist.name}\" with ${result.stations.size} station(s)")
                    onDone()
                }
                .onFailure { _snackbarMessage.tryEmit("Import failed: ${it.message}") }
        }
    }

    // --- Auth ---

    // "Start listening" runs here rather than in the screen's coroutine scope: a
    // rotation mid-request would cancel that scope after the server had created the
    // account, leaving it orphaned. One job at a time, so a double tap is one account.
    private var signUpJob: Job? = null
    private val _isSigningUp = MutableStateFlow(false)
    val isSigningUp = _isSigningUp.asStateFlow()

    /** Set once the new account is stored; AuthScreen navigates on it and consumes it. */
    private val _newAccountReady = MutableStateFlow(false)
    val newAccountReady = _newAccountReady.asStateFlow()
    fun consumeNewAccountReady() { _newAccountReady.value = false }

    fun startListening() {
        if (signUpJob?.isActive == true) return
        _isSigningUp.value = true
        signUpJob = viewModelScope.launch {
            generateApiKey()
                .onSuccess {
                    welcomeGate.accountCreated()
                    _newAccountReady.value = true
                }
                .onFailure { e ->
                    _snackbarMessage.tryEmit(
                        if (e is java.io.IOException) "Couldn't reach RadioPit — check your connection and try again."
                        else e.message ?: "Something went wrong"
                    )
                }
            _isSigningUp.value = false
        }
    }

    suspend fun generateApiKey(): Result<String> {
        val serverUrl = serverUrl
        return try {
            val tempService = ApiClient.buildTempService(serverUrl)
            val response = tempService.generateApiKey()
            if (response.isSuccessful && response.body() != null) {
                val body = response.body()!!
                prefs.saveNewAccount(body.apiKey, body.userId)
                ApiClient.configure(serverUrl, body.apiKey)
                _apiKey.value = body.apiKey
                Result.success(body.apiKey)
            } else if (response.code() == 429) {
                // The server limits new accounts per network address and overall.
                Result.failure(Exception("Too many new accounts from this network right now — please try again later."))
            } else {
                Result.failure(Exception("Server returned error ${response.code()}"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun finalizeAuthentication() {
        // Read before anything suspends: Home consumes the token as soon as it is drawn.
        if (_pendingImportToken.value != null) welcomeGate.cancel()
        viewModelScope.launch {
            // Before the first suspension: Home is already on its way, and without this it can draw
            // once with an empty library and no spinner, which reads as "No stations yet".
            _isLoading.value = true
            val userId = prefs.getUserId()
            _isAuthenticated.value = true
            loadDataSuspend()
            if (userId.isNotEmpty()) connectWebSocket(serverUrl, userId)
            // After the library has loaded: the picker leaves out what is already in it.
            if (welcomeGate.take()) {
                dismissAddTip() // the picker is the tip; don't show both
                taste.open()
            }
        }
    }

    suspend fun validateAndLogin(apiKey: String): Result<Unit> {
        val serverUrl = serverUrl
        return try {
            val tempService = ApiClient.buildTempService(serverUrl)
            val response = tempService.validateApiKey(apiKey)
            if (response.isSuccessful && response.body()?.valid == true) {
                val userId = response.body()!!.userId ?: ""
                prefs.setApiKey(apiKey)
                prefs.setUserId(userId)
                prefs.clearKeyReminder() // they typed the key in, so they have it
                welcomeGate.cancel() // an existing account never gets the genre picker
                ApiClient.configure(serverUrl, apiKey)
                _apiKey.value = apiKey
                // Deliberately stops here. This runs in the login screen's own coroutine scope, and
                // that screen is replaced as soon as the app counts as signed in; loading the library
                // from here raced that and, on a slow first connection (a fresh install), lost: the
                // scope was cancelled after the playlists arrived and the station list stayed empty
                // until a restart. The caller goes on to finalizeAuthentication(), which signs in,
                // loads and connects in the view model's scope, the same path a new account takes.
                Result.success(Unit)
            } else {
                Result.failure(Exception("That key was not found"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun logout() {
        // Socket first, so nothing it still delivers can repopulate the state cleared next; then the
        // remote, so its queued "no target" write is behind any earlier one and cannot be overtaken
        // by a stale write that would bring back the stored player of the account just left.
        webSocketManager?.disconnect()
        webSocketManager = null
        welcomeGate.cancel()
        taste.dismiss()
        feedback.reset()
        remote.onLoggedOut()
        restoreLocalVolume(force = true)
        errorSnackbarShown = false
        viewModelScope.launch {
            prefs.clear()
            _isAuthenticated.value = false
            _apiKey.value = ""
            _playlists.value = emptyList()
            _stations.value = emptyList()
            _selectedPlaylistId.value = null // or the next account's list would be filtered by it
            _currentStation.value = null
            _saveHistory.value = true
            _history.value = emptyList()
            pendingHistoryEntry = null
            // The TV holds a history ticket for this account; leaving the cast running would keep
            // filing songs under it for up to a day after logging out.
            stopCast()
            mediaController?.stop()
        }
    }

    // --- WebSocket ---

    private fun connectWebSocket(serverUrl: String, userId: String) {
        webSocketManager?.disconnect()
        remote.reset()
        // Callbacks hop to the main thread before running, so one that was queued by a connection
        // that has since been replaced or logged out of is checked against the current manager
        // there, and dropped — it must not repopulate state that was just cleared.
        var manager: WebSocketManager? = null
        manager = WebSocketManager(
            serverUrl, userId, _apiKey.value,
            onAuthenticated = { protocol ->
                viewModelScope.launch { if (webSocketManager === manager) remote.onAuthenticated(protocol) }
            },
            onDisconnected = {
                viewModelScope.launch { if (webSocketManager === manager) remote.onDisconnected() }
            }
        ) { event ->
            viewModelScope.launch { if (webSocketManager === manager) handleWebSocketEvent(event) }
        }
        webSocketManager = manager
        remote.bind { manager?.send(it) ?: false }
        manager?.connect()
    }

    private fun handleWebSocketEvent(event: WebSocketEvent) {
        when (event.type) {
            "STATION_ADDED" -> {
                val station = event.payload?.let { gson.fromJson(it, Station::class.java) } ?: return
                if (_stations.value.none { it.id == station.id }) {
                    _stations.value = (_stations.value + station).sortedBy { it.order }
                }
            }
            "STATION_UPDATED" -> {
                val station = event.payload?.let { gson.fromJson(it, Station::class.java) } ?: return
                _stations.value = _stations.value.map { if (it.id == station.id) station else it }
            }
            "STATION_DELETED" -> {
                val id = event.payload?.asJsonObject?.get("id")?.asString ?: return
                _stations.value = _stations.value.filter { it.id != id }
            }
            "STATIONS_REORDERED" -> {
                val orders = parseReorderPayload(event) ?: return
                // A drag in progress on this device is newer than anything the server echoes back.
                if (reorderJob?.isActive == true) return
                _stations.value = _stations.value
                    .map { s -> orders[s.id]?.let { s.copy(order = it) } ?: s }
                    .sortedBy { it.order }
            }
            "PLAYLISTS_REORDERED" -> {
                val orders = parseReorderPayload(event) ?: return
                _playlists.value = _playlists.value
                    .map { p -> orders[p.id]?.let { p.copy(order = it) } ?: p }
                    .sortedBy { it.order }
            }
            "PLAYLIST_ADDED" -> {
                val playlist = event.payload?.let { gson.fromJson(it, Playlist::class.java) } ?: return
                if (_playlists.value.none { it.id == playlist.id }) {
                    _playlists.value = (_playlists.value + playlist).sortedBy { it.order }
                }
            }
            "PLAYLIST_UPDATED" -> {
                val playlist = event.payload?.let { gson.fromJson(it, Playlist::class.java) } ?: return
                _playlists.value = _playlists.value.map { if (it.id == playlist.id) playlist else it }
            }
            "PLAYLIST_DELETED" -> {
                val id = event.payload?.asJsonObject?.get("id")?.asString ?: return
                _playlists.value = _playlists.value.filter { it.id != id }
                _stations.value = _stations.value.map { if (it.playlistId == id) it.copy(playlistId = null) else it }
                if (_selectedPlaylistId.value == id) selectPlaylist(null)
            }
            // Remote control: only ever sent to a socket that said hello, i.e. never to a server
            // that does not know these types.
            "DEVICES", "DEVICE_STATE", "PONG", "ERROR", "COMMAND" -> remote.handleEvent(event)
        }
    }

    /** `[{ id, order }, ...]` broadcast by the *_REORDERED events, as an id → order map. */
    private fun parseReorderPayload(event: WebSocketEvent): Map<String, Int>? = runCatching {
        val type = object : TypeToken<List<ReorderItem>>() {}.type
        gson.fromJson<List<ReorderItem>>(event.payload, type)?.associate { it.id to it.order }
    }.getOrNull()

    override fun onCleared() {
        sleepTimerJob?.cancel()
        browserSearchJob?.cancel()
        mediaController?.removeListener(playerListener)
        mediaController?.release()
        webSocketManager?.disconnect()
        // The controller that set a remote EQ curve is gone with this view model, and the audio
        // service outlives it: reset() also puts the user's own curve back.
        remote.reset()
        super.onCleared()
    }

}
