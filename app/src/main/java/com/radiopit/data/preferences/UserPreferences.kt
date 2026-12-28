package com.radiopit.data.preferences

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "user_prefs")

class UserPreferences(private val context: Context) {

    companion object {
        private val KEY_API_KEY = stringPreferencesKey("api_key")
        private val KEY_USER_ID = stringPreferencesKey("user_id")
        private val KEY_LAST_STATION_ID = stringPreferencesKey("last_station_id")
        private val KEY_LAST_STATION_NAME = stringPreferencesKey("last_station_name")
        private val KEY_LAST_STATION_URL = stringPreferencesKey("last_station_url")
        private val KEY_HAS_SEEN_ADD_TIP = booleanPreferencesKey("has_seen_add_tip")

        // "Start listening" creates the account without showing its key. Pending: the key
        // has not been confirmed saved yet. Nudge: they have since added something of
        // their own, so the reminder banner may show. Same pair as rp_key_pending /
        // rp_key_nudge in the web app's keyReminder.
        private val KEY_KEY_PENDING = booleanPreferencesKey("key_pending")
        private val KEY_KEY_NUDGE = booleanPreferencesKey("key_nudge")

        // The playlist the home screen was last showing (absent = All), to open on it next time.
        private val KEY_SELECTED_PLAYLIST_ID = stringPreferencesKey("selected_playlist_id")

        // Offline cache (Gson JSON of the station / playlist lists)
        private val KEY_CACHED_STATIONS = stringPreferencesKey("cached_stations")
        private val KEY_CACHED_PLAYLISTS = stringPreferencesKey("cached_playlists")

        // Visualizer (local-only): one of the registered viz mode names
        private val KEY_VIZ_MODE = stringPreferencesKey("viz_mode")

        // Route streams through the web server's fan-out proxy instead of connecting directly
        private val KEY_PROXY_STREAMS = booleanPreferencesKey("proxy_streams")

        // Own USB audio driver for USB DACs; bypasses Android's mixer and the equalizer
        private val KEY_USB_DIRECT = booleanPreferencesKey("usb_direct")

        // Browse directory (local-only): sort categories A–Z instead of by station count
        private val KEY_BROWSE_SORT_AZ = booleanPreferencesKey("browse_sort_az")

        // Browse directory (local-only): sort a category's stations A–Z instead of by votes
        private val KEY_BROWSE_STATION_SORT_AZ = booleanPreferencesKey("browse_station_sort_az")

        // Remote control: this install's identity in the device list (made once, kept across
        // logins), and which player the controls are pointed at (absent = this phone).
        private val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        private val KEY_REMOTE_TARGET = stringPreferencesKey("remote_target")
    }

    suspend fun getApiKey(): String =
        context.dataStore.data.map { it[KEY_API_KEY] ?: "" }.first()

    suspend fun getUserId(): String =
        context.dataStore.data.map { it[KEY_USER_ID] ?: "" }.first()

    suspend fun getLastStationId(): String =
        context.dataStore.data.map { it[KEY_LAST_STATION_ID] ?: "" }.first()

    suspend fun getLastStationName(): String =
        context.dataStore.data.map { it[KEY_LAST_STATION_NAME] ?: "" }.first()

    suspend fun getLastStationUrl(): String =
        context.dataStore.data.map { it[KEY_LAST_STATION_URL] ?: "" }.first()

    suspend fun setApiKey(key: String) {
        context.dataStore.edit { it[KEY_API_KEY] = key }
    }

    suspend fun setUserId(id: String) {
        context.dataStore.edit { it[KEY_USER_ID] = id }
    }

    suspend fun setLastStation(id: String, name: String, url: String) {
        context.dataStore.edit {
            it[KEY_LAST_STATION_ID] = id
            it[KEY_LAST_STATION_NAME] = name
            it[KEY_LAST_STATION_URL] = url
        }
    }

    fun hasSeenAddTipFlow() = context.dataStore.data.map { it[KEY_HAS_SEEN_ADD_TIP] ?: false }

    suspend fun markAddTipSeen() {
        context.dataStore.edit { it[KEY_HAS_SEEN_ADD_TIP] = true }
    }

    // --- Key reminder ---

    fun keyPendingFlow(): Flow<Boolean> = context.dataStore.data.map { it[KEY_KEY_PENDING] ?: false }

    fun keyNudgeFlow(): Flow<Boolean> = context.dataStore.data.map { it[KEY_KEY_NUDGE] ?: false }

    /**
     * A silently created account: key, user id and the "not saved yet" flag in one
     * write, so an interrupted sign-up can never leave a key stored without the flag
     * that makes the app ask the user to save it.
     */
    suspend fun saveNewAccount(apiKey: String, userId: String) {
        context.dataStore.edit {
            it[KEY_API_KEY] = apiKey
            it[KEY_USER_ID] = userId
            it[KEY_KEY_PENDING] = true
        }
    }

    /** Only while the key is still unsaved — checked and written in one transaction. */
    suspend fun markKeyNudgeIfPending() {
        context.dataStore.edit { if (it[KEY_KEY_PENDING] == true) it[KEY_KEY_NUDGE] = true }
    }

    suspend fun clearKeyReminder() {
        context.dataStore.edit {
            it.remove(KEY_KEY_PENDING)
            it.remove(KEY_KEY_NUDGE)
        }
    }

    // --- Selected playlist ---

    suspend fun getSelectedPlaylistId(): String? =
        context.dataStore.data.map { it[KEY_SELECTED_PLAYLIST_ID] }.first()

    suspend fun setSelectedPlaylistId(id: String?) {
        context.dataStore.edit {
            if (id == null) it.remove(KEY_SELECTED_PLAYLIST_ID) else it[KEY_SELECTED_PLAYLIST_ID] = id
        }
    }

    // --- Offline cache ---

    suspend fun getCachedStations(): String =
        context.dataStore.data.map { it[KEY_CACHED_STATIONS] ?: "" }.first()

    suspend fun getCachedPlaylists(): String =
        context.dataStore.data.map { it[KEY_CACHED_PLAYLISTS] ?: "" }.first()

    suspend fun setCache(stationsJson: String, playlistsJson: String) {
        context.dataStore.edit {
            it[KEY_CACHED_STATIONS] = stationsJson
            it[KEY_CACHED_PLAYLISTS] = playlistsJson
        }
    }

    // --- Visualizer ---

    fun vizModeFlow(): Flow<String> =
        context.dataStore.data.map { it[KEY_VIZ_MODE] ?: "bars" }

    suspend fun setVizMode(mode: String) {
        context.dataStore.edit { it[KEY_VIZ_MODE] = mode }
    }

    // --- Streaming ---

    fun proxyStreamsFlow(): Flow<Boolean> =
        context.dataStore.data.map { it[KEY_PROXY_STREAMS] ?: false }

    suspend fun getProxyStreams(): Boolean = proxyStreamsFlow().first()

    suspend fun setProxyStreams(enabled: Boolean) {
        context.dataStore.edit { it[KEY_PROXY_STREAMS] = enabled }
    }

    fun usbDirectFlow(): Flow<Boolean> =
        context.dataStore.data.map { it[KEY_USB_DIRECT] ?: false }

    suspend fun setUsbDirect(enabled: Boolean) {
        context.dataStore.edit { it[KEY_USB_DIRECT] = enabled }
    }

    // --- Browse directory ---

    fun browseSortAzFlow(): Flow<Boolean> =
        context.dataStore.data.map { it[KEY_BROWSE_SORT_AZ] ?: false }

    suspend fun setBrowseSortAz(az: Boolean) {
        context.dataStore.edit { it[KEY_BROWSE_SORT_AZ] = az }
    }

    fun browseStationSortAzFlow(): Flow<Boolean> =
        context.dataStore.data.map { it[KEY_BROWSE_STATION_SORT_AZ] ?: false }

    suspend fun setBrowseStationSortAz(az: Boolean) {
        context.dataStore.edit { it[KEY_BROWSE_STATION_SORT_AZ] = az }
    }

    // --- Remote control ---

    /** 32 hex characters, which fits the server's `[A-Za-z0-9_-]{8,64}`. Created on first use. */
    suspend fun getOrCreateDeviceId(): String {
        var id = ""
        context.dataStore.edit { prefs ->
            id = prefs[KEY_DEVICE_ID] ?: UUID.randomUUID().toString().replace("-", "")
                .also { prefs[KEY_DEVICE_ID] = it }
        }
        return id
    }

    suspend fun getRemoteTarget(): String? =
        context.dataStore.data.map { it[KEY_REMOTE_TARGET] }.first()

    suspend fun setRemoteTarget(deviceId: String?) {
        context.dataStore.edit {
            if (deviceId == null) it.remove(KEY_REMOTE_TARGET) else it[KEY_REMOTE_TARGET] = deviceId
        }
    }

    suspend fun clear() {
        // Preserve viz/eq preferences across logout; only wipe account + cached account data.
        context.dataStore.edit {
            it.remove(KEY_API_KEY)
            it.remove(KEY_USER_ID)
            it.remove(KEY_LAST_STATION_ID)
            it.remove(KEY_LAST_STATION_NAME)
            it.remove(KEY_LAST_STATION_URL)
            it.remove(KEY_SELECTED_PLAYLIST_ID)
            it.remove(KEY_CACHED_STATIONS)
            it.remove(KEY_CACHED_PLAYLISTS)
            it.remove(KEY_KEY_PENDING)
            it.remove(KEY_KEY_NUDGE)
            it.remove(KEY_REMOTE_TARGET) // the devices belonged to the account just left
        }
    }
}
