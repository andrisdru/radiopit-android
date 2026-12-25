package com.radiopit.usb

import android.util.Log
import java.nio.ByteBuffer

/**
 * Thin JNI wrapper over the native isochronous streamer (`cpp/usb_audio.cpp`). One instance streams
 * to one already-claimed, already-configured AudioStreaming alternate setting.
 */
internal class UsbIsoStream(
    fd: Int,
    endpoint: Int,
    maxPacket: Int,
    interval: Int,
    channels: Int,
    sourceSubframe: Int,
    deviceSubframe: Int,
    rate: Int,
    feedbackEndpoint: Int,
    feedbackMaxPacket: Int
) {
    @Volatile
    private var handle: Long = if (loaded) {
        nativeCreate(
            fd, endpoint, maxPacket, interval, channels, sourceSubframe, deviceSubframe, rate,
            feedbackEndpoint, feedbackMaxPacket
        )
    } else 0L

    val isValid: Boolean get() = handle != 0L

    fun start(): Boolean = handle != 0L && nativeStart(handle)

    fun stop() {
        if (handle != 0L) nativeStop(handle)
    }

    /** Releases the native object. The caller must have stopped the stream and still owns the fd. */
    fun destroy() {
        val h = handle
        handle = 0L
        if (h != 0L) nativeDestroy(h)
    }

    /** Copies as much of [buffer] (from its position) as the ring will take; returns bytes taken. */
    fun write(direct: ByteBuffer, offset: Int, length: Int): Int =
        if (handle == 0L) 0 else nativeWrite(handle, direct, offset, length)

    fun setPaused(paused: Boolean) {
        if (handle != 0L) nativeSetPaused(handle, paused)
    }

    fun flush() {
        if (handle != 0L) nativeFlush(handle)
    }

    /** Fills [out] with the mono samples the DAC has just played; false if not that many yet. */
    fun snapshot(out: ShortArray): Boolean = handle != 0L && nativeSnapshot(handle, out)

    fun bufferedBytes(): Int = if (handle == 0L) 0 else nativeBuffered(handle)

    fun positionFrames(): Long = if (handle == 0L) 0 else nativePositionFrames(handle)

    fun failed(): Boolean = handle == 0L || nativeFailed(handle)

    fun underruns(): Long = if (handle == 0L) 0 else nativeUnderruns(handle)

    private external fun nativeCreate(
        fd: Int, endpoint: Int, maxPacket: Int, interval: Int, channels: Int, srcSub: Int, dstSub: Int,
        rate: Int, fbEndpoint: Int, fbMaxPacket: Int
    ): Long

    private external fun nativeStart(handle: Long): Boolean
    private external fun nativeStop(handle: Long)
    private external fun nativeDestroy(handle: Long)
    private external fun nativeWrite(handle: Long, buffer: ByteBuffer, offset: Int, length: Int): Int
    private external fun nativeSetPaused(handle: Long, paused: Boolean)
    private external fun nativeFlush(handle: Long)
    private external fun nativeBuffered(handle: Long): Int
    private external fun nativeSnapshot(handle: Long, out: ShortArray): Boolean
    private external fun nativePositionFrames(handle: Long): Long
    private external fun nativeFailed(handle: Long): Boolean
    private external fun nativeUnderruns(handle: Long): Long

    companion object {
        val loaded: Boolean = try {
            System.loadLibrary("radiopit_usb")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.w("UsbIsoStream", "native library unavailable", e)
            false
        }
    }
}
