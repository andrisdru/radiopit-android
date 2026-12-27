package com.radiopit.data.api

import com.radiopit.data.model.*
import retrofit2.Response
import retrofit2.http.*

interface ApiService {

    @POST("api/auth/generate")
    suspend fun generateApiKey(): Response<AuthResponse>

    @GET("api/auth/validate")
    suspend fun validateApiKey(@Header("x-api-key") apiKey: String): Response<ValidateResponse>

    @GET("api/playlists")
    suspend fun getPlaylists(): Response<List<Playlist>>

    @POST("api/playlists")
    suspend fun createPlaylist(@Body body: CreatePlaylistRequest): Response<Playlist>

    @PUT("api/playlists/reorder")
    suspend fun reorderPlaylists(@Body body: ReorderRequest): Response<SuccessResponse>

    @PUT("api/playlists/{id}")
    suspend fun updatePlaylist(@Path("id") id: String, @Body body: CreatePlaylistRequest): Response<Playlist>

    @DELETE("api/playlists/{id}")
    suspend fun deletePlaylist(@Path("id") id: String): Response<SuccessResponse>

    @PUT("api/playlists/{id}/share")
    suspend fun togglePlaylistShare(@Path("id") id: String): Response<Playlist>

    @GET("api/playlists/public/{shareToken}")
    suspend fun getSharedPlaylist(@Path("shareToken") shareToken: String): Response<SharedPlaylistResponse>

    @POST("api/playlists/import/{shareToken}")
    suspend fun importPlaylist(@Path("shareToken") shareToken: String): Response<ImportPlaylistResponse>

    /**
     * Server-side ICY watcher (`backend/src/routes/icymeta.js`). Takes the station's own URL — not
     * a proxied one — and reports whatever StreamTitle its own connection to the origin last saw.
     */
    @GET("api/icy-meta")
    suspend fun getIcyMeta(@Query("url") url: String): Response<IcyMeta>

    @GET("api/stations")
    suspend fun getStations(): Response<List<Station>>

    @POST("api/stations")
    suspend fun createStation(@Body body: CreateStationRequest): Response<Station>

    @PUT("api/stations/reorder")
    suspend fun reorderStations(@Body body: ReorderRequest): Response<SuccessResponse>

    @PUT("api/stations/{id}")
    suspend fun updateStation(@Path("id") id: String, @Body body: CreateStationRequest): Response<Station>

    @PUT("api/stations/{id}/stream-info")
    suspend fun updateStreamInfo(@Path("id") id: String, @Body body: StreamInfoRequest): Response<Station>

    @DELETE("api/stations/{id}")
    suspend fun deleteStation(@Path("id") id: String): Response<SuccessResponse>

    @GET("api/history")
    suspend fun getHistory(): Response<List<HistoryEntry>>

    @POST("api/history")
    suspend fun createHistoryEntry(@Body body: CreateHistoryEntryRequest): Response<HistoryEntry>

    @POST("api/history/cast-ticket")
    suspend fun createCastTicket(): Response<CastTicketResponse>

    @PATCH("api/history/{id}/art")
    suspend fun updateHistoryArt(@Path("id") id: String, @Body body: UpdateHistoryArtRequest): Response<HistoryEntry>

    @DELETE("api/history")
    suspend fun clearHistory(): Response<SuccessResponse>

    @GET("api/user/settings")
    suspend fun getUserSettings(): Response<UserSettingsResponse>

    @PUT("api/user/settings")
    suspend fun updateUserSettings(@Body body: UpdateSaveHistoryRequest): Response<UserSettingsResponse>

    @GET("api/feedback/prompt")
    suspend fun getFeedbackPrompt(@Query("app") app: String): Response<FeedbackPrompt>

    @POST("api/feedback/prompt")
    suspend fun answerFeedbackPrompt(@Body body: FeedbackAnswerRequest): Response<Unit>

    @POST("api/feedback")
    suspend fun sendFeedback(@Body body: SendFeedbackRequest): Response<Unit>
}
