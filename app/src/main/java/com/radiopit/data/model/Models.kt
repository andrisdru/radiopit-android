package com.radiopit.data.model

import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

data class Station(
    @SerializedName("_id") val id: String = "",
    val userId: String = "",
    val playlistId: String? = null,
    val name: String = "",
    val url: String = "",
    val iconUrl: String? = null,
    val order: Int = 0,
    /** What the stream is, from the catalogue or a player's measurement; all absent on older servers. */
    val codec: String? = null,
    val bitrate: Int? = null,
    val lossless: Boolean = false,
    /** `catalogue` | `stream`; null until either has filled the fields in. */
    val streamInfoSource: String? = null,
    val streamCheckedAt: String? = null
)

/** Response of the iTunes Search API, used for now-playing cover art. */
data class ITunesSearchResponse(
    val results: List<ITunesResult> = emptyList()
)

data class ITunesResult(
    @SerializedName("artworkUrl100") val artworkUrl100: String? = null
)

/** Response of `GET /api/icy-meta?url=` — the server-side StreamTitle watcher. */
data class IcyMeta(
    val title: String? = null,
    val stationName: String? = null,
    val bitrate: Int? = null,
    val format: String? = null
)

data class Playlist(
    @SerializedName("_id") val id: String = "",
    val userId: String = "",
    val name: String = "",
    val order: Int = 0,
    val isPublic: Boolean = false,
    val shareToken: String? = null
)

data class SharedPlaylistResponse(
    @SerializedName("_id") val id: String,
    val name: String,
    val stations: List<Station>
)

data class ImportPlaylistResponse(
    val playlist: Playlist,
    val stations: List<Station>
)

data class AuthResponse(
    val apiKey: String,
    val userId: String
)

data class ValidateResponse(
    val valid: Boolean,
    val userId: String? = null
)

data class CreateStationRequest(
    val name: String,
    val url: String,
    val playlistId: String? = null,
    val iconUrl: String? = null,
    /** Catalogue seeding on create; null (so omitted from the JSON) on edits and typed-in URLs. */
    val codec: String? = null,
    val bitrate: Int? = null,
    val lossless: Boolean? = null,
    /** True only for a station the first-run genre picker added; null (omitted) everywhere else. */
    val autoAdded: Boolean? = null
)

/** `PUT /api/stations/:id/stream-info` — what the player measured on a successful connect. */
data class StreamInfoRequest(
    val codec: String,
    val bitrate: Int?,
    val lossless: Boolean
)

data class CreatePlaylistRequest(
    val name: String
)

data class ReorderItem(val id: String, val order: Int)
data class ReorderRequest(val items: List<ReorderItem>)

data class SuccessResponse(val success: Boolean)

data class WebSocketEvent(
    val type: String,
    val payload: JsonElement?
)

/** A row in the account's server-backed song-history log (`backend/src/models/History.js`). */
data class HistoryEntry(
    @SerializedName("_id") val id: String = "",
    val stationId: String? = null,
    val stationName: String = "",
    val stationUrl: String = "",
    val title: String = "",
    val artworkUrl: String? = null,
    val playedAt: String = "",
    val source: String = "web"
)

data class CreateHistoryEntryRequest(
    val stationId: String?,
    val stationName: String,
    val stationUrl: String,
    val title: String,
    val source: String = "android"
)

data class UpdateHistoryArtRequest(val artworkUrl: String)

/**
 * `POST /api/history/cast-ticket` — a short-lived credential handed to the Cast receiver so the TV
 * records song history itself and keeps going after the app is closed. It can only add history
 * rows; the account's apiKey never leaves the phone.
 */
data class CastTicketResponse(val ticket: String = "", val expiresAt: String = "")

/**
 * Subset of `GET/PUT /api/user/settings` — only the field Android reads or writes. `vizMode` and
 * `theme` stay Android-local DataStore prefs; Gson silently ignores the fields it doesn't know
 * about on the response, and the PUT body below only ever sends this one field, which the
 * backend's partial-merge handler accepts without touching the other two.
 */
data class UserSettingsResponse(val saveHistory: Boolean = true)

data class UpdateSaveHistoryRequest(val saveHistory: Boolean)

data class RadioBrowserCategory(
    val name: String = "",
    @SerializedName("stationcount") val stationCount: Int = 0,
    /** Countries only: the ISO 3166-1 alpha-2 code the search sends as `countrycode`. */
    @SerializedName("iso_3166_1") val isoCode: String = ""
)

/**
 * One record of the `/json` directory (radio-browser's own shape, 37 fields; only the ones the app
 * shows are mapped). Every field has a default, so a field the directory leaves out reads as "not known".
 */
data class RadioBrowserStation(
    @SerializedName("stationuuid") val id: String = "",
    val name: String = "",
    @SerializedName("url_resolved") val urlResolved: String = "",
    val url: String = "",
    val country: String = "",
    val language: String = "",
    @SerializedName("tags") val tags: String = "",
    val codec: String = "",
    val bitrate: Int = 0,
    val votes: Int = 0,
    val favicon: String = "",
    // Shown in the result's details panel. Community-submitted text: never trusted as a link
    // without `safeHomepage()`.
    // Nullable: Gson writes an explicit JSON null straight into the field, past Kotlin's types.
    @SerializedName("homepage") val homepage: String? = null,
    @SerializedName("countrycode") val countryCode: String? = null,
    @SerializedName("state") val state: String? = null,
    /** 1 when the stream is HLS. */
    @SerializedName("hls") val hls: Int = 0,
    /** Plays in the last 24 hours, not an all-time total. */
    @SerializedName("clickcount") val clickCount: Int = 0,
    /** 1 = the directory's last check found it working, 0 = failed, -1 = not reported. */
    @SerializedName("lastcheckok") val lastCheckOk: Int = -1,
    // _iso8601: radio-browser has no "lastchecktime_iso" (checked against the live /json, 2026-12-01).
    @SerializedName("lastchecktime_iso8601") val lastCheckTimeIso: String? = null,
    // Only in an Ask AI answer: why the model picked it, and
    // whether it came from the directory ("catalogue") or was found on the web ("web", its stream
    // checked by the server). Model-written text: shown as plain text, never as a link.
    @SerializedName("ai_why") val aiWhy: String? = null,
    @SerializedName("ai_source") val aiSource: String? = null
)

// --- Feedback (backend/src/routes/feedback.js) ---

/** Whether to ask this account what it thinks of RadioPit, and in what words. */
data class FeedbackPrompt(
    @SerializedName("show") val show: Boolean = false,
    @SerializedName("title") val title: String = "",
    @SerializedName("text") val text: String = ""
)

data class FeedbackAnswerRequest(
    /** shown | never */
    @SerializedName("answer") val answer: String
)

data class SendFeedbackRequest(
    @SerializedName("text") val text: String,
    @SerializedName("email") val email: String,
    @SerializedName("app") val app: String,
    @SerializedName("version") val version: String,
    /** card | menu */
    @SerializedName("via") val via: String
)

// --- Remote control (controller side; protocol in backend/src/lib/remote.js) ---

/**
 * What a player last reported about itself. Every field but [state] can be absent, and the server
 * replaces the whole object on each report, so a missing field means "not reported", not "keep the
 * old value".
 */
data class RemoteDeviceState(
    @SerializedName("stationId") val stationId: String? = null,
    /** playing | paused | stopped | connecting | error */
    @SerializedName("state") val state: String? = null,
    /** 0..100; the server accepts any number in that range, so not an Int. */
    @SerializedName("volume") val volume: Double? = null,
    @SerializedName("output") val output: String? = null,
    /** bitperfect | normal */
    @SerializedName("mode") val mode: String? = null
)

/** One entry of the `DEVICES` list: a device this account has online. */
data class RemoteDevice(
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("name") val name: String = "",
    /** web | android | headless */
    @SerializedName("kind") val kind: String = "",
    @SerializedName("canPlay") val canPlay: Boolean = false,
    @SerializedName("state") val state: RemoteDeviceState? = null
)
