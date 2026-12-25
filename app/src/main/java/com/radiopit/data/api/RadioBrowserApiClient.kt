package com.radiopit.data.api

import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * Client for the station directory.
 *
 * Points at RadioPit's own mirror of the radio-browser catalogue, which is
 * synced nightly and served from the same host as the rest of the API under
 * /json. Every path and query parameter in [RadioBrowserApiService] is
 * radio-browser's own, so the switch needed no change to the service interface,
 * the models, or any screen. What it buys: no rate limit, no dependency on a
 * volunteer-run mirror being up, and station logos served from our host instead
 * of thousands of third-party ones.
 *
 * Note on the move from the old directory host: builds already in
 * users' hands have the old host compiled in and keep calling
 * de1.api.radio-browser.info forever, exactly as pre-migration builds keep
 * calling the legacy API host. Nothing breaks — they simply do not benefit.
 */
object RadioBrowserApiClient {

    // Matches R.string.server_url. Overridden by [configure] once a Context is
    // available, so a custom server setting moves the directory with it.
    private const val DEFAULT_BASE_URL = "https://api.radiopit.fm/"

    @Volatile
    private var currentBaseUrl: String = DEFAULT_BASE_URL

    /** The directory host in use; part of any cache key for directory answers. */
    val baseUrl: String get() = currentBaseUrl

    private val client = OkHttpClient.Builder()
        .addInterceptor(UserAgent.interceptor)
        .build()

    @Volatile
    private var cached: RadioBrowserApiService? = null

    /** Point the directory at [baseUrl]; safe to call repeatedly. */
    fun configure(baseUrl: String) {
        val normalized = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        if (normalized != currentBaseUrl) {
            currentBaseUrl = normalized
            cached = null
        }
    }

    val service: RadioBrowserApiService
        get() = cached ?: buildService().also { cached = it }

    private fun buildService(): RadioBrowserApiService =
        Retrofit.Builder()
            .baseUrl(currentBaseUrl)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(RadioBrowserApiService::class.java)
}
