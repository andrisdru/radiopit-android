package com.radiopit.data.repository

import com.radiopit.BuildConfig
import com.radiopit.data.api.ApiClient
import com.radiopit.data.api.ITunesApiClient
import com.radiopit.data.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class RadioRepository {

    private fun service() = ApiClient.getService()

    suspend fun getPlaylists(): Result<List<Playlist>> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().getPlaylists()
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun createPlaylist(body: CreatePlaylistRequest): Result<Playlist> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().createPlaylist(body)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun updatePlaylist(id: String, body: CreatePlaylistRequest): Result<Playlist> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().updatePlaylist(id, body)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun deletePlaylist(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().deletePlaylist(id)
            if (!response.isSuccessful) error("Server error: ${response.code()}")
        }
    }

    suspend fun reorderPlaylists(body: ReorderRequest): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().reorderPlaylists(body)
            if (!response.isSuccessful) error("Server error: ${response.code()}")
        }
    }

    /**
     * Cover art for a now-playing title, via the iTunes Search API — the same lookup the web player
     * does in `fetchArtwork`. Returns null when nothing matches, which is common for talk radio,
     * jingles and station idents.
     *
     * The query shaping matches the web player: the "Artist - Title" separator becomes a space, and
     * the term is capped at 80 characters, since long titles with extra annotations rarely match.
     */
    suspend fun getArtworkForTitle(title: String): Result<String?> = withContext(Dispatchers.IO) {
        runCatching {
            val term = title.replace(" - ", " ").take(80)
            val response = ITunesApiClient.service.search(term)
            if (!response.isSuccessful) error("Server error: ${response.code()}")
            // 600x600 rather than the web player's 300: the same URL feeds the full-screen Now
            // Playing art, where 300 is visibly soft on a tablet or car head unit. Every smaller
            // slot (player bar, widget, notification) downscales it and costs one ~80 KB fetch
            // per track.
            response.body()?.results?.firstOrNull()?.artworkUrl100
                ?.replace("100x100bb", "600x600bb")
        }
    }

    suspend fun getIcyMeta(url: String): Result<IcyMeta> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().getIcyMeta(url)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun getStations(): Result<List<Station>> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().getStations()
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun createStation(body: CreateStationRequest): Result<Station> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().createStation(body)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun updateStation(id: String, body: CreateStationRequest): Result<Station> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().updateStation(id, body)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun updateStreamInfo(id: String, body: StreamInfoRequest): Result<Station> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().updateStreamInfo(id, body)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun deleteStation(id: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().deleteStation(id)
            if (!response.isSuccessful) error("Server error: ${response.code()}")
        }
    }

    suspend fun reorderStations(body: ReorderRequest): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().reorderStations(body)
            if (!response.isSuccessful) error("Server error: ${response.code()}")
        }
    }

    suspend fun togglePlaylistShare(id: String): Result<Playlist> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().togglePlaylistShare(id)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun getSharedPlaylist(shareToken: String): Result<SharedPlaylistResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().getSharedPlaylist(shareToken)
            if (response.isSuccessful) response.body()!!
            else error("Playlist not found or not public")
        }
    }

    suspend fun importPlaylist(shareToken: String): Result<ImportPlaylistResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().importPlaylist(shareToken)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun getHistory(): Result<List<HistoryEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().getHistory()
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun createHistoryEntry(body: CreateHistoryEntryRequest): Result<HistoryEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().createHistoryEntry(body)
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun createCastTicket(): Result<CastTicketResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().createCastTicket()
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun updateHistoryArt(id: String, artworkUrl: String): Result<HistoryEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().updateHistoryArt(id, UpdateHistoryArtRequest(artworkUrl))
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun clearHistory(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().clearHistory()
            if (!response.isSuccessful) error("Server error: ${response.code()}")
        }
    }

    suspend fun getUserSettings(): Result<UserSettingsResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().getUserSettings()
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun updateSaveHistory(enabled: Boolean): Result<UserSettingsResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().updateUserSettings(UpdateSaveHistoryRequest(enabled))
            if (response.isSuccessful) response.body()!!
            else error("Server error: ${response.code()}")
        }
    }

    suspend fun getFeedbackPrompt(): Result<FeedbackPrompt> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().getFeedbackPrompt(APP)
            response.body().takeIf { response.isSuccessful } ?: error("Server error: ${response.code()}")
        }
    }

    suspend fun answerFeedbackPrompt(answer: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val response = service().answerFeedbackPrompt(FeedbackAnswerRequest(answer))
            if (!response.isSuccessful) error("Server error: ${response.code()}")
        }
    }

    /** A failure's message is what to tell the person who wrote it. */
    suspend fun sendFeedback(text: String, email: String, via: String): Result<Unit> = withContext(Dispatchers.IO) {
        val problem = runCatching {
            val response = service().sendFeedback(SendFeedbackRequest(text, email, APP, BuildConfig.VERSION_NAME, via))
            when (response.code()) {
                in 200..299 -> null
                // The server's own words for what can be put right: a wrong address, too many today.
                400, 429 -> JSONObject(response.errorBody()!!.string()).getString("error")
                else -> SEND_FAILED
            }
        }.getOrDefault(SEND_FAILED)
        if (problem == null) Result.success(Unit) else Result.failure(IllegalStateException(problem))
    }

    private companion object {
        /** This app's name in the feedback calls. */
        const val APP = "android"
        const val SEND_FAILED = "That did not go through. Please try again, or write to contact@radiopit.fm."
    }
}
