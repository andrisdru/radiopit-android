package com.radiopit.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import com.radiopit.usb.UacDescriptors.RateRange
import com.radiopit.usb.UacDescriptors.StreamAlt
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * An open, claimed, configured connection to a USB DAC, ready to be fed PCM.
 *
 * Opening it detaches the kernel's `snd-usb-audio` driver from the device (that is what
 * `claimInterface(force = true)` does) so the phone's normal audio stack no longer sees the DAC;
 * [close] hands it back. The whole path is bit-transparent: samples go from the decoder to the
 * wire, widened with zero bits if the DAC only offers a bigger slot than the source needs.
 */
internal class UsbAudioStream private constructor(
    private val connection: UsbDeviceConnection,
    private val claimed: List<UsbInterface>,
    private val iso: UsbIsoStream,
    /** Alternate setting 0 of the streaming interface: zero bandwidth, i.e. "stream stopped". */
    private val idleSetting: UsbInterface?,
    val sampleRate: Int,
    val channels: Int,
    /** Bytes per sample in what [write] accepts. */
    val sourceBytes: Int,
    val description: String,
    /** The DAC's volume control, or null when it has none (or a fixed one). */
    val volume: VolumeControl?
) {
    private var scratch: ByteBuffer? = null
    @Volatile
    private var closed = false

    // Everything that reaches the native stream takes the same monitor as close(): another player may
    // take the DAC over from a different thread, and the native object must not be deleted while its
    // owner is inside a call on it. The calls are short; only teardown is slow, and it runs outside.
    val failed: Boolean
        @Synchronized get() = closed || iso.failed()

    /**
     * Set when another player took the DAC from this stream on purpose (a station preview), as
     * opposed to the cable being pulled. The owner then reopens it rather than treating it as lost.
     */
    @Volatile
    var preempted = false

    @Synchronized
    fun matches(rate: Int, channelCount: Int, sourceBytesPerSample: Int): Boolean =
        !failed && rate == sampleRate && channelCount == channels && sourceBytesPerSample == sourceBytes

    /** Consumes as much of [buffer] as fits, advancing its position; returns bytes consumed. */
    @Synchronized
    fun write(buffer: ByteBuffer): Int {
        if (closed) return 0
        val remaining = buffer.remaining()
        if (remaining == 0) return 0
        if (buffer.isDirect) {
            val taken = iso.write(buffer, buffer.position(), remaining)
            buffer.position(buffer.position() + taken)
            return taken
        }
        // Decoder output is usually direct; copy through a scratch buffer when it is not.
        val tmp = scratch ?: ByteBuffer.allocateDirect(SCRATCH_BYTES).also { scratch = it }
        var total = 0
        while (buffer.hasRemaining()) {
            val chunk = minOf(buffer.remaining(), tmp.capacity())
            tmp.clear()
            val savedLimit = buffer.limit()
            buffer.limit(buffer.position() + chunk)
            tmp.put(buffer)
            buffer.limit(savedLimit)
            val taken = iso.write(tmp, 0, chunk)
            // Give back what the ring would not take so the caller offers it again.
            buffer.position(buffer.position() - (chunk - taken))
            total += taken
            if (taken < chunk) break
        }
        return total
    }

    /** The DAC's current volume in 1/256 dB, or null when it has no volume control. */
    @Synchronized
    fun readVolume(): Int? {
        val v = volume ?: return null
        if (closed) return null
        return readShort(connection, REQ_GET_CUR, (FU_VOLUME_CONTROL shl 8) or v.channels.first(), v.unitIndex)
    }

    /** Sets the DAC's volume (1/256 dB, snapped to what it accepts) on every channel it controls. */
    @Synchronized
    fun writeVolume(level: Int) {
        val v = volume ?: return
        if (closed) return
        val snapped = v.snap(level)
        val data = byteArrayOf(snapped.toByte(), (snapped shr 8).toByte())
        for (ch in v.channels) {
            connection.controlTransfer(
                DIR_OUT_CLASS_INTERFACE, REQ_SET_CUR, (FU_VOLUME_CONTROL shl 8) or ch, v.unitIndex, data, 2, TIMEOUT_MS
            )
        }
    }

    @Synchronized
    fun setPaused(paused: Boolean) { if (!closed) iso.setPaused(paused) }

    @Synchronized
    fun flush() { if (!closed) iso.flush() }

    @Synchronized
    fun bufferedBytes(): Int = if (closed) 0 else iso.bufferedBytes()

    /** The samples the DAC has just played (not the newest queued ones), for the visualizer. */
    // Synchronized with close(): the visualizer calls this from its own thread, and without that a
    // snapshot could land on the native stream while close() is deleting it.
    @Synchronized
    fun snapshot(out: ShortArray): Boolean = !closed && iso.snapshot(out)

    @Synchronized
    fun positionFrames(): Long = if (closed) 0 else iso.positionFrames()

    @Synchronized
    fun underruns(): Long = if (closed) 0 else iso.underruns()

    fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            iso.stop()
            iso.destroy()
        }
        // Talking to the kernel can take a while, and only the one caller that got past the flag
        // touches the connection, so it happens outside the monitor: the owner's next write is not
        // held up by it. Alt 0 is the zero-bandwidth setting: tell the DAC the stream is over before letting go.
        idleSetting?.let { runCatching { connection.setInterface(it) } }
        claimed.forEach { runCatching { connection.releaseInterface(it) } }
        connection.close()
    }

    companion object {
        private const val TAG = "UsbAudioStream"
        private const val SCRATCH_BYTES = 64 * 1024
        private const val TIMEOUT_MS = 1000
        private const val SETTLE_MS = 30L

        // Class-specific control requests (USB Audio Class 1.0 / 2.0)
        private const val REQ_SET_CUR = 0x01
        private const val REQ_GET_CUR = 0x01
        private const val REQ_GET_RANGE = 0x02
        private const val REQ_GET_MIN = 0x82
        private const val REQ_GET_MAX = 0x83
        private const val REQ_GET_RES = 0x84
        private const val FU_MUTE_CONTROL = 0x01
        private const val FU_VOLUME_CONTROL = 0x02
        private const val CS_SAM_FREQ_CONTROL = 0x01
        private const val DIR_OUT_CLASS_INTERFACE = 0x21
        private const val DIR_IN_CLASS_INTERFACE = 0xA1
        private const val DIR_OUT_CLASS_ENDPOINT = 0x22

        /** True for a device with an audio streaming interface that can receive isochronous data. */
        fun hasAudioOutput(device: UsbDevice): Boolean =
            (0 until device.interfaceCount).any { n ->
                val i = device.getInterface(n)
                i.interfaceClass == UsbConstants.USB_CLASS_AUDIO && i.interfaceSubclass == 2 &&
                    (0 until i.endpointCount).any { e ->
                        val ep = i.getEndpoint(e)
                        ep.direction == UsbConstants.USB_DIR_OUT && ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC
                    }
            }

        /**
         * Opens [device] for [rate] Hz, [channels] channels of [sourceBytes]-byte little-endian PCM.
         * Returns null (with the reason in [onIssue]) when the DAC cannot take that stream as is.
         */
        fun open(
            usb: UsbManager,
            device: UsbDevice,
            rate: Int,
            channels: Int,
            sourceBytes: Int,
            onIssue: (String) -> Unit
        ): UsbAudioStream? {
            val connection = usb.openDevice(device)
            if (connection == null) {
                onIssue("Could not open the USB device")
                return null
            }
            val claimed = mutableListOf<UsbInterface>()
            var iso: UsbIsoStream? = null
            fun abort(reason: String): UsbAudioStream? {
                onIssue(reason)
                Log.w(TAG, reason)
                iso?.destroy()
                claimed.forEach { runCatching { connection.releaseInterface(it) } }
                connection.close()
                return null
            }

            val raw = connection.rawDescriptors ?: return abort("The DAC did not return its descriptors")
            val topology = UacDescriptors.parse(raw) ?: return abort("Not a USB audio device")

            fun findInterface(id: Int, alt: Int): UsbInterface? =
                (0 until device.interfaceCount).map { device.getInterface(it) }
                    .firstOrNull { it.id == id && it.alternateSetting == alt }

            val control = findInterface(topology.controlInterface, 0)
                ?: return abort("The DAC has no audio control interface")
            if (!connection.claimInterface(control, true)) return abort("Could not claim the audio control interface")
            claimed += control

            // UAC2 DACs report rates through the clock entity, UAC1 in the format descriptor.
            val clockRanges = HashMap<Int, List<RateRange>>()
            fun supportsRate(alt: StreamAlt): Boolean {
                alt.rates?.let { list -> return list.any { it.contains(rate) } }
                val clock = topology.clockFor(alt.terminalLink) ?: return true
                val ranges = clockRanges.getOrPut(clock) {
                    queryRates(connection, clock, topology.controlInterface)
                }
                // A DAC that will not list its ranges is tried anyway; the read-back below decides.
                return ranges.isEmpty() || ranges.any { it.contains(rate) }
            }

            topology.alts.forEach {
                Log.i(
                    TAG, "alt ${it.interfaceNumber}.${it.altSetting}: ${it.channels}ch ${it.bitResolution}/" +
                        "${it.subframeBytes * 8} formats=0x${it.formats.toString(16)} pcm=${it.isPcm} " +
                        "ep=0x${it.dataEndpoint.toString(16)} fb=0x${it.feedbackEndpoint.toString(16)} " +
                        "sync=${it.syncType} term=${it.terminalLink}"
                )
            }
            val candidates = topology.alts.filter {
                it.isPcm && it.channels == channels && !it.implicitFeedback && it.subframeBytes >= sourceBytes &&
                    // A 32-bit source in a slot that only carries 24 significant bits would lose its low byte.
                    it.bitResolution >= sourceBytes * 8 &&
                    it.maxPacketBytes > 0 && supportsRate(it)
            }
            val alt = chooseAlt(candidates, sourceBytes)
                ?.also { Log.i(TAG, "chose alt ${it.interfaceNumber}.${it.altSetting}") }
                ?: return abort(
                    "The DAC offers no ${channels}-channel PCM setting at $rate Hz " +
                        "(${sourceBytes * 8}-bit source)"
                )

            val stream = findInterface(alt.interfaceNumber, alt.altSetting)
                ?: return abort("Alternate setting ${alt.altSetting} is missing from the interface list")
            if (!connection.claimInterface(stream, true)) return abort("Could not claim the audio streaming interface")
            claimed += stream

            // Same order as the kernel's driver: start from the idle (zero-bandwidth) setting, set the
            // clock there, and only then switch the streaming setting on. UAC1 keeps its rate control
            // on the streaming endpoint, so it can only be set once that setting is active.
            findInterface(alt.interfaceNumber, 0)?.let { connection.setInterface(it) }
            val volume = prepareOutputControls(connection, topology, alt)
            if (alt.uacVersion == 2 && !setSampleRate(connection, topology, alt, rate)) {
                return abort("The DAC did not accept a sample rate of $rate Hz")
            }
            Thread.sleep(SETTLE_MS)
            if (!connection.setInterface(stream)) return abort("Could not select the DAC's alternate setting")
            if (alt.uacVersion != 2 && !setSampleRate(connection, topology, alt, rate)) {
                return abort("The DAC did not accept a sample rate of $rate Hz")
            }
            Thread.sleep(SETTLE_MS)

            val s = UsbIsoStream(
                connection.fileDescriptor, alt.dataEndpoint, alt.maxPacketBytes, alt.interval,
                channels, sourceBytes, alt.subframeBytes, rate,
                alt.feedbackEndpoint, alt.feedbackMaxPacket
            )
            iso = s
            if (!s.isValid) return abort("The native USB audio library is not available")
            s.setPaused(true)
            if (!s.start()) return abort("The USB audio stream failed to start")

            val sync = when (alt.syncType) { 1 -> "async"; 2 -> "adaptive"; else -> "sync" }
            val fb = if (alt.feedbackEndpoint != 0) "+feedback" else ""
            val description = "UAC${alt.uacVersion} $rate Hz, ${alt.bitResolution}-bit in " +
                "${alt.subframeBytes * 8}-bit slots, ${channels}ch, $sync$fb"
            Log.i(TAG, "opened ${device.deviceName}: $description")
            return UsbAudioStream(
                connection, claimed, s, findInterface(alt.interfaceNumber, 0),
                rate, channels, sourceBytes, description, volume
            )
        }

        /** The decision point: which of the DAC's compatible settings to use. Fewest padding bits first. */
        private fun chooseAlt(candidates: List<StreamAlt>, sourceBytes: Int): StreamAlt? =
            candidates.minWithOrNull(
                compareBy<StreamAlt> { it.subframeBytes - sourceBytes }
                    .thenBy { it.bitResolution }
                    .thenBy { it.altSetting }
            )

        /**
         * Android's own USB audio driver normally unmutes the DAC when playback starts; with that
         * driver detached nobody does, and a muted DAC shows signal on its display but is silent.
         * So the playback path's feature unit is unmuted here.
         *
         * The volume is deliberately NOT touched: forcing 0 dB (full scale) is right for a DAC with
         * its own knob but blasts a portable dongle, whose only volume is this control. What is
         * returned is the control's range, so [UsbDirectController] can pick the starting level and
         * the phone's volume keys can drive it.
         */
        private fun prepareOutputControls(
            connection: UsbDeviceConnection,
            topology: UacDescriptors.Topology,
            alt: StreamAlt
        ): VolumeControl? {
            val unit = topology.featureUnits.firstOrNull { it.sourceId == alt.terminalLink }
            if (unit == null) {
                Log.i(TAG, "no feature unit after terminal ${alt.terminalLink} (units: ${topology.featureUnits})")
                return null
            }
            Log.i(TAG, "feature unit ${unit.id}: mute channels ${unit.muteChannels}, volume channels ${unit.volumeChannels}")
            val index = (unit.id shl 8) or topology.controlInterface
            val uac2 = topology.uacVersion == 2

            for (ch in unit.muteChannels) {
                val value = (FU_MUTE_CONTROL shl 8) or ch
                val before = readByte(connection, value, index)
                val set = connection.controlTransfer(
                    DIR_OUT_CLASS_INTERFACE, REQ_SET_CUR, value, index, byteArrayOf(0), 1, TIMEOUT_MS
                )
                Log.i(TAG, "mute ch$ch: was $before, set off -> $set, now ${readByte(connection, value, index)}")
            }
            val first = unit.volumeChannels.firstOrNull() ?: return null
            val range = volumeRange(connection, uac2, (FU_VOLUME_CONTROL shl 8) or first, index)
            if (range == null || range.first >= range.second) {
                Log.i(TAG, "volume: range unknown or fixed ($range), left alone")
                return null
            }
            val now = readShort(connection, REQ_GET_CUR, (FU_VOLUME_CONTROL shl 8) or first, index)
            Log.i(TAG, "volume: channels ${unit.volumeChannels}, now $now, range ${range.first}..${range.second} step ${range.third} (/256 dB)")
            return VolumeControl(index, unit.volumeChannels, range.first, range.second, range.third)
        }

        private fun readByte(connection: UsbDeviceConnection, value: Int, index: Int): Int? {
            val b = ByteArray(1)
            val n = connection.controlTransfer(DIR_IN_CLASS_INTERFACE, REQ_GET_CUR, value, index, b, 1, TIMEOUT_MS)
            return if (n == 1) b[0].toInt() else null
        }

        private fun readShort(connection: UsbDeviceConnection, request: Int, value: Int, index: Int): Int? {
            val b = ByteArray(2)
            val n = connection.controlTransfer(DIR_IN_CLASS_INTERFACE, request, value, index, b, 2, TIMEOUT_MS)
            if (n < 2) return null
            return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        }

        /**
         * Lowest level, highest level and step the DAC accepts, in 1/256 dB.
         * UAC2 has GET_RANGE (a list of sub-ranges); UAC1 has GET_MIN, GET_MAX and GET_RES.
         */
        private fun volumeRange(
            connection: UsbDeviceConnection, uac2: Boolean, value: Int, index: Int
        ): Triple<Int, Int, Int>? {
            if (!uac2) {
                val min = readShort(connection, REQ_GET_MIN, value, index) ?: return null
                val max = readShort(connection, REQ_GET_MAX, value, index) ?: return null
                val res = readShort(connection, REQ_GET_RES, value, index) ?: 1
                return Triple(min, max, res.coerceAtLeast(1))
            }
            val b = ByteArray(2 + 6 * 8)
            val n = connection.controlTransfer(
                DIR_IN_CLASS_INTERFACE, REQ_GET_RANGE, value, index, b, b.size, TIMEOUT_MS
            )
            if (n < 8) return null
            val bb = ByteBuffer.wrap(b, 0, n).order(ByteOrder.LITTLE_ENDIAN)
            val count = bb.short.toInt() and 0xFFFF
            var lo: Int? = null
            var hi: Int? = null
            var res = 0
            for (i in 0 until count) {
                if (bb.remaining() < 6) break
                val mn = bb.short.toInt()
                val mx = bb.short.toInt()
                val rs = bb.short.toInt()
                if (lo == null || mn < lo) lo = mn
                if (hi == null || mx > hi) hi = mx
                if (rs > 0 && (res == 0 || rs < res)) res = rs
            }
            if (lo == null || hi == null) return null
            return Triple(lo, hi, res.coerceAtLeast(1))
        }

        private fun queryRates(connection: UsbDeviceConnection, clockId: Int, controlInterface: Int): List<RateRange> {
            val buf = ByteArray(2 + 12 * 32)
            val n = connection.controlTransfer(
                DIR_IN_CLASS_INTERFACE, REQ_GET_RANGE, CS_SAM_FREQ_CONTROL shl 8,
                (clockId shl 8) or controlInterface, buf, buf.size, TIMEOUT_MS
            )
            if (n < 2) return emptyList()
            val bb = ByteBuffer.wrap(buf, 0, n).order(ByteOrder.LITTLE_ENDIAN)
            val count = bb.short.toInt() and 0xFFFF
            val out = mutableListOf<RateRange>()
            for (i in 0 until count) {
                if (bb.remaining() < 12) break
                out += RateRange(bb.int, bb.int, bb.int)
            }
            return out
        }

        private fun setSampleRate(
            connection: UsbDeviceConnection,
            topology: UacDescriptors.Topology,
            alt: StreamAlt,
            rate: Int
        ): Boolean {
            if (alt.uacVersion == 2) {
                val clock = topology.clockFor(alt.terminalLink) ?: return true
                val index = (clock shl 8) or topology.controlInterface
                val data = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(rate).array()
                val set = connection.controlTransfer(
                    DIR_OUT_CLASS_INTERFACE, REQ_SET_CUR, CS_SAM_FREQ_CONTROL shl 8, index, data, 4, TIMEOUT_MS
                )
                val back = ByteArray(4)
                val got = connection.controlTransfer(
                    DIR_IN_CLASS_INTERFACE, REQ_GET_CUR, CS_SAM_FREQ_CONTROL shl 8, index, back, 4, TIMEOUT_MS
                )
                if (got == 4) {
                    val actual = ByteBuffer.wrap(back).order(ByteOrder.LITTLE_ENDIAN).int
                    Log.i(TAG, "clock $clock: asked $rate Hz, set=$set, now $actual Hz")
                    return actual == rate
                }
                // Cannot read the clock back: accept it if the write itself went through.
                return set == 4
            }
            // UAC1: the rate is a control on the streaming endpoint. A DAC with one fixed rate per
            // alternate setting may reject it, in which case the rate in the descriptor stands.
            val data = byteArrayOf(rate.toByte(), (rate shr 8).toByte(), (rate shr 16).toByte())
            val set = connection.controlTransfer(
                DIR_OUT_CLASS_ENDPOINT, REQ_SET_CUR, CS_SAM_FREQ_CONTROL shl 8, alt.dataEndpoint, data, 3, TIMEOUT_MS
            )
            if (set < 0) Log.i(TAG, "UAC1 endpoint rate control rejected; relying on the descriptor rate")
            return true
        }
    }
}
