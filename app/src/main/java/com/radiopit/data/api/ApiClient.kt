package com.radiopit.data.api

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

object ApiClient {

    private var currentBaseUrl: String = ""
    private var currentApiKey: String = ""
    private var service: ApiService? = null

    fun configure(baseUrl: String, apiKey: String) {
        val normalized = normalizeUrl(baseUrl)
        if (normalized != currentBaseUrl || apiKey != currentApiKey) {
            currentBaseUrl = normalized
            currentApiKey = apiKey
            service = null
        }
    }

    fun getService(): ApiService {
        return service ?: buildService(currentBaseUrl, currentApiKey).also { service = it }
    }

    /**
     * Build a temporary service for auth operations (generate/validate)
     * where the api key is passed per-request via @Header.
     */
    fun buildTempService(baseUrl: String): ApiService {
        return buildService(normalizeUrl(baseUrl), apiKey = "")
    }

    fun getBaseUrl(): String = currentBaseUrl

    private fun normalizeUrl(url: String): String =
        if (url.endsWith("/")) url else "$url/"

    private fun buildService(baseUrl: String, apiKey: String): ApiService {
        val logging = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.BASIC
        }
        val authInterceptor = Interceptor { chain ->
            val request = if (apiKey.isNotEmpty()) {
                chain.request().newBuilder()
                    .addHeader("x-api-key", apiKey)
                    .build()
            } else {
                chain.request()
            }
            chain.proceed(request)
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .addInterceptor(UserAgent.interceptor)
            .addInterceptor(logging)
            .build()

        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(ApiService::class.java)
    }
}
