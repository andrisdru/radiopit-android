package com.radiopit.data.api

import android.os.Handler
import android.os.Looper
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.radiopit.data.model.WebSocketEvent
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * @param apiKey sent next to [userId] in AUTH. A server that predates remote control only reads
 *   `userId` and ignores the extra field; a newer one verifies the key and answers `AUTH_OK` with a
 *   `protocol` number, which is what switches the remote-control features on.
 * @param onAuthenticated called with that `protocol` (0 when the server did not send one) on every
 *   `AUTH_OK`, including after each reconnect. Not called on the thread of the caller.
 * @param onDisconnected called when the connection drops on its own (the manager then reconnects);
 *   not called after [disconnect]. Not called on the thread of the caller.
 */
class WebSocketManager(
    private val serverUrl: String,
    private val userId: String,
    private val apiKey: String = "",
    private val onAuthenticated: (protocol: Int) -> Unit = {},
    private val onDisconnected: () -> Unit = {},
    private val onEvent: (WebSocketEvent) -> Unit
) {
    private val gson = Gson()
    private val handler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .addInterceptor(UserAgent.interceptor)
        .build()
    private var webSocket: WebSocket? = null
    // Written on OkHttp's threads and the main thread, read on both.
    @Volatile private var isConnected = false
    @Volatile private var shouldReconnect = true

    // True from AUTH_OK until the socket drops: before it the server has not accepted us yet, so a
    // frame sent in that window would be ignored without anyone being told.
    @Volatile private var authenticated = false

    // PING is only understood by a server speaking protocol 1; an older one would just ignore it,
    // but there is no reason to send it traffic it cannot use.
    private var heartbeatOn = false
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!heartbeatOn || !isConnected) return
            webSocket?.send(PING)
            handler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    fun connect() {
        val wsUrl = serverUrl
            .replace("https://", "wss://")
            .replace("http://", "ws://")
            .trimEnd('/')

        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
                val auth = mutableMapOf("type" to "AUTH", "userId" to userId)
                if (apiKey.isNotEmpty()) auth["apiKey"] = apiKey
                webSocket.send(gson.toJson(auth))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // After disconnect() nothing this socket still delivers may reach the callbacks: a
                // DEVICES or AUTH_OK queued from a replaced or logged-out connection would otherwise
                // repopulate state that was just cleared.
                if (!shouldReconnect) return
                try {
                    val json = gson.fromJson(text, JsonObject::class.java)
                    val type = json.get("type")?.asString ?: return
                    if (type == "AUTH_OK") {
                        val protocol = json.get("protocol")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                        authenticated = true
                        startHeartbeat(protocol)
                        onAuthenticated(protocol)
                    }
                    val payload = json.get("payload")
                    onEvent(WebSocketEvent(type, payload))
                } catch (e: Exception) {
                    // ignore malformed messages
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                dropped()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                dropped()
            }
        })
    }

    /** The socket is gone. Tells the owner once, unless it was the owner who closed it. */
    private fun dropped() {
        isConnected = false
        authenticated = false
        stopHeartbeat()
        if (shouldReconnect) onDisconnected()
        scheduleReconnect()
    }

    /**
     * Sends one text frame. False unless the server has accepted us (`AUTH_OK`) and the socket is
     * still open, so a caller can tell the user instead of the frame vanishing.
     */
    fun send(text: String): Boolean = authenticated && isConnected && webSocket?.send(text) == true

    private fun startHeartbeat(protocol: Int) {
        handler.post {
            handler.removeCallbacks(heartbeat)
            heartbeatOn = protocol >= 1
            if (heartbeatOn) handler.postDelayed(heartbeat, HEARTBEAT_MS)
        }
    }

    private fun stopHeartbeat() {
        handler.post {
            heartbeatOn = false
            handler.removeCallbacks(heartbeat)
        }
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        handler.postDelayed({
            if (shouldReconnect && !isConnected) {
                connect()
            }
        }, RECONNECT_DELAY_MS)
    }

    fun disconnect() {
        shouldReconnect = false
        heartbeatOn = false
        handler.removeCallbacks(heartbeat)
        webSocket?.close(1000, "Disconnect")
        webSocket = null
        isConnected = false
        authenticated = false
    }

    companion object {
        private const val RECONNECT_DELAY_MS = 5000L
        private const val HEARTBEAT_MS = 25_000L
        private const val PING = """{"type":"PING"}"""
    }
}
