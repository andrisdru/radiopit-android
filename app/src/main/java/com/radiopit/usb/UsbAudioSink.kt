package com.radiopit.usb

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * An [AudioSink] that sends decoded PCM to a USB DAC through our own driver when "USB direct" is on
 * and the DAC can take the stream as is, and otherwise behaves exactly like [delegate] (the normal
 * `DefaultAudioSink`).
 *
 * "As is" means: raw PCM, the same channel count, a sample rate the DAC lists, and a slot wide enough
 * for every bit of the source samples. Nothing is resampled or remixed; when the DAC cannot take a
 * stream unchanged the sink falls back to the system path rather than altering the audio.
 *
 * No volume and no processing happen on the USB path: the volume is the DAC's, and the equalizer
 * (an AudioProcessor in the delegate) is simply never in the signal path.
 *
 * Threading: ExoPlayer drives every method from its playback thread. The only other thread is the
 * one that closes a DAC left idle after playback stops; [lock] keeps the two apart, and [closeGate]
 * makes sure a DAC is never being opened while the previous claim on it is still being let go.
 */
@UnstableApi
class UsbAudioSink(private val delegate: AudioSink) : ForwardingAudioSink(delegate) {

    private val lock = Any()
    private val closeGate = Any()

    private val releaser = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "usb-audio-release").apply { isDaemon = true }
    }
    private var pendingRelease: ScheduledFuture<*>? = null

    // All guarded by [lock].
    private var stream: UsbAudioStream? = null
    private var routedToUsb = false
    private var inputFormat: Format? = null
    private var drainRequested = false

    // Last value of UsbDirectController.attachEpoch this sink acted on; see handleBuffer.
    private var seenEpoch = UsbDirectController.attachEpoch

    /** Media time of the first buffer written since the last flush; the USB position counts from it. */
    private var startMediaTimeUs = C.TIME_UNSET

    // The sink contract is stateful in ways the delegate would normally remember for us: while
    // audio goes to USB the delegate is not told, so play/pause/volume are replayed on a route change.
    private var playing = false
    private var volume = 1f

    @Throws(AudioSink.ConfigurationException::class)
    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val usb: Boolean
        synchronized(lock) {
            pendingRelease?.cancel(false)
            this.inputFormat = inputFormat
            seenEpoch = UsbDirectController.attachEpoch
            drainRequested = false
            startMediaTimeUs = C.TIME_UNSET
            val before = stream
            usb = tryUsb(inputFormat)
            routedToUsb = usb
            Log.i(
                TAG, "configure ${inputFormat.sampleRate} Hz ${inputFormat.channelCount}ch " +
                    "enc=${inputFormat.pcmEncoding} mime=${inputFormat.sampleMimeType}: " +
                    when {
                        usb && before != null && before === stream -> "USB, stream reused"
                        usb -> "USB, stream opened"
                        else -> "NOT usb (system path)"
                    } + " playing=$playing"
            )
            if (usb) stream?.setPaused(!playing)
        }
        // The phone's volume keys drive the DAC while its stream is the one playing, the system otherwise.
        UsbDirectController.onRouted(usb)
        if (usb) {
            delegate.reset()
            return
        }
        // Not going to the DAC this time (setting off, a format it cannot take, or it is gone):
        // let it go so the system's own audio path can use it again, including a stream another
        // player of ours still holds open, which would hide the DAC from Android.
        closeStream(detach())
        UsbDirectController.releaseCurrent()
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        super.setVolume(volume)
        if (playing) super.play() else super.pause()
    }

    /** Caller holds [lock]. Reuses the idle stream when the format is unchanged, else opens one. */
    private fun tryUsb(format: Format): Boolean {
        if (!UsbDirectController.isEnabled) return false
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW) return false
        val sourceBytes = when (format.pcmEncoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT -> 4
            else -> return false
        }
        val rate = format.sampleRate
        val channels = format.channelCount

        stream?.let {
            if (it.matches(rate, channels, sourceBytes)) {
                it.flush()
                return true
            }
            closeStream(detach())
        }
        val opened = synchronized(closeGate) {
            UsbDirectController.openStream(rate, channels, sourceBytes)
        } ?: return false
        stream = opened
        return true
    }

    override fun play() {
        Log.i(TAG, "play() routed=$routedToUsb")
        val usb = synchronized(lock) {
            playing = true
            stream?.takeIf { routedToUsb }?.also { it.setPaused(false) }
        }
        if (usb == null) super.play()
    }

    override fun pause() {
        Log.i(TAG, "pause() routed=$routedToUsb")
        val usb = synchronized(lock) {
            playing = false
            stream?.takeIf { routedToUsb }?.also { it.setPaused(true) }
        }
        if (usb == null) super.pause()
    }

    override fun handleDiscontinuity() {
        if (!synchronized(lock) { routedToUsb }) super.handleDiscontinuity()
    }

    @Throws(AudioSink.InitializationException::class, AudioSink.WriteException::class)
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val lost: Boolean
        var tookOver = false
        var switchToUsb = false
        synchronized(lock) {
            if (!routedToUsb) {
                lost = false
                // Playing the normal way while USB direct has just become possible (the DAC was
                // plugged in, or the setting switched on): restart the output once so configure()
                // picks the DAC. Once per change: if the DAC then cannot take this stream the sink
                // falls back as before, and does not ask again until something changes.
                val epoch = UsbDirectController.attachEpoch
                if (epoch != seenEpoch) {
                    seenEpoch = epoch
                    switchToUsb = UsbDirectController.canTakeOver
                }
            } else {
                val s = stream
                if (s != null && !s.failed) {
                    if (startMediaTimeUs == C.TIME_UNSET) startMediaTimeUs = presentationTimeUs
                    s.write(buffer)
                    return !buffer.hasRemaining()
                }
                tookOver = s?.preempted == true
                // Another player has the DAC and this one is paused: stay out of the way. Reopening
                // now would take it straight back and silence whoever has it, again and again.
                // Pressing play makes handleBuffer fall through to the reopen below.
                if (tookOver && !playing) return false
                lost = true
            }
        }
        if (switchToUsb) {
            Log.i(TAG, "USB direct became possible (playing=$playing): restarting output to use the DAC")
            throw AudioSink.WriteException(
                PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
                inputFormat ?: Format.Builder().build(),
                /* isRecoverable = */ true
            )
        }
        if (!lost) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)

        // Either another player took the DAC from us (a station preview), or it is unplugged or
        // wedged. Fail recoverably either way: the renderer reinitialises the sink, and configure()
        // then opens the DAC again, or finds none and falls back to the normal path. Only a lost
        // DAC is reported, so the player pauses rather than carry on out of the phone speaker.
        closeStream(detach())
        if (!tookOver) UsbDirectController.reportDeviceLost()
        throw AudioSink.WriteException(
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            inputFormat ?: Format.Builder().build(),
            /* isRecoverable = */ true
        )
    }

    @Throws(AudioSink.WriteException::class)
    override fun playToEndOfStream() {
        val usb = synchronized(lock) {
            if (routedToUsb) { drainRequested = true; true } else false
        }
        if (!usb) super.playToEndOfStream()
    }

    override fun isEnded(): Boolean {
        synchronized(lock) {
            if (routedToUsb) return drainRequested && (stream?.bufferedBytes() ?: 0) == 0
        }
        return super.isEnded()
    }

    override fun hasPendingData(): Boolean {
        synchronized(lock) {
            if (routedToUsb) return (stream?.bufferedBytes() ?: 0) > 0
        }
        return super.hasPendingData()
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        synchronized(lock) {
            if (routedToUsb) {
                val s = stream
                if (s == null || startMediaTimeUs == C.TIME_UNSET) return AudioSink.CURRENT_POSITION_NOT_SET
                return startMediaTimeUs + s.positionFrames() * 1_000_000L / s.sampleRate
            }
        }
        return super.getCurrentPositionUs(sourceEnded)
    }

    override fun setVolume(volume: Float) {
        val usb = synchronized(lock) {
            this.volume = volume
            routedToUsb
        }
        // Volume is the DAC's business on the USB path; scaling here would not be bit-perfect.
        if (!usb) super.setVolume(volume)
    }

    override fun flush() {
        Log.i(TAG, "flush() routed=$routedToUsb")
        val usb = synchronized(lock) {
            drainRequested = false
            startMediaTimeUs = C.TIME_UNSET
            stream?.takeIf { routedToUsb }?.also { it.flush() }
        }
        if (usb == null) super.flush()
    }

    override fun reset() {
        Log.i(TAG, "reset() routed=$routedToUsb")
        super.reset()
        synchronized(lock) {
            drainRequested = false
            startMediaTimeUs = C.TIME_UNSET
            if (routedToUsb) {
                routedToUsb = false
                stream?.setPaused(true)
                scheduleRelease()
            }
        }
    }

    override fun release() {
        super.release()
        pendingRelease?.cancel(false)
        releaser.shutdown()
        closeStream(detach())
    }

    /**
     * Keep the DAC claimed for a few seconds after playback stops. A station change resets the sink
     * and reconfigures it straight away, and re-opening the DAC means kicking the kernel driver off
     * and back on, which takes a moment and can click.
     */
    private fun scheduleRelease() {
        pendingRelease?.cancel(false)
        if (releaser.isShutdown) return
        pendingRelease = releaser.schedule({
            // Only an idle stream: if playback came back in the meantime, leave it alone.
            val idle = synchronized(lock) { if (routedToUsb) null else detach() }
            closeStream(idle)
        }, LINGER_MS, TimeUnit.MILLISECONDS)
    }

    private fun detach(): UsbAudioStream? = synchronized(lock) {
        val s = stream
        stream = null
        routedToUsb = false
        s
    }

    /** Closes outside [lock]: letting go of a DAC means talking to the kernel and takes a moment. */
    private fun closeStream(s: UsbAudioStream?) {
        if (s == null) return
        synchronized(closeGate) { s.close() }
        UsbDirectController.streamClosed(s)
    }

    private companion object {
        const val TAG = "UsbAudioSink"
        const val LINGER_MS = 4_000L
    }
}
