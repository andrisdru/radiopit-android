package com.radiopit.data.api

import com.radiopit.BuildConfig
import okhttp3.Interceptor

/**
 * Every RadioPit HTTP/WebSocket client sets this as its User-Agent, so a server log line answers
 * "which app version made this request" instead of showing OkHttp's bare default. The OkHttp
 * version stays in the string too, appended rather than replaced — worth keeping for whoever is
 * debugging a networking issue from the logs.
 */
object UserAgent {
    val value = "RadioPit-Android/${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) okhttp/${okhttp3.OkHttp.VERSION}"

    val interceptor = Interceptor { chain ->
        chain.proceed(chain.request().newBuilder().header("User-Agent", value).build())
    }
}
