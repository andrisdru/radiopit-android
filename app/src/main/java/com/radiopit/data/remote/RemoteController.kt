package com.radiopit.data.remote

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import com.radiopit.audiofx.EqualizerController
import com.radiopit.audiofx.EqualizerProcessor
import com.radiopit.data.model.RemoteDevice
import com.radiopit.data.model.RemoteDeviceState
import com.radiopit.data.model.WebSocketEvent
import com.radiopit.data.preferences.UserPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * This phone as a remote control for a player somewhere else (a headless player on a PC or a Pi,
 * a browser tab), over the account's WebSocket. The wire protocol is documented in
 * `backend/src/lib/remote.js`; the server decides what a command may contain, this class only builds
 * them.
 *
 * Everything here stays dormant unless the server answered AUTH with `protocol >= 1`. Against an
 * older server [protocol] stays 0, [remoteAvailable] stays false and nothing is ever sent, so the
 * app behaves exactly as it did before remote control existed.
 *
 * The selected target is a device id kept in [UserPreferences], not a live object: the player may be
 * offline when the app starts, and the first `DEVICES` list after connecting decides whether the
 * selection still means anything.
 */
class RemoteController(
    private val scope: CoroutineScope,
    private val prefs: UserPreferences,
    /** How this phone shows up in other devices' lists (the model name). */
    ownName: String,
    /** Reports something to the user — the view model's snackbar. */
    private val notify: (String) -> Unit
) {
    private val gson = Gson()
    private val helloName = ownName.trim().take(MAX_NAME).ifBlank { "Android" }
    private var sender: (String) -> Boolean = { false }

    private val _protocol = MutableStateFlow(0)
    private val _devices = MutableStateFlow<List<RemoteDevice>>(emptyList())
    private val _selectedId = MutableStateFlow<String?>(null)

    // This install's own id in the device list, known once the first HELLO has been built. This
    // phone is a player too now, so it shows up in `DEVICES`; it must never be offered as a target
    // for itself.
    private val _ownId = MutableStateFlow<String?>(null)

    /** Every device the account has online, players and controllers both. */
    val devices: StateFlow<List<RemoteDevice>> = _devices.asStateFlow()

    /** Other players only — the picker's rows. */
    val players: StateFlow<List<RemoteDevice>> = combine(_devices, _ownId) { list, own ->
        list.filter { it.canPlay && it.deviceId != own }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The server speaks protocol 1+ and at least one *other* player is online. Gates the picker. */
    val remoteAvailable: StateFlow<Boolean> = combine(_protocol, _devices, _ownId) { p, list, own ->
        p >= 1 && list.any { it.canPlay && it.deviceId != own }
    }.stateIn(scope, SharingStarted.Eagerly, false)

    /** The player the controls are pointed at, or null for "this phone". */
    val activeDevice: StateFlow<RemoteDevice?> =
        combine(_protocol, _devices, _selectedId, _ownId) { protocol, devices, selected, own ->
            resolve(protocol, devices, selected, own)
        }.stateIn(scope, SharingStarted.Eagerly, null)

    private var lastSentEq: Pair<List<Float>, Boolean>? = null

    // --- This phone as a player ---

    private var hooks: LocalPlayerHooks? = null
    private var latestPlayback: LocalPlayback? = null

    // True from the moment our DEVICE_HELLO went out on the current connection until it is dropped
    // or the server says it does not know us. The server accepts no state from an unregistered socket.
    @Volatile private var registered = false

    // The stored target is written by one coroutine, in the order the changes were made. Separate
    // `launch`es could finish out of order, and a late write must not bring back a target that
    // logout (or a fall-back) had just removed.
    private val targetWrites = Channel<String?>(Channel.UNLIMITED)

    // Set by the first change made here, so the initial read of the stored target cannot overwrite it.
    @Volatile private var selectionTouched = false

    init {
        scope.launch {
            for (target in targetWrites) runCatching { prefs.setRemoteTarget(target) }
        }
        scope.launch {
            val stored = runCatching { prefs.getRemoteTarget() }.getOrNull()
            if (!selectionTouched) _selectedId.compareAndSet(null, stored)
        }
        watchEqualizer()
    }

    /** The view model hands over the way to the socket each time it opens a new connection. */
    fun bind(send: (String) -> Boolean) {
        sender = send
    }

    /** A new connection is being opened; whatever was known about the last one is stale. */
    fun reset() {
        _protocol.value = 0
        _devices.value = emptyList()
        lastSentEq = null
        registered = false
        // A curve a controller set is that controller's; with the connection gone, the user's own
        // saved equalizer takes over again.
        EqualizerController.clearRemoteOverride()
    }

    /**
     * The connection dropped and is being retried. What the server told us is stale, so the bar must
     * stop claiming "Playing on X" — but the *selected* id is kept: whether it still means anything
     * is for the next `DEVICES` list to decide, not for a flaky network.
     */
    fun onDisconnected() = reset()

    /** Call before the stored account data is cleared, so the queued "no target" write lands last. */
    fun onLoggedOut() {
        reset()
        selectionTouched = true
        _selectedId.value = null
        targetWrites.trySend(null)
    }

    /** `AUTH_OK` arrived (again, after every reconnect). */
    fun onAuthenticated(protocol: Int) {
        _protocol.value = protocol
        if (protocol >= 1) sendHello()
    }

    /** Routes the four message types this feature adds; anything else is not ours. */
    fun handleEvent(event: WebSocketEvent) {
        when (event.type) {
            "DEVICES" -> {
                val list = runCatching {
                    val type = object : TypeToken<List<RemoteDevice>>() {}.type
                    gson.fromJson<List<RemoteDevice>>(event.payload, type)
                }.getOrNull() ?: return
                onDevices(list)
            }
            "DEVICE_STATE" -> {
                val obj = event.payload?.takeIf { it.isJsonObject }?.asJsonObject ?: return
                val id = obj.get("deviceId")?.takeIf { it.isJsonPrimitive }?.asString ?: return
                val state = runCatching { gson.fromJson(obj, RemoteDeviceState::class.java) }.getOrNull()
                    ?: return
                _devices.update { list -> list.map { if (it.deviceId == id) it.copy(state = state) else it } }
            }
            // The server dropped us from its list (we went quiet for a minute): say hello again.
            "PONG" -> {
                val reported = event.payload?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("registered")?.takeIf { it.isJsonPrimitive }?.asBoolean
                if (reported == false && _protocol.value >= 1) sendHello()
            }
            // Another device (a browser tab) is steering this phone.
            "COMMAND" -> handleCommand(event.payload)
            "ERROR" -> {
                val code = event.payload?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.get("code")?.takeIf { it.isJsonPrimitive }?.asString
                when (code) {
                    "bad_command" -> notify("The player refused that command")
                    "unknown_target" -> notify("That player is offline")
                    "too_many_devices" -> notify("Too many devices are signed in to this account")
                    "not_registered" -> if (_protocol.value >= 1) sendHello()
                    // bad_device would mean our own HELLO is malformed; nothing the user can do.
                }
            }
        }
    }

    // --- Choosing the target ---

    /** Points the controls at [deviceId], or back at this phone when null. */
    fun select(deviceId: String?) {
        val device = deviceId?.let { id -> _devices.value.firstOrNull { it.deviceId == id && it.canPlay } }
        val target = device?.deviceId
        // About to go quiet: tell the account this phone has stopped, or its last "playing" would
        // stay in everyone's device list while the controls point elsewhere.
        if (target != null) publishState("paused", force = true)
        selectionTouched = true
        _selectedId.value = target
        targetWrites.trySend(target)
        // A player has no idea what this phone's equalizer looks like until told.
        if (target != null) {
            lastSentEq = null
            sendEq(target)
        } else {
            // Back to being a player of its own: say what it is doing now.
            publishState()
        }
    }

    private fun onDevices(list: List<RemoteDevice>) {
        val previous = _devices.value
        _devices.value = list
        val selected = _selectedId.value ?: return
        if (list.none { it.deviceId == selected && it.canPlay }) {
            val name = previous.firstOrNull { it.deviceId == selected }?.name
            selectionTouched = true
            _selectedId.value = null
            targetWrites.trySend(null)
            notify(
                if (name != null) "$name went offline — playing on this phone again"
                else "Your remote player is offline — playing on this phone again"
            )
            publishState() // the HELLO-time report was held back while the target was still believed
        } else if (lastSentEq == null) {
            // First list after (re)connecting with the target still online: it may have restarted
            // since, and knows nothing of this phone's equalizer.
            sendEq(selected)
        }
    }

    // --- Commands (all go to the active player; no-ops when there is none) ---

    fun play(): Boolean = command("PLAY")

    fun pause(): Boolean = command("PAUSE")

    fun setVolume(volume: Int): Boolean =
        command("SET_VOLUME", JsonObject().apply { addProperty("volume", volume.coerceIn(0, 100)) })

    /** Only a saved station's id — the player looks the stream up itself, a URL is never sent. */
    fun setStation(stationId: String): Boolean =
        command("SET_STATION", JsonObject().apply { addProperty("stationId", stationId) })

    fun setMode(mode: String): Boolean {
        val ok = command("SET_MODE", JsonObject().apply { addProperty("mode", mode) })
        // Switching to normal is when the player starts honouring the EQ again.
        if (ok && mode == MODE_NORMAL) {
            lastSentEq = null
            currentDevice()?.let { sendEq(it.deviceId) }
        }
        return ok
    }

    fun setOutput(output: String): Boolean =
        command("SET_OUTPUT", JsonObject().apply { addProperty("output", output) })

    private fun command(action: String, params: JsonObject = JsonObject()): Boolean {
        val target = currentDevice() ?: return false
        return sendCommand(target.deviceId, action, params, reportFailure = true)
    }

    private fun sendCommand(to: String, action: String, params: JsonObject, reportFailure: Boolean): Boolean {
        val payload = JsonObject().apply {
            addProperty("to", to)
            addProperty("action", action)
            add("params", params)
        }
        val ok = sender(message("COMMAND", payload))
        if (!ok && reportFailure) notify("Not connected to RadioPit — check your connection")
        return ok
    }

    // --- Equalizer ---

    /**
     * While a player is selected, the EQ screen on this phone is the player's EQ: every change is
     * forwarded. The sliders move in 1 dB steps, so a drag is a burst of values; only the last one
     * of a burst is worth sending.
     */
    @OptIn(FlowPreview::class)
    private fun watchEqualizer() {
        scope.launch {
            EqualizerController.state
                .map { it.gainsDb to it.enabled }
                .distinctUntilChanged()
                .debounce(EQ_DEBOUNCE_MS)
                .collect { currentDevice()?.let { device -> sendEq(device.deviceId) } }
        }
    }

    private fun sendEq(to: String) {
        val state = EqualizerController.state.value
        val snapshot = state.gainsDb to state.enabled
        if (snapshot == lastSentEq) return
        val params = JsonObject().apply {
            add("gains", JsonArray().apply { state.gainsDb.forEach { add(it) } })
            addProperty("on", state.enabled)
        }
        // Quiet on failure: the next change, or the next selection, sends it again.
        if (sendCommand(to, "SET_EQ", params, reportFailure = false)) lastSentEq = snapshot
    }

    // --- Playing on request (this phone as the target of someone else's controls) ---

    /**
     * Connects this controller to the phone's own playback: [hooks] to act on a command, [playback]
     * for what to report. Called once by the view model.
     *
     * Nothing in this section may send a COMMAND. A command from another device only ever reaches
     * [hooks] (which play locally) or the equalizer override, and the only thing sent in answer is a
     * DEVICE_STATE — so two devices can never set each other off.
     */
    fun attachPlayer(hooks: LocalPlayerHooks, playback: Flow<LocalPlayback>) {
        this.hooks = hooks
        scope.launch {
            playback.distinctUntilChanged().collect {
                latestPlayback = it
                publishState()
            }
        }
    }

    /**
     * Reports this phone's playback to the account. Silent while another player is selected (this
     * phone is then a remote, and not playing), before the server knows us, and on a server without
     * the feature. [force] sends even while another player is selected (the final report before
     * going quiet). [state] overrides the reported state for the one case where it differs from the
     * player's own: a Cast session has the audio, so the phone says "paused".
     */
    private fun publishState(state: String? = null, force: Boolean = false) {
        val p = latestPlayback ?: return
        if (hooks == null || !registered || _protocol.value < 1) return
        if (!force) {
            if (currentDevice() != null) return
            // A stored target not yet confirmed by a DEVICES list (right after a reconnect): this
            // phone is probably still silent, so reporting it as "playing" now would be wrong. The
            // list decides; if it drops the target, onDevices publishes then.
            if (_selectedId.value != null) return
        }
        val payload = JsonObject().apply {
            p.stationId?.let { addProperty("stationId", it) }
            addProperty("state", state ?: p.state)
            addProperty("volume", p.volume.coerceIn(0, 100))
            // Always normal: the USB direct driver has no software volume, but it is the phone's
            // own output choice, not a mode a controller can pick.
            addProperty("mode", RemoteController.MODE_NORMAL)
        }
        sender(message("DEVICE_STATE", payload))
    }

    private fun handleCommand(payload: JsonElement?) {
        val h = hooks ?: return
        if (_protocol.value < 1 || !registered) return
        // This phone is steering another player, so it is not playing: it takes no orders.
        if (currentDevice() != null) return
        val obj = payload?.takeIf { it.isJsonObject }?.asJsonObject ?: return
        val action = obj.get("action")?.takeIf { it.isJsonPrimitive }?.asString ?: return
        val params = obj.get("params")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()

        // A Cast session has the audio; playing here as well would be on both.
        if (h.isCasting()) {
            publishState("paused")
            return
        }

        when (action) {
            "PLAY" -> h.playOrResume()
            "PAUSE" -> h.pausePlayback()
            "SET_VOLUME" -> params.number("volume")?.let { h.setPlayerVolume(it.roundToInt().coerceIn(0, 100)) }
            "SET_STATION" -> params.string("stationId")?.let { h.playSavedStation(it) }
            "SET_EQ" -> {
                // Exactly the 10 bands and a real JSON boolean. Anything else is refused outright, not
                // padded, truncated or coerced ("true" the string, 1 the number) into a curve nobody
                // asked for.
                val array = params.get("gains")?.takeIf { it.isJsonArray }?.asJsonArray
                val on = params.get("on")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
                if (array != null && array.size() == EqualizerProcessor.FREQS.size && on != null) {
                    val gains = array.map { e ->
                        e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asFloat ?: return
                    }
                    EqualizerController.setRemoteOverride(gains, on)
                }
            }
            // SET_MODE and SET_OUTPUT: this phone has one fixed mode and no choice of output.
            else -> Unit
        }
    }

    private fun JsonObject.number(name: String): Double? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    // --- Plumbing ---

    /**
     * The active player right now. [activeDevice] says the same thing but is a derived flow that can
     * lag a moment behind a change; a command being dispatched should not.
     */
    fun active(): RemoteDevice? = currentDevice()

    private fun currentDevice(): RemoteDevice? =
        resolve(_protocol.value, _devices.value, _selectedId.value, _ownId.value)

    private fun resolve(protocol: Int, devices: List<RemoteDevice>, selected: String?, own: String?): RemoteDevice? =
        if (protocol >= 1 && selected != null && selected != own) {
            devices.firstOrNull { it.deviceId == selected && it.canPlay }
        } else null

    private fun sendHello() {
        registered = false
        scope.launch {
            val id = prefs.getOrCreateDeviceId()
            _ownId.value = id
            val payload = JsonObject().apply {
                addProperty("deviceId", id)
                addProperty("name", helloName)
                addProperty("kind", "android")
                // This phone plays, too: a browser on the same account can steer it.
                addProperty("canPlay", true)
            }
            if (sender(message("DEVICE_HELLO", payload))) {
                registered = true
                publishState() // the list shows what this phone is doing from the first moment
            }
        }
    }

    private fun message(type: String, payload: JsonObject): String =
        JsonObject().apply {
            addProperty("type", type)
            add("payload", payload)
        }.toString()

    companion object {
        const val MODE_BITPERFECT = "bitperfect"
        const val MODE_NORMAL = "normal"
        private const val MAX_NAME = 40
        private const val EQ_DEBOUNCE_MS = 150L
    }
}

/** What this phone's own player is doing, in the terms the protocol reports it. */
data class LocalPlayback(
    /** A saved station's id, or null when nothing from the library is loaded. */
    val stationId: String?,
    /** playing | paused | stopped | connecting | error */
    val state: String,
    /** 0..100, the player's own volume (not the system stream volume). */
    val volume: Int
)

/** The ways another device can act on this phone's player. All are local-only; none send anything. */
interface LocalPlayerHooks {
    /** Resume the loaded station, or start the first library station when nothing is loaded. */
    fun playOrResume()
    fun pausePlayback()
    fun setPlayerVolume(percent: Int)
    /** Plays a library station by id. False (and an error state) when the id is not in the library. */
    fun playSavedStation(stationId: String): Boolean
    fun isCasting(): Boolean
}
