package com.radiopit.data.util

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Optionally routes a stream through the web server's proxy, the same endpoints the web player
 * uses. Off by default; enabled from Settings.
 *
 * Useful when a station is unreachable directly — a blocked or geo-fenced origin, a server that
 * rejects the app's User-Agent, or a flaky endpoint the proxy already holds a warm connection to.
 *
 * Two endpoints, picked by stream type (see `web/server.js`):
 *  - `/proxy?url=`     — fan-out for plain ICY/Shoutcast streams. Requests upstream with
 *                        `Icy-MetaData: 0`, so proxied streams carry no in-band titles; the player
 *                        service polls the server-side ICY watcher instead.
 *  - `/hls-proxy?url=` — HLS. Fetches the playlist and rewrites every variant/segment URI to point
 *                        back at itself, so the whole stream travels through the proxy.
 *
 * Everything here is derived from the URL actually being played rather than from side-channel
 * metadata: a MediaItem's requestMetadata does not reliably survive the controller/session hop, so
 * the origin URL is recovered by decoding the proxy URL instead of being carried alongside it.
 */
object StreamProxy {

    const val HLS_MIME_TYPE = "application/x-mpegURL"

    private const val FAN_OUT_PATH = "/proxy?url="
    private const val HLS_PATH = "/hls-proxy?url="

    fun isHls(url: String): Boolean =
        url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    private fun isHttp(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun fanOutPrefix(webBaseUrl: String) = webBaseUrl.trimEnd('/') + FAN_OUT_PATH
    private fun hlsPrefix(webBaseUrl: String) = webBaseUrl.trimEnd('/') + HLS_PATH

    fun isProxied(webBaseUrl: String, url: String): Boolean =
        url.startsWith(fanOutPrefix(webBaseUrl)) || url.startsWith(hlsPrefix(webBaseUrl))

    /**
     * Idempotent: wrapping an already-proxied URL returns it unchanged. Playback goes through both
     * the ViewModel and the session's onAddMediaItems callback, and the second must not wrap what
     * the first already wrapped — that would proxy the stream through itself twice.
     */
    fun wrap(webBaseUrl: String, url: String): String {
        if (!isHttp(url) || isProxied(webBaseUrl, url)) return url
        val prefix = if (isHls(url)) hlsPrefix(webBaseUrl) else fanOutPrefix(webBaseUrl)
        return prefix + URLEncoder.encode(url, "UTF-8")
    }

    /** Convenience for call sites that hold the toggle state. */
    fun maybeWrap(enabled: Boolean, webBaseUrl: String, url: String): String =
        if (enabled) wrap(webBaseUrl, url) else url

    /**
     * MIME type to declare for the URL being played, or null to let ExoPlayer infer it.
     *
     * A proxied HLS URL ends in `/hls-proxy?url=…`, so there is no `.m3u8` in the path for
     * ExoPlayer to sniff — without this hint it picks the wrong source and the stream fails.
     */
    fun mimeTypeFor(webBaseUrl: String, playedUrl: String): String? =
        if (playedUrl.startsWith(hlsPrefix(webBaseUrl))) HLS_MIME_TYPE else null

    /**
     * The origin URL behind a fan-out proxy URL, or null if [playedUrl] is not one.
     *
     * This is what the server-side ICY watcher must be given: pointing it at the proxy URL makes it
     * connect to our own proxy, which serves no ICY metadata, so it would only ever report a null
     * title. Only the fan-out endpoint qualifies — HLS carries its metadata in-band.
     */
    fun originUrl(webBaseUrl: String, playedUrl: String): String? {
        val prefix = fanOutPrefix(webBaseUrl)
        if (!playedUrl.startsWith(prefix)) return null
        return runCatching { URLDecoder.decode(playedUrl.removePrefix(prefix), "UTF-8") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }
}
