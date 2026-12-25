package com.radiopit.usb

import androidx.media3.common.DeviceInfo
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Wraps the player the media session sees so the phone's volume keys can drive a USB DAC.
 *
 * Audio sent straight to a DAC bypasses Android's mixer, so the system volume does nothing to it.
 * Android routes the volume keys to a media session whose playback is *remote* (that is how Cast
 * works), so while [UsbDirectController.volume] says the DAC is in use this reports a remote device
 * with [UsbDirectController.VOLUME_STEPS] steps and turns every volume command into a DAC volume
 * change. Otherwise it is transparent and the keys change the system volume as usual.
 *
 * Everything here runs on the application thread; the service feeds it through [update].
 */
@UnstableApi
class UsbVolumePlayer(player: Player) : ForwardingPlayer(player) {

    private val observers = CopyOnWriteArraySet<Player.Listener>()
    private var state = UsbDirectController.VolumeState()

    /** Called with every new [UsbDirectController.volume] value. */
    fun update(new: UsbDirectController.VolumeState) {
        val old = state
        state = new
        if (old == new) return
        val flags = FlagSet.Builder()
        val switched = old.controllable != new.controllable
        if (switched) {
            flags.add(Player.EVENT_DEVICE_INFO_CHANGED).add(Player.EVENT_AVAILABLE_COMMANDS_CHANGED)
        }
        flags.add(Player.EVENT_DEVICE_VOLUME_CHANGED)
        for (l in observers) {
            if (switched) {
                l.onDeviceInfoChanged(deviceInfo)
                l.onAvailableCommandsChanged(availableCommands)
            }
            l.onDeviceVolumeChanged(deviceVolume, isDeviceMuted)
            l.onEvents(this, Player.Events(flags.build()))
        }
    }

    override fun addListener(listener: Player.Listener) {
        observers.add(listener)
        super.addListener(listener)
    }

    override fun removeListener(listener: Player.Listener) {
        observers.remove(listener)
        super.removeListener(listener)
    }

    override fun getDeviceInfo(): DeviceInfo =
        if (!state.controllable) super.getDeviceInfo()
        else DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
            .setMinVolume(0)
            .setMaxVolume(UsbDirectController.VOLUME_STEPS)
            .build()

    override fun getDeviceVolume(): Int =
        if (state.controllable) state.step else super.getDeviceVolume()

    override fun isDeviceMuted(): Boolean = !state.controllable && super.isDeviceMuted()

    override fun getAvailableCommands(): Player.Commands {
        val base = super.getAvailableCommands()
        if (!state.controllable) return base
        return base.buildUpon().addAll(
            Player.COMMAND_GET_DEVICE_VOLUME,
            Player.COMMAND_SET_DEVICE_VOLUME,
            Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
            Player.COMMAND_ADJUST_DEVICE_VOLUME,
            Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS
        ).build()
    }

    override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

    @Deprecated("Deprecated in Player")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun setDeviceVolume(volume: Int) {
        if (state.controllable) UsbDirectController.setVolumeStep(volume) else super.setDeviceVolume(volume)
    }

    override fun setDeviceVolume(volume: Int, flags: Int) {
        if (state.controllable) UsbDirectController.setVolumeStep(volume) else super.setDeviceVolume(volume, flags)
    }

    @Deprecated("Deprecated in Player")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun increaseDeviceVolume() {
        if (state.controllable) UsbDirectController.adjustVolumeStep(1) else super.increaseDeviceVolume()
    }

    override fun increaseDeviceVolume(flags: Int) {
        if (state.controllable) UsbDirectController.adjustVolumeStep(1) else super.increaseDeviceVolume(flags)
    }

    @Deprecated("Deprecated in Player")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun decreaseDeviceVolume() {
        if (state.controllable) UsbDirectController.adjustVolumeStep(-1) else super.decreaseDeviceVolume()
    }

    override fun decreaseDeviceVolume(flags: Int) {
        if (state.controllable) UsbDirectController.adjustVolumeStep(-1) else super.decreaseDeviceVolume(flags)
    }

    @Deprecated("Deprecated in Player")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun setDeviceMuted(muted: Boolean) {
        if (!state.controllable) super.setDeviceMuted(muted)
    }

    override fun setDeviceMuted(muted: Boolean, flags: Int) {
        if (!state.controllable) super.setDeviceMuted(muted, flags)
    }
}
