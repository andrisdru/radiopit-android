package com.radiopit.service

import android.app.PendingIntent
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.radiopit.MainActivity
import com.radiopit.R
import com.radiopit.audiofx.EqualizerController
import com.radiopit.data.api.ApiClient
import com.radiopit.data.model.Station
import com.radiopit.data.preferences.UserPreferences
import com.radiopit.data.repository.RadioRepository
import com.radiopit.data.util.PlaylistResolver
import com.radiopit.data.util.StreamInfo
import com.radiopit.data.util.StreamProxy
import com.radiopit.usb.UsbAudioSink
import com.radiopit.usb.UsbDirectController
import com.radiopit.usb.UsbVolumePlayer
import com.radiopit.widget.RadioAppWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class RadioPlayerService : MediaLibraryService() {

    companion object {
        private val _streamTitle = MutableStateFlow<String?>(null)
        val streamTitle = _streamTitle.asStateFlow()

        private val _streamArtworkUrl = MutableStateFlow<String?>(null)
        val streamArtworkUrl = _streamArtworkUrl.asStateFlow()

        // Codec and bitrate of the stream now playing, once the player has seen its first frames.
        private val _streamInfo = MutableStateFlow<StreamInfo?>(null)
        val streamInfo = _streamInfo.asStateFlow()

        // Audio session id of the active ExoPlayer, consumed by the visualizer/equalizer.
        // 0 == AudioManager.ERROR / not yet assigned.
        private val _audioSessionId = MutableStateFlow(0)
        val audioSessionId = _audioSessionId.asStateFlow()

        // Lightweight playback state mirror for the home-screen widget.
        private val _isPlaying = MutableStateFlow(false)
        val isPlaying = _isPlaying.asStateFlow()
        private val _stationName = MutableStateFlow<String?>(null)
        val stationName = _stationName.asStateFlow()
        // Artwork for the widget: ICY art when available, otherwise the station icon.
        private val _widgetArtworkUrl = MutableStateFlow<String?>(null)
        val widgetArtworkUrl = _widgetArtworkUrl.asStateFlow()

        // True from the first failure of an outage (a player error or a stall) until the stream is
        // READY again or the user stops, pauses or changes station. The player itself is IDLE for the
        // 2-20 s between two attempts, which reads as "paused"; this is what lets the UI say
        // "Reconnecting…" instead.
        private val _reconnecting = MutableStateFlow(false)
        val reconnecting = _reconnecting.asStateFlow()

        // The "Retry now" button. The service answers by resetting the backoff and reconnecting.
        private val _retryNowRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val retryNowRequests: SharedFlow<Unit> = _retryNowRequests.asSharedFlow()

        /** Asks the running service to reconnect now. A no-op unless playback is wanted and loaded. */
        fun requestRetryNow() {
            _retryNowRequests.tryEmit(Unit)
        }

        // Backoff schedule for transient stream failures. The last value is the ceiling and repeats
        // for as long as the user still wants playback: a live stream has no buffer to fall back
        // on, so the only way back is a reconnect, and an outage can easily outlast a fixed number
        // of attempts. The ceiling is short on purpose: a weak signal fires no network callback, so
        // after a dead zone the next timer is the only thing that brings the music back, and a
        // phone in a car should not wait a minute for it. (The web hub's 3s → 60s is a server's.)
        private val RETRY_DELAYS_MS = longArrayOf(2_000, 4_000, 8_000, 15_000, 20_000)

        // A stream that stays in BUFFERING this long with playback wanted has stalled. On a weak
        // signal bytes trickle in, so the HTTP read timeout never fires and ExoPlayer reports no
        // error; without this the player sits silent until the user presses play.
        private const val STALL_TIMEOUT_MS = 20_000L

        // The very first connect of a station gets longer: a slow origin or proxy can take more
        // than 20 s to the first audio, and restarting it every 20 s would never let it finish.
        private const val STALL_FIRST_CONNECT_MS = 40_000L

        // How long into one outage the CPU is held awake between reconnect attempts. A timer can
        // sleep through deep sleep once the player is idle after an error; beyond this the outage
        // is long enough that the battery matters more, and the network callback still reconnects.
        private const val OUTAGE_WAKE_LOCK_MAX_MS = 5 * 60_000L

        // "Retry now" taps closer together than this count as one.
        private const val RETRY_NOW_MIN_GAP_MS = 2_000L

        private const val TAG = "RadioPlayer"

        // Server-side ICY metadata polling, matching the web player's startMetaPolling().
        private const val META_POLL_INTERVAL_MS = 15_000L
        private const val META_GIVE_UP = 3 // consecutive title-less responses before giving up

        // Android Auto browse tree ids.
        private const val ROOT_ID = "root"
        private const val STATIONS_ID = "stations"
    }

    private var librarySession: MediaLibrarySession? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: UserPreferences
    private val repository = RadioRepository()
    private val webBaseUrl: String by lazy { getString(R.string.web_url) }

    private var retryAttempt = 0
    private val retryRunnable = Runnable { reprepare() }
    // True while a reconnect is pending, so a returning network knows to jump the backoff.
    private var awaitingRetry = false
    private val stallRunnable = Runnable { onStall() }
    // elapsedRealtime of the first failure of the current outage, 0 when playback is healthy.
    private var outageStartedAt = 0L
    // The current station has reached READY at least once; a station change clears it.
    private var playedThisItem = false
    // Another app took audio focus in the middle of an outage: reconnect when focus comes back,
    // because ExoPlayer resumes into a player that is IDLE and would otherwise stay silent.
    private var reconnectOnResume = false
    // The last failure says the stream itself is gone (a 4xx answer, a format that cannot be read),
    // not that the network dropped. Retries go on, but `reconnecting` stays false so the UI and a
    // remote controller see the real error instead of "Reconnecting…" forever.
    private var lastFailurePermanent = false
    // elapsedRealtime of the last accepted "Retry now"; taps that follow within a moment are ignored.
    private var lastRetryNowAt = 0L
    // Whether the default network last reported working internet; a false -> true change is the
    // moment to reconnect, since onAvailable can fire for a network that cannot carry data yet.
    private var networkValidated = true
    private var outageWakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    // Polls /api/icy-meta while a proxied stream is playing (no in-band metadata to read).
    private var metaPollJob: Job? = null
    // Cover-art lookup for the current title; the generation discards late/stale responses.
    private var artworkJob: Job? = null
    private var artworkGeneration = 0

    // mediaId -> raw station URL, populated while building the browse tree.
    private val browseUrlById = mutableMapOf<String, String>()

    override fun onCreate() {
        super.onCreate()
        prefs = UserPreferences(applicationContext)
        EqualizerController.init(applicationContext)

        // DefaultHttpDataSource uses Android's built-in HttpURLConnection which handles
        // ICY/SHOUTcast protocol (non-standard "ICY 200 OK" responses) correctly.
        // setAllowCrossProtocolRedirects: many radio servers bounce http<->https, which
        // ExoPlayer rejects by default — causing otherwise-fine streams to fail to start.
        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setDefaultRequestProperties(
                mapOf(
                    "User-Agent" to "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36",
                    "Icy-MetaData" to "1"
                )
            )

        // The 10-band EQ runs as an AudioProcessor inside the audio sink (see EqualizerProcessor),
        // so it has to be installed when the sink is built.
        val renderersFactory = object : DefaultRenderersFactory(this) {
            // NOTE: signature-sensitive — buildAudioSink's parameter list has changed across
            // media3 releases. This matches the pinned 1.3.0; bumping media3 may require updating
            // it (the compiler will say "overrides nothing" if so).
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink =
                // UsbAudioSink plays straight to a USB DAC when "USB direct" is on and the DAC can
                // take the stream unchanged; otherwise it hands everything to the normal sink.
                UsbAudioSink(
                    DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                        .setAudioProcessorChain(
                            DefaultAudioSink.DefaultAudioProcessorChain(EqualizerController.processor)
                        )
                        .build()
                )
        }

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            // Holds a CPU and a Wi-Fi lock while a stream is loading or playing, so a screen-off
            // phone does not let the connection go to sleep under it.
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        _audioSessionId.value = player.audioSessionId

        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                // Only the visualizer needs the session id now; the EQ lives in the audio sink.
                _audioSessionId.value = audioSessionId
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _isPlaying.value = isPlaying
                RadioAppWidget.updateAll(applicationContext)
            }

            override fun onTracksChanged(tracks: Tracks) {
                // Empty while a stream is loading or has just been replaced, which clears the label.
                _streamInfo.value = StreamInfo.from(tracks)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // A new stream replaced the old one — any retry or stall watch scheduled for the
                // previous stream is now stale and would otherwise re-prepare the wrong item.
                cancelRetries()
                playedThisItem = false
                _stationName.value = mediaItem?.mediaMetadata?.title?.toString()
                _widgetArtworkUrl.value = mediaItem?.mediaMetadata?.artworkUri?.toString()
                // A lookup for the previous station's song must not paint over the new one.
                artworkJob?.cancel()
                artworkGeneration++
                updateMetadataPolling(mediaItem)
                RadioAppWidget.updateAll(applicationContext)
            }

            override fun onMetadata(metadata: androidx.media3.common.Metadata) {
                val parsed = parseStreamMetadata(metadata)
                applyStreamTitle(parsed.title, parsed.artworkUrl)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) {
                    handler.removeCallbacks(stallRunnable)
                    if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS && outageStartedAt != 0L) {
                        // Another app took audio focus during an outage and Media3 paused for it.
                        // That pause is not the user's: keep the outage on record and reconnect when
                        // playback resumes, instead of dropping the reconnect for good. (A short
                        // transient loss may be handled by Media3 without a pause at all.)
                        handler.removeCallbacks(retryRunnable)
                        awaitingRetry = false
                        reconnectOnResume = true
                        // Paused for someone else, not reconnecting: do not claim to be.
                        _reconnecting.value = false
                        releaseOutageWakeLock()
                    } else {
                        // Pausing or stopping during an outage must not leave a reconnect armed, or
                        // playback springs back to life minutes later on its own.
                        cancelRetries()
                    }
                } else if (reconnectOnResume) {
                    reconnectOnResume = false
                    Log.i(TAG, "audio focus is back during an outage, reconnecting")
                    reprepare()
                } else {
                    armStallWatch()
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> armStallWatch()
                    Player.STATE_READY -> {
                        if (outageStartedAt != 0L) Log.i(TAG, "recovered after attempt $retryAttempt")
                        playedThisItem = true
                        cancelRetries()
                        // The IDLE branch below stops the title lookup for a proxied stream; after a
                        // reconnect nothing else would restart it, so the title would stay empty.
                        if (metaPollJob == null) {
                            librarySession?.player?.currentMediaItem?.let { updateMetadataPolling(it) }
                        }
                    }
                    Player.STATE_IDLE, Player.STATE_ENDED -> {
                        handler.removeCallbacks(stallRunnable)
                        metaPollJob?.cancel()
                        metaPollJob = null
                        artworkJob?.cancel()
                        artworkGeneration++
                        _streamTitle.value = null
                        _streamInfo.value = null
                        _streamArtworkUrl.value = null
                        _isPlaying.value = false
                        // stop() lands here; make sure the widget toggle falls back to "play".
                        RadioAppWidget.updateAll(applicationContext)
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // Live streams drop constantly (cell handoff, server hiccups). Re-prepare with
                // backoff rather than surfacing a dead player; the ViewModel still shows the error.
                Log.i(TAG, "player error ${error.errorCodeName}")
                // A stream that is gone for good keeps being retried (a station can come back), but
                // quietly: "Reconnecting…" would be a lie, and the real error should show.
                lastFailurePermanent = isPermanentFailure(error)
                scheduleRetry()
            }
        })

        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        // The session sees the player through UsbVolumePlayer, so the phone's volume keys can drive a
        // USB DAC while USB direct is playing (see that class).
        val sessionPlayer = UsbVolumePlayer(player)
        librarySession = MediaLibrarySession.Builder(this, sessionPlayer, LibraryCallback())
            .setSessionActivity(sessionActivityIntent)
            .build()

        registerNetworkCallback()

        // Claiming the DAC makes Android drop its own USB audio device, which it reports as the
        // output "becoming noisy" and ExoPlayer would pause on. Skip that guard whenever USB direct
        // may take the DAC over, and cover the real unplug case ourselves via deviceLost below.
        scope.launch {
            UsbDirectController.state
                .map { it.enabled && it.hasPermission && it.deviceName != null }
                .distinctUntilChanged()
                .collect { player.setHandleAudioBecomingNoisy(!it) }
        }
        scope.launch {
            UsbDirectController.deviceLost.collect { player.pause() }
        }
        scope.launch {
            UsbDirectController.volume.collect { sessionPlayer.update(it) }
        }
        scope.launch {
            retryNowRequests.collect { retryNowFromUser() }
        }
        // Audio going straight to the DAC leaves the samples alone, so the EQ is out of play.
        scope.launch {
            UsbDirectController.state.map { it.activeInfo != null }.distinctUntilChanged()
                .collect { EqualizerController.setBypassed(it) }
        }
    }

    /**
     * Publishes a now-playing title, wherever it came from — in-band ICY/ID3 or the polled
     * server-side watcher — so the notification, widget and track history behave identically.
     */
    private fun applyStreamTitle(title: String?, artworkUrl: String?) {
        if (artworkUrl != null) {
            _streamArtworkUrl.value = artworkUrl
            _widgetArtworkUrl.value = artworkUrl
        }

        // Shoutcast repeats the same StreamTitle on every metadata block, and the poller re-reads
        // the same title every 15s; re-publishing it would churn the media item and re-trigger
        // track-history writes each time.
        if (title == null || title == _streamTitle.value) {
            if (artworkUrl != null) RadioAppWidget.updateAll(applicationContext)
            return
        }
        _streamTitle.value = title

        // No art came with the metadata (the ICY StreamUrl field is rarely populated, and the
        // polled watcher never carries one), so look the song up the way the web player does.
        if (artworkUrl == null) fetchArtworkForTitle(title)

        val player = librarySession?.player
        val currentItem = player?.currentMediaItem
        if (player != null && currentItem != null) {
            // buildUpon() so the station's own artwork and artist survive a title update —
            // building a fresh MediaMetadata dropped the station icon from the notification.
            val updatedMetadata = currentItem.mediaMetadata.buildUpon()
                .setTitle(title)
                .apply { if (artworkUrl != null) setArtworkUri(Uri.parse(artworkUrl)) }
                .build()
            player.replaceMediaItem(
                player.currentMediaItemIndex,
                currentItem.buildUpon().setMediaMetadata(updatedMetadata).build()
            )
        }
        RadioAppWidget.updateAll(applicationContext)
    }

    /**
     * Looks up cover art for [title] and publishes it if it still applies.
     *
     * The lookup is slower than the title update, so results are gated on a generation counter —
     * a response for the previous song must never overwrite the artwork of the current one.
     */
    private fun fetchArtworkForTitle(title: String) {
        artworkJob?.cancel()
        val generation = ++artworkGeneration
        artworkJob = scope.launch {
            val art = repository.getArtworkForTitle(title).getOrNull() ?: return@launch
            if (generation != artworkGeneration) return@launch
            _streamArtworkUrl.value = art
            _widgetArtworkUrl.value = art

            val player = librarySession?.player
            val currentItem = player?.currentMediaItem
            if (player != null && currentItem != null) {
                val updated = currentItem.mediaMetadata.buildUpon()
                    .setArtworkUri(Uri.parse(art))
                    .build()
                player.replaceMediaItem(
                    player.currentMediaItemIndex,
                    currentItem.buildUpon().setMediaMetadata(updated).build()
                )
            }
            RadioAppWidget.updateAll(applicationContext)
        }
    }

    /**
     * Starts or stops polling the server-side ICY watcher for the item now playing.
     *
     * The fan-out proxy requests upstream with `Icy-MetaData: 0`, so a proxied stream carries no
     * in-band titles at all. This is how the web player has always got them (`startMetaPolling` in
     * app.js): ask the backend, which keeps its own metadata-enabled connection to the origin.
     */
    private fun updateMetadataPolling(mediaItem: MediaItem?) {
        metaPollJob?.cancel()
        metaPollJob = null
        if (mediaItem == null) return

        // Direct streams and HLS deliver metadata in-band; only the fan-out proxy strips it.
        // The origin is decoded straight back out of the proxy URL — the watcher has to connect to
        // the station itself, and handing it the proxy URL just points it at our own metadata-less
        // endpoint, which is exactly what it reported a null title for.
        val playedUrl = mediaItem.localConfiguration?.uri?.toString() ?: return
        val stationUrl = StreamProxy.originUrl(webBaseUrl, playedUrl) ?: return
        metaPollJob = scope.launch { pollIcyMeta(stationUrl) }
    }

    private suspend fun pollIcyMeta(stationUrl: String) {
        // Android Auto and playback resumption can start us without the app UI ever running, so
        // ApiClient may still be unconfigured — it would then build Retrofit on an empty base URL
        // and every poll would fail silently.
        val key = prefs.getApiKey()
        if (key.isNotEmpty()) ApiClient.configure(getString(R.string.server_url), key)

        var emptyStreak = 0
        while (true) {
            val meta = repository.getIcyMeta(stationUrl).getOrNull()
            val title = meta?.title?.trim()?.takeIf { it.isNotEmpty() }
            if (title != null) {
                emptyStreak = 0
                applyStreamTitle(title, artworkUrl = null)
            } else if (meta != null && ++emptyStreak >= META_GIVE_UP) {
                // The station answers but never sends a StreamTitle — stop asking, as the web
                // player does, rather than polling a silent endpoint for the whole session.
                return
            }
            delay(META_POLL_INTERVAL_MS)
        }
    }

    private data class StreamMetadata(val title: String?, val artworkUrl: String?)

    /**
     * Pulls the now-playing title out of a metadata block.
     *
     * MP3/AAC Shoutcast streams deliver it as ICY [IcyInfo], but HLS carries no ICY at all — its
     * titles arrive as in-band ID3 frames in the segments (TIT2/TPE1, or a TXXX holding the raw
     * Shoutcast "StreamTitle"). Only ICY was handled before, which is why HLS stations showed the
     * station name and never a song title.
     */
    private fun parseStreamMetadata(metadata: androidx.media3.common.Metadata): StreamMetadata {
        var icyTitle: String? = null
        var artworkUrl: String? = null
        var id3Title: String? = null
        var id3Artist: String? = null
        var id3StreamTitle: String? = null

        for (i in 0 until metadata.length()) {
            when (val entry = metadata[i]) {
                is androidx.media3.extractor.metadata.icy.IcyInfo -> {
                    entry.title?.trim()?.takeIf { it.isNotEmpty() }?.let { icyTitle = it }
                    entry.url?.trim()?.takeIf { it.isNotEmpty() }?.let { artworkUrl = it }
                }
                is androidx.media3.extractor.metadata.id3.TextInformationFrame -> {
                    val value = entry.values.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    if (value != null) {
                        when (entry.id) {
                            "TIT2", "TT2" -> id3Title = value
                            "TPE1", "TP1" -> id3Artist = value
                            // Encoders that tunnel Shoutcast metadata through HLS put the whole
                            // "Artist - Title" string in a user-defined frame.
                            "TXXX" -> if (entry.description.isNullOrBlank() ||
                                entry.description.equals("StreamTitle", ignoreCase = true)
                            ) {
                                id3StreamTitle = value
                            }
                        }
                    }
                }
            }
        }

        val title = icyTitle
            ?: id3StreamTitle
            ?: when {
                id3Artist != null && id3Title != null -> "$id3Artist - $id3Title"
                else -> id3Title ?: id3Artist
            }

        return StreamMetadata(title, artworkUrl)
    }

    private fun scheduleRetry() {
        val player = librarySession?.player ?: return
        if (player.currentMediaItem == null) return
        // Pausing or stopping is not a dropout — never reconnect behind the user's back.
        if (!player.playWhenReady) return
        if (outageStartedAt == 0L) outageStartedAt = SystemClock.elapsedRealtime()
        val delay = RETRY_DELAYS_MS[retryAttempt.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]
        retryAttempt++
        awaitingRetry = true
        _reconnecting.value = !lastFailurePermanent
        Log.i(TAG, "reconnect #$retryAttempt in ${delay / 1000}s")
        holdOutageWakeLock(delay)
        handler.removeCallbacks(retryRunnable)
        handler.postDelayed(retryRunnable, delay)
    }

    /**
     * Whether [error] says the stream itself is gone rather than the network being down: an HTTP 4xx
     * answer (408 and 429 are "try again", not "gone"), or a format ExoPlayer cannot read or decode.
     * Network failures, timeouts and 5xx answers are not permanent, and neither is anything unknown.
     */
    private fun isPermanentFailure(error: PlaybackException): Boolean {
        val http = error.cause as? HttpDataSource.InvalidResponseCodeException
        if (http != null) return http.responseCode in 400..499 && http.responseCode != 408 && http.responseCode != 429
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED -> true
            else -> false
        }
    }

    /** Cancels any pending reconnect — the user took over, or playback recovered. */
    private fun cancelRetries() {
        handler.removeCallbacks(retryRunnable)
        handler.removeCallbacks(stallRunnable)
        awaitingRetry = false
        retryAttempt = 0
        outageStartedAt = 0L
        reconnectOnResume = false
        lastFailurePermanent = false
        _reconnecting.value = false
        releaseOutageWakeLock()
    }

    private fun reprepare() {
        val player = librarySession?.player ?: return
        if (player.currentMediaItem == null || !player.playWhenReady) return
        _reconnecting.value = !lastFailurePermanent
        // prepare() does nothing on a player that is not idle, so a stalled one must be stopped
        // first; after an error it is already idle.
        if (player.playbackState != Player.STATE_IDLE) player.stop()
        player.prepare()
        player.play()
    }

    /** Starts the stall countdown if the player is buffering with playback wanted. */
    private fun armStallWatch() {
        val player = librarySession?.player ?: return
        if (!player.playWhenReady || player.playbackState != Player.STATE_BUFFERING) return
        handler.removeCallbacks(stallRunnable)
        // Re-buffering after the stream has played, or during an outage, is a stall at 20 s; only
        // a station that has not played yet gets the longer first-connect allowance.
        val firstConnect = !playedThisItem && outageStartedAt == 0L
        handler.postDelayed(stallRunnable, if (firstConnect) STALL_FIRST_CONNECT_MS else STALL_TIMEOUT_MS)
    }

    /**
     * The stream has been buffering too long: treat it as a dropout. Drops the half-dead connection
     * and goes through the normal backoff, which also keeps a stream that never starts from being
     * re-opened in a tight loop.
     */
    private fun onStall() {
        val player = librarySession?.player ?: return
        if (player.currentMediaItem == null || !player.playWhenReady) return
        if (player.playbackState != Player.STATE_BUFFERING) return
        Log.i(TAG, "stalled for ${STALL_TIMEOUT_MS / 1000}s, dropping the connection")
        // A stall is the network trickling, never "the stream is gone".
        lastFailurePermanent = false
        _reconnecting.value = true // before the stop, so the IDLE it causes never reads as "paused"
        player.stop()
        scheduleRetry()
    }

    /**
     * Keeps the CPU awake until the next reconnect is due. Once the player is idle after an error
     * nothing else holds the device awake, so with the screen off a timed retry can fire minutes
     * late. Bounded to the first [OUTAGE_WAKE_LOCK_MAX_MS] of an outage, and the lock times out by
     * itself, so a forgotten player cannot hold it for hours.
     */
    private fun holdOutageWakeLock(nextDelayMs: Long) {
        if (SystemClock.elapsedRealtime() - outageStartedAt > OUTAGE_WAKE_LOCK_MAX_MS) return
        runCatching {
            val lock = outageWakeLock ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "radiopit:reconnect")
                ?.apply { setReferenceCounted(false) }
                ?.also { outageWakeLock = it }
            lock?.acquire(nextDelayMs + 5_000)
        }
    }

    private fun releaseOutageWakeLock() {
        runCatching { outageWakeLock?.takeIf { it.isHeld }?.release() }
    }

    /**
     * Reconnects now, ahead of the backoff, when a reconnect is pending or the stream is stuck
     * buffering. A healthy stream (READY) is left alone: a network blip it rode out needs nothing.
     */
    private fun reconnectNow(reason: String) {
        val player = librarySession?.player ?: return
        val stalled = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
        if (!awaitingRetry && !stalled) return
        // A new network is a clean slate; restart the backoff rather than continuing to grow it
        // from whatever the outage had reached.
        Log.i(TAG, "$reason, reconnecting now")
        handler.removeCallbacks(retryRunnable)
        retryAttempt = 0
        reprepare()
    }

    /**
     * The "Retry now" button: skips what is left of the backoff and starts over with the shortest
     * delay. Acts whenever playback is wanted and a station is loaded, so it also unsticks a stream
     * that is buffering and has not yet been judged stalled.
     */
    private fun retryNowFromUser() {
        val player = librarySession?.player ?: return
        if (player.currentMediaItem == null || !player.playWhenReady) return
        // Every tap re-opens the stream; a burst of them would only restart it over and over.
        val now = SystemClock.elapsedRealtime()
        if (now - lastRetryNowAt < RETRY_NOW_MIN_GAP_MS) return
        lastRetryNowAt = now
        Log.i(TAG, "retry now requested, reconnecting now")
        handler.removeCallbacks(retryRunnable)
        retryAttempt = 0
        reprepare()
    }

    /**
     * Reconnects as soon as the device has a usable network again, instead of waiting out the rest
     * of the backoff. Two triggers: a new default network, and the default network turning from
     * "no working internet" to "validated" — a network often appears a moment before it can carry
     * data, and the first attempt on it is wasted.
     */
    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                handler.post { reconnectNow("network available") }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                handler.post {
                    if (validated && !networkValidated) reconnectNow("network validated")
                    networkValidated = validated
                }
            }

            override fun onLost(network: Network) {
                handler.post { networkValidated = false }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        librarySession

    // Between two reconnect attempts the player is IDLE, which Media3 reads as "not playing" and
    // answers by letting the service leave the foreground — and a backgrounded service is what
    // Android freezes or kills in the middle of an outage. While a reconnect is pending the user
    // still wants playback, so keep it in the foreground. (Not yet seen on a real phone.)
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        super.onUpdateNotification(session, startInForegroundRequired || awaitingRetry)
    }

    override fun onDestroy() {
        handler.removeCallbacks(retryRunnable)
        handler.removeCallbacks(stallRunnable)
        releaseOutageWakeLock()
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        scope.cancel()
        _reconnecting.value = false
        // The collector that keeps the EQ bypass flag in step is gone, so reset it here.
        EqualizerController.setBypassed(false)
        _audioSessionId.value = 0
        // The session may be torn down without a final onIsPlayingChanged(false); reset the
        // widget mirror so its toggle doesn't get stuck showing "pause".
        _isPlaying.value = false
        // player.release() below does not report IDLE, so clear what the UI would otherwise keep.
        _streamInfo.value = null
        RadioAppWidget.updateAll(applicationContext)
        librarySession?.run {
            player.release()
            release()
            librarySession = null
        }
        super.onDestroy()
    }

    // --- Android Auto / media browsing ---

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        // A stop from a controller (the app, the widget, the notification, Android Auto) is the
        // user's. Watching the player is not enough: stop() on one that is already IDLE — the normal
        // state between two reconnect attempts — changes nothing, so a pending reconnect would
        // survive it and start the music again when the signal came back. The service's own stop()
        // calls (onStall, reprepare) go to the player directly and do not pass through here.
        override fun onPlayerCommandRequest(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            playerCommand: Int
        ): Int {
            if (playerCommand == Player.COMMAND_STOP) cancelRetries()
            return SessionResult.RESULT_SUCCESS
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(browsableItem(ROOT_ID, "RadioPit"), params))

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            scope.launch {
                val stations = loadStationsForBrowse()
                val items = stations.map { playableItem(it) }
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
            }
            return future
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            if (mediaId == ROOT_ID || mediaId == STATIONS_ID) {
                return Futures.immediateFuture(LibraryResult.ofItem(browsableItem(mediaId, "RadioPit"), null))
            }
            val future = SettableFuture.create<LibraryResult<MediaItem>>()
            scope.launch {
                val station = loadStationsForBrowse().firstOrNull { it.id == mediaId }
                if (station != null) future.set(LibraryResult.ofItem(playableItem(station), null))
                else future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            }
            return future
        }

        // Android Auto / external controllers hand us MediaItems carrying only a mediaId.
        // Resolve each to a concrete stream URI before the player can use them.
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val future = SettableFuture.create<MutableList<MediaItem>>()
            scope.launch {
                ensureStationsLoaded()
                val proxyStreams = prefs.getProxyStreams()
                val resolved = mediaItems.map { item ->
                    val raw = item.localConfiguration?.uri?.toString()
                        ?: browseUrlById[item.mediaId]
                    if (raw.isNullOrBlank()) {
                        item
                    } else {
                        // `raw` may already be a proxy URL when this runs for an item the
                        // ViewModel built; wrap() is idempotent so it is not proxied twice.
                        val url = runCatching { PlaylistResolver.resolve(raw) }.getOrDefault(raw)
                        val streamUrl = StreamProxy.maybeWrap(proxyStreams, webBaseUrl, url)
                        item.buildUpon()
                            .setUri(streamUrl)
                            .setMimeType(StreamProxy.mimeTypeFor(webBaseUrl, streamUrl))
                            .build()
                    }
                }.toMutableList()
                future.set(resolved)
            }
            return future
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = buildResumptionItems()
    }

    private suspend fun ensureStationsLoaded() {
        if (browseUrlById.isEmpty()) loadStationsForBrowse()
    }

    private suspend fun loadStationsForBrowse(): List<Station> {
        // The ViewModel usually configures ApiClient, but Auto may start us cold.
        val key = prefs.getApiKey()
        if (key.isNotEmpty()) ApiClient.configure(getString(R.string.server_url), key)
        val stations = repository.getStations().getOrDefault(emptyList())
        browseUrlById.clear()
        stations.forEach { browseUrlById[it.id] = it.url }
        return stations
    }

    private fun browsableItem(id: String, title: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
            )
            .build()

    private fun playableItem(station: Station): MediaItem =
        MediaItem.Builder()
            .setMediaId(station.id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(station.name)
                    .setArtist("RadioPit")
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .apply { station.iconUrl?.takeIf { it.isNotBlank() }?.let { setArtworkUri(Uri.parse(it)) } }
                    .build()
            )
            .build()

    /**
     * Reconstructs the last-played station so the system (Bluetooth/Android Auto/notification)
     * can resume after the session was released. Resolves the stream URL off the main thread.
     */
    private fun buildResumptionItems(): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
        scope.launch {
            try {
                val id = prefs.getLastStationId()
                val name = prefs.getLastStationName()
                val url = prefs.getLastStationUrl()
                if (id.isEmpty() || url.isEmpty()) {
                    future.setException(UnsupportedOperationException("No last station"))
                    return@launch
                }
                val resolved = runCatching { PlaylistResolver.resolve(url) }.getOrDefault(url)
                val streamUrl = StreamProxy.maybeWrap(prefs.getProxyStreams(), webBaseUrl, resolved)
                val item = MediaItem.Builder()
                    .setMediaId(id)
                    .setUri(streamUrl)
                    .setMimeType(StreamProxy.mimeTypeFor(webBaseUrl, streamUrl))
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(name)
                            .setArtist("Radio Player")
                            .build()
                    )
                    .build()
                future.set(
                    MediaSession.MediaItemsWithStartPosition(listOf(item), 0, C.TIME_UNSET)
                )
            } catch (e: Exception) {
                future.setException(e)
            }
        }
        return future
    }
}
