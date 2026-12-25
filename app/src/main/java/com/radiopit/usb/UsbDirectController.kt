package com.radiopit.usb

import android.app.PendingIntent
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What is being sent to the DAC: [rate] in Hz and [bits] per sample. */
data class DacFormat(val rate: Int, val bits: Int) {
    private val khz: String
        get() = if (rate % 1000 == 0) "${rate / 1000}" else String.format(java.util.Locale.US, "%.1f", rate / 1000.0)

    /** "44.1 kHz · 16-bit", for places with room. */
    val full: String get() = "$khz kHz · $bits-bit"

    /** Audiophile shorthand, bit depth first: "16/44.1", for tight spaces such as the player bar. */
    val compact: String get() = "$bits/$khz"
}

/**
 * "USB direct" output: plays straight to a USB DAC through our own driver instead of Android's
 * audio stack (see [UsbAudioSink]). It does not depend on the phone maker exposing a bit-perfect
 * mixer mode (many, Samsung included, do not): it bypasses the mixer entirely.
 *
 * This object owns the pieces that live outside the player: the setting, the device, the user's
 * USB permission, and a [state] the Settings screen can show.
 */
object UsbDirectController {

    data class State(
        val enabled: Boolean = false,
        val deviceName: String? = null,
        val hasPermission: Boolean = false,
        /** Format of the stream currently going to the DAC, or null when playing the normal way. */
        val activeInfo: String? = null,
        /** Sample rate and bit depth being sent to the DAC, or null when not playing direct. */
        val activeFormat: DacFormat? = null,
        /** Why the last attempt to use the DAC failed, if it did. */
        val lastIssue: String? = null
    )

    /**
     * The phone's volume keys, while they drive the DAC. [controllable] is true when audio goes (or
     * is about to go) to a DAC that has a volume control; [step] is 0..[VOLUME_STEPS].
     */
    data class VolumeState(val controllable: Boolean = false, val step: Int = 0)

    /** How many presses of a volume key take the DAC from its quietest to its loudest. */
    const val VOLUME_STEPS = 30

    private const val ACTION_PERMISSION = "com.radiopit.USB_PERMISSION"
    private const val RETRY_COOLDOWN_MS = 5_000L

    // A DAC found at its minimum (silent) is raised to this step, a comfortable level, never full scale.
    private const val DEFAULT_STEP = 10
    private const val PREFS = "usb_direct"

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _volume = MutableStateFlow(VolumeState())
    val volume: StateFlow<VolumeState> = _volume.asStateFlow()

    // Volume bookkeeping, all guarded by [volumeLock].
    private val volumeLock = Any()
    private var routedToUsb = false
    private var volumeControl: VolumeControl? = null
    private var volumeKey: String? = null
    private var volumeStep = VOLUME_STEPS

    // Control transfers take milliseconds; the volume keys arrive on the main thread.
    private val volumeWriter = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "usb-volume").apply { isDaemon = true }
    }

    /**
     * Fires when the DAC disappears (or the stream dies) while audio was going to it. The player
     * pauses on it: with the DAC gone Android would otherwise carry on out of the phone speaker.
     */
    private val _deviceLost = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val deviceLost: SharedFlow<Unit> = _deviceLost.asSharedFlow()

    private var appContext: Context? = null
    private var receiver: BroadcastReceiver? = null
    private var watching = false

    @Volatile
    private var enabledFlag = false

    // Don't hammer a DAC that just refused us: renderer retries would re-open it every few seconds.
    // What failed and when, so a station the DAC cannot take does not lock out the next one that it can.
    // Opening the DAC and taking it over from another player is one step: two sinks must not both
    // find the same stream, both close it and both open the device at once.
    private val openLock = Any()

    @Volatile
    private var lastFailureAt = 0L
    @Volatile
    private var lastFailureFormat = ""

    private var lastPermissionRequestAt = 0L

    val isEnabled: Boolean get() = enabledFlag

    /**
     * Counts the moments USB direct became possible: the setting turned on, or a DAC with permission
     * appeared, while it was not possible before. A sink that is playing the normal way compares it
     * with the value it last saw and restarts its output once when it has moved, so plugging the DAC
     * in during a station switches to the DAC without stopping and starting the station.
     */
    @Volatile
    var attachEpoch = 0L
        private set
    private var couldTakeOver = false
    private val epochLock = Any()

    private fun trackTakeOver() {
        synchronized(epochLock) {
            // Read inside the lock: two threads reading before it could store out of order and bump twice.
            val now = canTakeOver
            if (now && !couldTakeOver) attachEpoch++
            couldTakeOver = now
        }
    }

    /**
     * True when the setting is on and a DAC with permission is plugged in, so a player may end up
     * claiming it. Claiming makes Android report the output "becoming noisy", which a player would
     * take as the cable being pulled and pause on, so players that can use the DAC turn that guard off.
     */
    val canTakeOver: Boolean
        get() = _state.value.let { it.enabled && it.hasPermission && it.deviceName != null }

    /** The stream now going to the DAC, if any; the visualizer reads its samples. */
    @Volatile
    internal var currentStream: UsbAudioStream? = null
        private set

    /** True while the player is routing audio to the DAC, for the equalizer and the UI. */
    val active: Boolean get() = _state.value.activeInfo != null

    fun setEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        appContext = app
        enabledFlag = enabled
        setAttachRegistration(app, enabled)
        if (enabled) register(app) else if (!watching) unregister(app)
        // A stream that is already playing keeps playing until the next station; keep saying so.
        _state.update { if (enabled) it.copy(enabled = true) else State(activeInfo = it.activeInfo) }
        if (enabled) {
            refresh()
            requestPermissionIfNeeded(app)
        } else {
            trackTakeOver()
            publishVolume()
        }
    }

    /**
     * The system started [UsbAttachedActivity] because a USB audio device was plugged in. That
     * activity is only enabled while the feature is on, so being here means it is.
     */
    internal fun onDeviceAttached(context: Context) {
        val app = context.applicationContext
        appContext = app
        refresh()
        requestPermissionIfNeeded(app)
    }

    /** The Settings screen wants live device/permission status, whether or not the feature is on. */
    fun watch(context: Context) {
        val app = context.applicationContext
        appContext = app
        watching = true
        register(app)
        refresh()
    }

    fun unwatch(context: Context) {
        watching = false
        if (!enabledFlag) unregister(context.applicationContext)
    }

    /** Asks for USB permission on our own when a DAC is there and we do not have it yet. */
    private fun requestPermissionIfNeeded(app: Context) {
        val usb = app.getSystemService(UsbManager::class.java) ?: return
        val device = findDevice(usb) ?: return
        if (usb.hasPermission(device)) return
        val now = SystemClock.elapsedRealtime()
        // The attach broadcast and the helper activity both arrive for one plug-in: ask only once.
        if (now - lastPermissionRequestAt < 3_000) return
        lastPermissionRequestAt = now
        requestPermission(app)
    }

    /**
     * Having a component registered for USB_DEVICE_ATTACHED is what makes Android show "Use by default
     * for this USB device" on the permission dialog, and ticking it keeps the permission across
     * unplugging. It is only registered while the feature is on.
     */
    private fun setAttachRegistration(app: Context, on: Boolean) {
        runCatching {
            app.packageManager.setComponentEnabledSetting(
                ComponentName(app, UsbAttachedActivity::class.java),
                if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.DONT_KILL_APP
            )
        }
    }

    /** Shows Android's "Allow access to this USB device?" dialog for the DAC, if one is connected. */
    fun requestPermission(context: Context) {
        val app = context.applicationContext
        appContext = app
        val usb = app.getSystemService(UsbManager::class.java) ?: return
        val device = findDevice(usb) ?: return
        if (usb.hasPermission(device)) return
        // The system fills in extras on this intent, so it has to be mutable (and, on Android 14+,
        // explicit — which setPackage makes it).
        val intent = Intent(ACTION_PERMISSION).setPackage(app.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        usb.requestPermission(device, PendingIntent.getBroadcast(app, 0, intent, flags))
    }

    fun refresh() {
        val app = appContext ?: return
        val usb = app.getSystemService(UsbManager::class.java) ?: return
        val device = findDevice(usb)
        _state.update {
            it.copy(
                deviceName = device?.productName ?: device?.deviceName,
                hasPermission = device != null && usb.hasPermission(device)
            )
        }
        trackTakeOver()
        publishVolume()
    }

    /** Called from the player thread when it configures for a new stream format. */
    internal fun openStream(rate: Int, channels: Int, sourceBytes: Int): UsbAudioStream? {
        val app = appContext ?: return null
        if (!enabledFlag) return null
        val usb = app.getSystemService(UsbManager::class.java) ?: return null
        val device = findDevice(usb)
        if (device == null || !usb.hasPermission(device)) {
            refresh()
            return null
        }
        val format = "$rate/$channels/$sourceBytes"
        // Before anything is taken from anyone: a refusal that costs the holder its stream for nothing.
        if (format == lastFailureFormat && SystemClock.elapsedRealtime() - lastFailureAt < RETRY_COOLDOWN_MS) return null
        // Taking the DAC over and opening it is one step under one lock: two sinks asking at once
        // must not both find the same stream, both close it and both open the device.
        synchronized(openLock) {
            // The DAC can serve one stream. If another player still holds it (the main station, paused
            // while a preview plays, or the other way round), take it over: its owner notices on its
            // next write and reopens. Its own sink is not touched from here, only the stream, so two
            // sinks asking at once cannot deadlock on each other's locks.
            currentStream?.let { holder ->
                holder.preempted = true
                holder.close()
            }
            currentStream = null
            var issue: String? = null
            val stream = UsbAudioStream.open(usb, device, rate, channels, sourceBytes) { issue = it }
            if (stream == null) {
                lastFailureAt = SystemClock.elapsedRealtime()
                lastFailureFormat = format
            } else {
                currentStream = stream
                initVolume(stream, device)
            }
            _state.update {
                it.copy(
                    activeInfo = stream?.description,
                    activeFormat = stream?.let { s -> DacFormat(s.sampleRate, s.sourceBytes * 8) },
                    lastIssue = if (stream == null) issue else null
                )
            }
            return stream
        }
    }

    /**
     * A sink that is going to play through the normal system path needs the DAC back with Android:
     * while a stream of ours is open, Android cannot see it and would play into the phone speaker.
     * Closes whatever stream is open, whoever it belongs to; that owner reopens on its next write.
     */
    internal fun releaseCurrent() {
        synchronized(openLock) {
            currentStream?.let { holder ->
                holder.preempted = true
                holder.close()
            }
        }
    }

    internal fun streamClosed(closed: UsbAudioStream) {
        // A late close of an old stream must not wipe the state of the one that replaced it.
        if (currentStream !== closed) return
        currentStream = null
        _state.update { it.copy(activeInfo = null, activeFormat = null) }
    }

    /** The stream died under the player (unplugged, or the transfer pipeline failed). */
    internal fun reportDeviceLost() {
        _deviceLost.tryEmit(Unit)
        onRouted(false)
        refresh()
    }

    /**
     * A sink says whether the stream it just configured goes to the DAC. The volume keys follow it:
     * when the sink falls back to the system path they must change the system volume, not the DAC's.
     */
    internal fun onRouted(usb: Boolean) {
        synchronized(volumeLock) { routedToUsb = usb }
        publishVolume()
    }

    /**
     * Picks the DAC's level for a freshly opened stream. A level the user chose on this DAC before
     * comes back as it was. Otherwise the DAC's own level is left alone, unless it sits at its minimum
     * (silent, which is why we used to force full scale): then it is raised to [DEFAULT_STEP].
     * Full scale is never chosen for the user, because on a headphone dongle it is the loudest it can be.
     */
    private fun initVolume(stream: UsbAudioStream, device: UsbDevice) {
        val ctl = stream.volume
        val key = "vol_${device.vendorId}_${device.productId}"
        if (ctl == null) {
            synchronized(volumeLock) { volumeControl = null }
            publishVolume()
            return
        }
        val remembered = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getInt(key, -1) ?: -1
        var write = true
        val step = if (remembered in 0..VOLUME_STEPS) {
            remembered
        } else {
            val nearest = stream.readVolume()
                ?.let { UsbVolumeCurve.nearestStep(it, VOLUME_STEPS, ctl.minDb256, ctl.maxDb256) }
            if (nearest != null && nearest > 0) {
                write = false
                nearest
            } else {
                DEFAULT_STEP
            }
        }
        if (write) stream.writeVolume(UsbVolumeCurve.levelFor(step, VOLUME_STEPS, ctl.minDb256, ctl.maxDb256))
        synchronized(volumeLock) {
            volumeControl = ctl
            volumeKey = key
            volumeStep = step
        }
        publishVolume()
    }

    /** Moves the DAC's volume to [step] (0..[VOLUME_STEPS]) and remembers it for this DAC. */
    fun setVolumeStep(step: Int) {
        val s = step.coerceIn(0, VOLUME_STEPS)
        val ctl: VolumeControl
        val key: String?
        synchronized(volumeLock) {
            ctl = volumeControl ?: return
            key = volumeKey
            volumeStep = s
        }
        publishVolume()
        key?.let { appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putInt(it, s)?.apply() }
        // A stream that is not open (the DAC lingers only a few seconds after a pause) picks the
        // remembered step up when it opens.
        volumeWriter.execute {
            currentStream?.writeVolume(UsbVolumeCurve.levelFor(s, VOLUME_STEPS, ctl.minDb256, ctl.maxDb256))
        }
    }

    fun adjustVolumeStep(delta: Int) = setVolumeStep(_volume.value.step + delta)

    private fun publishVolume() {
        val controllable = synchronized(volumeLock) { routedToUsb && volumeControl != null } && canTakeOver
        val step = synchronized(volumeLock) { volumeStep }
        _volume.value = VolumeState(controllable, step)
    }

    private fun findDevice(usb: UsbManager): UsbDevice? =
        usb.deviceList.values.firstOrNull { UsbAudioStream.hasAudioOutput(it) }

    private fun register(app: Context) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                refresh()
                if (enabledFlag && intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                    requestPermissionIfNeeded(context.applicationContext)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        ContextCompat.registerReceiver(app, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver = r
    }

    private fun unregister(app: Context) {
        receiver?.let { runCatching { app.unregisterReceiver(it) } }
        receiver = null
    }
}
