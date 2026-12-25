package com.radiopit.data.api

import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * iTunes Search API — used only to look up cover art for the current song title, the same source
 * the web player uses (`fetchArtwork` in app.js). No key or account required.
 */
object ITunesApiClient {

    private const val BASE_URL = "https://itunes.apple.com/"

    private val client = OkHttpClient.Builder()
        .addInterceptor(UserAgent.interceptor)
        .build()

    val service: ITunesApiService by lazy {
        Retrofit.Builder()
            .baseUrl(BASE_URL)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ITunesApiService::class.java)
    }
}
