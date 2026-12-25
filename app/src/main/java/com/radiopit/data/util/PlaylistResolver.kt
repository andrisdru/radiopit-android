package com.radiopit.data.util

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Socket
import java.net.URL
import java.util.concurrent.TimeUnit

object PlaylistResolver {

    data class ResolvedStream(val url: String, val mimeType: String, val isCmaf: Boolean = false, val isRawAac: Boolean = false)

    suspend fun resolve(url: String): String = resolveStream(url).url

    suspend fun resolveStream(url: String): ResolvedStream = withContext(Dispatchers.IO) {
        try {
            resolveInternal(url)
        } catch (e: Exception) {
            Log.w("PlaylistResolver", "resolve failed for $url: ${e::class.simpleName}: ${e.message}")
            ResolvedStream(url, guessMimeType(url))
        }
    }

    private fun guessMimeType(url: String): String {
        val ext = url.substringBefore('?').substringAfterLast('.').lowercase()
        return when (ext) {
            "m3u8" -> "application/x-mpegURL"
            "mpd" -> "application/dash+xml"
            "aac" -> "audio/aac"
            "ogg", "oga" -> "audio/ogg"
            else -> "audio/mpeg"
        }
    }

    private fun resolveInternal(url: String, depth: Int = 0): ResolvedStream {
        val (contentType, body, finalUrl) = fetchContent(url)
        val ext = finalUrl.substringBefore('?').substringAfterLast('.').lowercase()
        val bodyTrimmed = body.trimStart()

        Log.d("PlaylistResolver", "url=$url finalUrl=$finalUrl contentType=$contentType bodySnippet=${body.take(120).replace("\n", "\\n")}")

        // Detect format by content-type, extension, or body content
        val isPls = contentType.contains("scpls") || ext == "pls" ||
                bodyTrimmed.startsWith("[playlist]", ignoreCase = true)
        val isM3u8 = ext == "m3u8" || contentType.contains("mpegurl", ignoreCase = true)
        val isM3u = !isM3u8 && (ext == "m3u" ||
                bodyTrimmed.startsWith("#extm3u", ignoreCase = true))
        val isAsx = contentType.contains("ms-asf") || ext == "asx"
        val isXspf = contentType.contains("xspf") || ext == "xspf"
        // An HTML response means we hit a status/directory page (Icecast root, SHOUTcast listen page, etc.)
        val isHtml = contentType.contains("text/html", ignoreCase = true) ||
                (contentType.isEmpty() && bodyTrimmed.startsWith("<"))

        fun mimeFromContentType(): String = when {
            contentType.contains("aac", ignoreCase = true) -> "audio/aac"
            contentType.contains("ogg", ignoreCase = true) -> "audio/ogg"
            contentType.contains("dash+xml", ignoreCase = true) -> "application/dash+xml"
            else -> "audio/mpeg"
        }

        val result = when {
            isPls -> {
                val parsed = parsePls(body) ?: finalUrl
                if (depth < 2 && parsed != url) resolveInternal(parsed, depth + 1)
                else ResolvedStream(parsed, "audio/mpeg")
            }
            isM3u8 -> {
                // If this is an HLS master playlist, resolve to the first variant (media playlist)
                // to detect the segment format (fMP4/CMAF vs raw AAC vs TS).
                val variant = if (body.contains("#EXT-X-STREAM-INF") && depth < 2)
                    firstVariantUrl(body, finalUrl) else null
                // Guard against self-referential master playlists (variant == same URL)
                if (variant != null && variant != finalUrl) resolveInternal(variant, depth + 1)
                else {
                    val hasCmaf = body.contains("#EXT-X-MAP")
                    val hasRawAac = !hasCmaf && body.lines().any { line ->
                        line.trim().let { it.isNotEmpty() && !it.startsWith('#') && it.endsWith(".aac", ignoreCase = true) }
                    }
                    ResolvedStream(finalUrl, "application/x-mpegURL", isCmaf = hasCmaf, isRawAac = hasRawAac)
                }
            }
            isM3u -> {
                if (body.contains("#EXT-X-")) {
                    val variant = if (body.contains("#EXT-X-STREAM-INF") && depth < 2)
                        firstVariantUrl(body, finalUrl) else null
                    if (variant != null) resolveInternal(variant, depth + 1)
                    else {
                        val hasCmaf = body.contains("#EXT-X-MAP")
                        val hasRawAac = !hasCmaf && body.lines().any { line ->
                            line.trim().let { it.isNotEmpty() && !it.startsWith('#') && it.endsWith(".aac", ignoreCase = true) }
                        }
                        ResolvedStream(finalUrl, "application/x-mpegURL", isCmaf = hasCmaf, isRawAac = hasRawAac)
                    }
                } else {
                    val parsed = parseM3u(body) ?: finalUrl
                    if (depth < 2 && parsed != url) resolveInternal(parsed, depth + 1)
                    else ResolvedStream(parsed, "audio/mpeg")
                }
            }
            isAsx -> {
                val parsed = parseAsx(body) ?: finalUrl
                if (depth < 2 && parsed != url) resolveInternal(parsed, depth + 1)
                else ResolvedStream(parsed, "audio/mpeg")
            }
            isXspf -> {
                val parsed = parseXspf(body) ?: finalUrl
                if (depth < 2 && parsed != url) resolveInternal(parsed, depth + 1)
                else ResolvedStream(parsed, "audio/mpeg")
            }
            isHtml -> {
                val shoutcastUrl = url.trimEnd('/') + "/;"
                Log.d("PlaylistResolver", "HTML page detected, trying SHOUTcast bypass: $shoutcastUrl")
                ResolvedStream(shoutcastUrl, "audio/mpeg")
            }
            else -> ResolvedStream(finalUrl, mimeFromContentType())
        }

        Log.d("PlaylistResolver", "resolved -> ${result.url} (${result.mimeType})")
        return result
    }

    private data class FetchResult(val contentType: String, val body: String, val finalUrl: String)

    // Playlist files are tiny; cap read to avoid OOM when URL points to a live audio stream
    private val MAX_BODY_CHARS = 65_536 // 64 KB

    private fun readLimited(reader: java.io.Reader): String {
        val buf = CharArray(MAX_BODY_CHARS)
        val n = reader.read(buf)
        return if (n <= 0) "" else String(buf, 0, n)
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun fetchContent(urlStr: String): FetchResult {
        // OkHttp handles HTTPS, redirects, AND "ICY 200 OK" SHOUTcast responses natively.
        try {
            val request = Request.Builder()
                .url(urlStr)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36")
                .build()
            val response = httpClient.newCall(request).execute()
            val contentType = response.header("Content-Type") ?: ""
            val finalUrl = response.request.url.toString()
            val body = response.body?.charStream()?.let { readLimited(it) } ?: ""
            response.close()
            Log.d("PlaylistResolver", "OkHttp ok: contentType=$contentType finalUrl=$finalUrl bodySnippet=${body.take(80)}")
            return FetchResult(contentType, body, finalUrl)
        } catch (e: Exception) {
            Log.w("PlaylistResolver", "OkHttp failed: ${e::class.simpleName}: ${e.message}")
        }

        // Last resort: raw TCP socket (for servers OkHttp still can't handle)
        return fetchViaSocket(urlStr)
    }

    private fun fetchViaSocket(urlStr: String, redirectsLeft: Int = 3): FetchResult {
        val url = URL(urlStr)
        val host = url.host
        val port = if (url.port == -1) 80 else url.port
        val path = url.path.ifEmpty { "/" } + if (url.query != null) "?${url.query}" else ""

        val socket = Socket()
        socket.connect(java.net.InetSocketAddress(host, port), 10_000) // explicit connect timeout
        socket.soTimeout = 10_000

        socket.use {
            val out = socket.getOutputStream().bufferedWriter()
            out.write("GET $path HTTP/1.0\r\n")
            out.write("Host: $host\r\n")
            out.write("User-Agent: Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36\r\n")
            out.write("Icy-MetaData: 1\r\n")
            out.write("Connection: close\r\n")
            out.write("\r\n")
            out.flush()

            val reader = socket.getInputStream().bufferedReader()

            // Read status line and headers
            val statusLine = reader.readLine() ?: return FetchResult("", "", urlStr)
            // ICY 200 OK = SHOUTcast stream served directly; treat as audio, no body to parse
            if (statusLine.startsWith("ICY ", ignoreCase = true)) {
                Log.d("PlaylistResolver", "ICY response detected at $urlStr — treating as direct stream")
                return FetchResult("audio/mpeg", "", urlStr)
            }
            var contentType = ""
            var location = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                when {
                    line.startsWith("Content-Type:", ignoreCase = true) ->
                        contentType = line.substringAfter(":").trim()
                    line.startsWith("Location:", ignoreCase = true) ->
                        location = line.substringAfter(":").trim()
                }
            }

            // Follow redirects (3xx)
            val statusCode = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 200
            if (statusCode in 300..399 && location.isNotEmpty() && redirectsLeft > 0) {
                return fetchViaSocket(location, redirectsLeft - 1)
            }

            val body = readLimited(reader)
            return FetchResult(contentType, body, urlStr)
        }
    }

    // Returns the first variant stream URL from an HLS master playlist body,
    // resolved to an absolute URL against baseUrl.
    private fun firstVariantUrl(body: String, baseUrl: String): String? {
        val relative = body.lines().map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return null
        if (relative.startsWith("http://") || relative.startsWith("https://")) return relative
        // Resolve relative URL: take everything up to and including the last '/' of baseUrl
        val base = baseUrl.substringBeforeLast('/')
        return "$base/$relative"
    }

    private fun parsePls(content: String): String? {
        content.lines().forEach { line ->
            if (line.startsWith("File1=", ignoreCase = true))
                return line.substring(6).trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun parseM3u(content: String): String? {
        content.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#"))
                return trimmed
        }
        return null
    }

    private fun parseAsx(content: String): String? =
        Regex("""<ref\s+href\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
            .find(content)?.groupValues?.get(1)

    private fun parseXspf(content: String): String? =
        Regex("""<location>\s*([^<]+)\s*</location>""", RegexOption.IGNORE_CASE)
            .find(content)?.groupValues?.get(1)?.trim()
}
