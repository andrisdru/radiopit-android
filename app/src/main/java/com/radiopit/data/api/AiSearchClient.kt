package com.radiopit.data.api

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.radiopit.data.model.RadioBrowserStation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One thing an Ask AI run reports, in order: any number of [Progress], then one [Result] or [Failed]. */
sealed interface AiEvent {
    data class Progress(val text: String) : AiEvent

    /** [message] is only ever ours or a short note explaining an empty list; shown when [picks] is empty. */
    data class Result(val picks: List<RadioBrowserStation>, val message: String) : AiEvent

    data class Failed(val message: String) : AiEvent
}

/**
 * The body of `POST api/ai-search`. [web] and [max] are left out unless a caller narrows the run:
 * `web = false` keeps it to the catalogue, [max] asks for that many picks (the server caps it).
 */
internal fun aiRequestBody(query: String, web: Boolean? = null, max: Int? = null) = JsonObject().apply {
    addProperty("query", query.take(AiSearchClient.MAX_QUERY))
    // Which app asked, for the server's audit log; self-reported.
    addProperty("client", "android")
    if (web != null) addProperty("web", web)
    if (max != null) addProperty("max", max)
}

/**
 * Ask AI: a sentence in, a handful of stations out (`POST api/ai-search`;
 * the web player's tab is the other client). The answer is Server-Sent Events, which
 * Retrofit cannot stream, so this talks OkHttp directly.
 *
 * Cancelling the collector of [ask] cancels the HTTP call, and that is what makes the server stop
 * calling the model: a run nobody is waiting for must not keep costing money. Callers therefore
 * cancel on leaving the tab or the screen.
 *
 * Everything in a pick that the model wrote (`aiWhy`, a web station's name) is untrusted text: the
 * UI shows it as plain text only. The server has already checked each pick (catalogue picks re-read
 * from the database, web picks probed), so none of that is repeated here.
 */
object AiSearchClient {

    /** The server refuses anything longer, so the text field stops at the same number. */
    const val MAX_QUERY = 200

    private const val NETWORK_ERROR = "Could not reach the server. Check your connection and try again."
    private const val CUT_OFF_ERROR = "The answer was cut off. Please try again."
    private const val GENERIC_ERROR = "AI search is not available right now. Please try again later."

    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val gson = Gson()

    // The server pings every 15 s and ends every run within 60 s, so a 45 s silence is a dead
    // connection and 90 s is more than any run may take.
    private val client = OkHttpClient.Builder()
        .addInterceptor(UserAgent.interceptor)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    // What /status said for one server, kept for the process: it only changes when the owner flips
    // a switch, and the tab is not worth a request every time Add Station opens. A failed check is
    // not kept, so the next open retries.
    @Volatile
    private var statusFor: Pair<String, Boolean>? = null

    /** Whether this server has Ask AI on; null when it could not be asked. Needs no account. */
    suspend fun isEnabled(baseUrl: String): Boolean? {
        val base = normalize(baseUrl)
        statusFor?.let { if (it.first == base) return it.second }
        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder().url(base + "api/ai-search/status").get().build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val enabled = JsonParser.parseString(response.body?.string().orEmpty())
                        .asJsonObject.get("enabled")?.asBoolean == true
                    statusFor = base to enabled
                    enabled
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Runs one search. Collect it in the scope that should own the run; cancelling stops the call. */
    fun ask(
        baseUrl: String,
        apiKey: String,
        query: String,
        web: Boolean? = null,
        max: Int? = null
    ): Flow<AiEvent> = callbackFlow {
        val body = aiRequestBody(query, web, max).toString().toRequestBody(JSON)
        val request = Request.Builder()
            .url(normalize(baseUrl) + "api/ai-search")
            .header("x-api-key", apiKey)
            .header("Accept", "text/event-stream")
            // No gzip: a compressing proxy may hold events back until its buffer fills, and these
            // are a few hundred bytes each. (Setting it also turns off OkHttp's own unzipping.)
            .header("Accept-Encoding", "identity")
            .post(body)
            .build()
        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!call.isCanceled()) trySend(AiEvent.Failed(NETWORK_ERROR))
                close()
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    try {
                        if (!response.isSuccessful) {
                            trySend(AiEvent.Failed(refusalText(response)))
                        } else {
                            val source = response.body?.source()
                            val finished = source != null && readEvents(source) { trySend(it) }
                            if (!finished && !call.isCanceled()) trySend(AiEvent.Failed(CUT_OFF_ERROR))
                        }
                    } catch (e: IOException) {
                        if (!call.isCanceled()) trySend(AiEvent.Failed(NETWORK_ERROR))
                    } catch (e: Exception) {
                        // Anything else (a malformed pick, say) must not escape onto OkHttp's
                        // dispatcher thread, where it would crash the app and leave the flow open.
                        if (!call.isCanceled()) trySend(AiEvent.Failed(GENERIC_ERROR))
                    } finally {
                        close()
                    }
                }
            }
        })
        awaitClose { call.cancel() }
    }

    /** Reads events until the run's last one; true when it got that last one (a result or an error). */
    private fun readEvents(source: BufferedSource, emit: (AiEvent) -> Unit): Boolean {
        var event = ""
        val data = StringBuilder()
        while (true) {
            val line = source.readUtf8Line() ?: return false
            when {
                line.isEmpty() -> {
                    val last = dispatch(event, data.toString(), emit)
                    event = ""
                    data.setLength(0)
                    if (last) return true
                }
                line.startsWith(":") -> Unit // the 15 s keep-alive comment
                line.startsWith("event:") -> event = line.substring(6).trim()
                line.startsWith("data:") -> {
                    if (data.isNotEmpty()) data.append('\n')
                    data.append(line.substring(5).trim())
                }
            }
        }
    }

    /** Handles one complete event; true when it ends the run. */
    private fun dispatch(event: String, data: String, emit: (AiEvent) -> Unit): Boolean {
        if (event.isEmpty() || data.isEmpty()) return false
        val json = try {
            JsonParser.parseString(data).asJsonObject
        } catch (_: Exception) {
            return false
        }
        when (event) {
            "progress" -> json.get("text")?.takeIf { it.isJsonPrimitive }?.asString
                ?.let { emit(AiEvent.Progress(it)) }
            "result" -> {
                emit(AiEvent.Result(parsePicks(json), json.get("message")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()))
                return true
            }
            "error" -> {
                emit(AiEvent.Failed(fixedText(json) ?: GENERIC_ERROR))
                return true
            }
        }
        return false
    }

    private fun parsePicks(json: JsonObject): List<RadioBrowserStation> {
        val array = json.get("picks")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            try {
                val pick = gson.fromJson(element, RadioBrowserStation::class.java) ?: return@mapNotNull null
                val stream = pick.urlResolved.ifBlank { pick.url }
                if (stream.isBlank()) return@mapNotNull null
                // A station found on the web has no directory id, and the screen keys its rows and
                // its preview on one, so it gets a stand-in made from its stream address.
                pick.copy(
                    id = pick.id.ifBlank { "web:$stream" },
                    aiWhy = pick.aiWhy?.trim()?.take(300)
                )
            } catch (_: Exception) {
                // One bad pick (Gson writes a JSON null past Kotlin's non-null Strings, so a
                // null url_resolved throws here) costs that pick, not the whole answer.
                null
            }
        }
    }

    /** A refusal before the stream starts is JSON `{ error, code }` whose `error` is the server's own fixed text. */
    private fun refusalText(response: Response): String {
        val json = try {
            JsonParser.parseString(response.body?.string().orEmpty()).asJsonObject
        } catch (_: Exception) {
            null
        }
        return json?.let { fixedText(it) } ?: when (response.code) {
            401 -> "Your account could not be checked. Restart the app and try again."
            else -> GENERIC_ERROR
        }
    }

    private fun fixedText(json: JsonObject): String? =
        json.get("error")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }?.take(200)

    private fun normalize(url: String) = if (url.endsWith("/")) url else "$url/"
}
