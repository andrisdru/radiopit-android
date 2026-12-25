package com.radiopit.usb

/**
 * Parser for the USB Audio Class (UAC1 and UAC2) part of a device's raw configuration descriptor.
 *
 * Only what is needed to play PCM to an isochronous OUT endpoint is extracted: every AudioStreaming
 * alternate setting with its channel count, sample size, endpoint timing and (for UAC1) the list of
 * sample rates, plus the AudioControl entities needed to find the clock that UAC2 wants told the
 * sample rate. Everything else (mixers, feature units, MIDI, input streams) is skipped.
 */
object UacDescriptors {

    private const val TYPE_CONFIG = 2
    private const val TYPE_INTERFACE = 4
    private const val TYPE_ENDPOINT = 5
    private const val TYPE_CS_INTERFACE = 0x24

    private const val CLASS_AUDIO = 1
    private const val SUBCLASS_CONTROL = 1
    private const val SUBCLASS_STREAMING = 2
    private const val PROTOCOL_UAC2 = 0x20

    // AudioControl subtypes
    private const val AC_INPUT_TERMINAL = 0x02
    private const val AC_FEATURE_UNIT = 0x06
    private const val UAC2_CLOCK_SOURCE = 0x0A
    private const val UAC2_CLOCK_SELECTOR = 0x0B

    // AudioStreaming subtypes
    private const val AS_GENERAL = 0x01
    private const val AS_FORMAT_TYPE = 0x02

    /** A supported sample rate, either one exact rate (min == max) or a stepped range. */
    data class RateRange(val min: Int, val max: Int, val step: Int) {
        fun contains(rate: Int): Boolean = when {
            rate < min || rate > max -> false
            min == max -> true
            step <= 0 -> true
            else -> (rate - min) % step == 0
        }
    }

    /** One AudioStreaming alternate setting that carries PCM to the device. */
    data class StreamAlt(
        val interfaceNumber: Int,
        val altSetting: Int,
        val uacVersion: Int,
        val channels: Int,
        /** Bytes per sample in the USB packet: 2, 3 or 4. */
        val subframeBytes: Int,
        /** Significant bits inside that subframe. */
        val bitResolution: Int,
        /** UAC1 lists its rates in the descriptor; null for UAC2, which has to be asked. */
        val rates: List<RateRange>?,
        val terminalLink: Int,
        val dataEndpoint: Int,
        /** Bytes the endpoint can move per service interval, high-bandwidth multiplier included. */
        val maxPacketBytes: Int,
        val interval: Int,
        /** 1 = asynchronous, 2 = adaptive, 3 = synchronous (bmAttributes bits 2..3). */
        val syncType: Int,
        /** Explicit feedback endpoint (IN) paired with an asynchronous data endpoint, or 0. */
        val feedbackEndpoint: Int,
        val feedbackMaxPacket: Int,
        /** The device wants its rate from a paired input stream; not supported here. */
        val implicitFeedback: Boolean,
        /** UAC2 bmFormats (bit 0 = PCM, bit 31 = raw/DSD data); UAC1 wFormatTag. */
        val formats: Long,
        val isPcm: Boolean
    )

    /**
     * A feature unit: where a DAC exposes mute and volume over USB. [muteChannels] and
     * [volumeChannels] list the channels (0 = master) whose control the host may write.
     */
    data class FeatureUnit(
        val id: Int,
        val sourceId: Int,
        val muteChannels: List<Int>,
        val volumeChannels: List<Int>
    )

    data class Topology(
        val uacVersion: Int,
        val controlInterface: Int,
        val alts: List<StreamAlt>,
        val featureUnits: List<FeatureUnit>,
        /** UAC2 only: audio-streaming terminal id -> the clock entity feeding it. */
        val terminalClock: Map<Int, Int>,
        val clockSources: Set<Int>,
        /** UAC2 only: clock selector id -> its first input, used when no selector query is made. */
        val selectorFirstInput: Map<Int, Int>
    ) {
        /** The clock source entity that times the stream behind [terminalLink], or null (UAC1). */
        fun clockFor(terminalLink: Int): Int? {
            var id = terminalClock[terminalLink] ?: return null
            repeat(4) {
                if (id in clockSources) return id
                id = selectorFirstInput[id] ?: return id
            }
            return id
        }
    }

    private class AltBuilder(val interfaceNumber: Int, val altSetting: Int, val protocol: Int) {
        var channels = 0
        var subframe = 0
        var bits = 0
        var pcm = true
        var rates: List<RateRange>? = null
        var terminalLink = 0
        var dataEndpoint = 0
        var maxPacket = 0
        var interval = 1
        var sync = 0
        var feedbackEndpoint = 0
        var feedbackMaxPacket = 0
        var implicitFeedback = false
        var formats = 0L

        fun build(): StreamAlt? {
            if (channels == 0 || subframe == 0 || dataEndpoint == 0) return null
            return StreamAlt(
                interfaceNumber, altSetting, if (protocol == PROTOCOL_UAC2) 2 else 1,
                channels, subframe, bits, rates, terminalLink, dataEndpoint, maxPacket, interval,
                sync, feedbackEndpoint, feedbackMaxPacket, implicitFeedback, formats, pcm
            )
        }
    }

    fun parse(raw: ByteArray): Topology? {
        var controlInterface = -1
        var uac2 = false
        val alts = mutableListOf<StreamAlt>()
        val terminalClock = mutableMapOf<Int, Int>()
        val clockSources = mutableSetOf<Int>()
        val selectorFirstInput = mutableMapOf<Int, Int>()
        val featureUnits = mutableListOf<FeatureUnit>()

        var ifaceClass = -1
        var ifaceSubclass = -1
        var builder: AltBuilder? = null
        var sawConfig = false

        fun flush() {
            builder?.build()?.let { alts += it }
            builder = null
        }

        var pos = 0
        while (pos + 2 <= raw.size) {
            val len = raw[pos].toInt() and 0xFF
            if (len < 2 || pos + len > raw.size) break
            val type = raw[pos + 1].toInt() and 0xFF
            fun u8(i: Int) = raw[pos + i].toInt() and 0xFF
            fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
            fun u24(i: Int) = u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16)
            fun u32(i: Int) = (u24(i).toLong()) or (u8(i + 3).toLong() shl 24)

            when (type) {
                TYPE_CONFIG -> {
                    // Only the first configuration is parsed; audio devices have one.
                    if (sawConfig) break
                    sawConfig = true
                }

                TYPE_INTERFACE -> {
                    flush()
                    ifaceClass = u8(5)
                    ifaceSubclass = u8(6)
                    val protocol = u8(7)
                    if (ifaceClass == CLASS_AUDIO) {
                        if (ifaceSubclass == SUBCLASS_CONTROL && controlInterface < 0) {
                            controlInterface = u8(2)
                            uac2 = protocol == PROTOCOL_UAC2
                        } else if (ifaceSubclass == SUBCLASS_STREAMING && u8(3) != 0) {
                            // Alt 0 is the zero-bandwidth setting and carries no endpoints.
                            builder = AltBuilder(u8(2), u8(3), protocol)
                        }
                    }
                }

                TYPE_CS_INTERFACE -> if (ifaceClass == CLASS_AUDIO && len >= 4) {
                    val sub = u8(2)
                    if (ifaceSubclass == SUBCLASS_CONTROL) {
                        if (sub == AC_FEATURE_UNIT) parseFeatureUnit(raw, pos, len, uac2)?.let { featureUnits += it }
                        if (uac2) when (sub) {
                            // bTerminalID, wTerminalType, bAssocTerminal, bCSourceID
                            AC_INPUT_TERMINAL -> if (len >= 8) terminalClock[u8(3)] = u8(7)
                            UAC2_CLOCK_SOURCE -> clockSources += u8(3)
                            // bClockID, bNrInPins, baCSourceID[...]
                            UAC2_CLOCK_SELECTOR -> if (len >= 6 && u8(4) > 0) selectorFirstInput[u8(3)] = u8(5)
                        }
                    } else if (ifaceSubclass == SUBCLASS_STREAMING) {
                        val b = builder
                        if (b != null) when (sub) {
                            AS_GENERAL -> if (b.protocol == PROTOCOL_UAC2) {
                                // bTerminalLink, bmControls, bFormatType, bmFormats[4], bNrChannels
                                if (len >= 16) {
                                    b.terminalLink = u8(3)
                                    b.formats = u32(6)
                                    b.pcm = (b.formats and 1L) != 0L
                                    b.channels = u8(10)
                                }
                            } else if (len >= 7) {
                                // bTerminalLink, bDelay, wFormatTag (1 = PCM)
                                b.terminalLink = u8(3)
                                b.formats = u16(5).toLong()
                                b.pcm = u16(5) == 1
                            }

                            AS_FORMAT_TYPE -> if (u8(3) == 1) { // FORMAT_TYPE_I
                                if (b.protocol == PROTOCOL_UAC2) {
                                    if (len >= 6) { b.subframe = u8(4); b.bits = u8(5) }
                                } else if (len >= 8) {
                                    b.channels = u8(4)
                                    b.subframe = u8(5)
                                    b.bits = u8(6)
                                    val count = u8(7)
                                    b.rates = if (count == 0) {
                                        if (len >= 14) listOf(RateRange(u24(8), u24(11), 0)) else emptyList()
                                    } else {
                                        (0 until count).filter { 8 + it * 3 + 3 <= len }
                                            .map { u24(8 + it * 3).let { r -> RateRange(r, r, 0) } }
                                    }
                                }
                            }
                        }
                    }
                }

                TYPE_ENDPOINT -> {
                    val b = builder
                    if (b != null && len >= 7) {
                        val address = u8(2)
                        val attrs = u8(3)
                        val isIso = (attrs and 3) == 1
                        val raw16 = u16(4)
                        val packet = (raw16 and 0x7FF) * (1 + ((raw16 shr 11) and 3))
                        val usage = (attrs shr 4) and 3
                        if (isIso) {
                            if ((address and 0x80) == 0) {
                                b.dataEndpoint = address
                                b.maxPacket = packet
                                b.interval = u8(6).coerceAtLeast(1)
                                b.sync = (attrs shr 2) and 3
                            } else if (usage == 1) {
                                b.feedbackEndpoint = address
                                b.feedbackMaxPacket = packet
                            } else if (usage == 2) {
                                b.implicitFeedback = true
                            }
                        }
                    }
                }
            }
            pos += len
        }
        flush()

        if (controlInterface < 0 || alts.isEmpty()) return null
        return Topology(
            if (uac2) 2 else 1, controlInterface, alts, featureUnits,
            terminalClock, clockSources, selectorFirstInput
        )
    }

    /**
     * UAC2: bUnitID, bSourceID, then 4-byte bmaControls per channel (2 bits per control:
     * 01 = read-only, 11 = writable; mute is bits 0-1, volume bits 2-3).
     * UAC1: bUnitID, bSourceID, bControlSize, then bControlSize bytes per channel (1 bit per
     * control: mute is bit 0, volume bit 1).
     */
    private fun parseFeatureUnit(raw: ByteArray, pos: Int, len: Int, uac2: Boolean): FeatureUnit? {
        fun u8(i: Int) = raw[pos + i].toInt() and 0xFF
        if (len < 7) return null
        val mute = mutableListOf<Int>()
        val volume = mutableListOf<Int>()
        if (uac2) {
            var ch = 0
            var at = 5
            while (at + 4 <= len - 1) { // the last byte is iFeature
                val controls = u8(at) or (u8(at + 1) shl 8) or (u8(at + 2) shl 16) or (u8(at + 3) shl 24)
                if ((controls and 0x3) == 0x3) mute += ch
                if (((controls shr 2) and 0x3) == 0x3) volume += ch
                ch++
                at += 4
            }
        } else {
            val size = u8(5)
            if (size < 1) return null
            var ch = 0
            var at = 6
            while (at + size <= len - 1) {
                val controls = u8(at)
                if ((controls and 0x1) != 0) mute += ch
                if ((controls and 0x2) != 0) volume += ch
                ch++
                at += size
            }
        }
        return FeatureUnit(u8(3), u8(4), mute, volume)
    }
}
