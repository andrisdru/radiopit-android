package com.radiopit.data.util

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Tracks
import androidx.media3.extractor.metadata.icy.IcyHeaders
import com.radiopit.data.model.RadioBrowserStation
import com.radiopit.data.model.Station

/**
 * What the station is actually sending: the codec and, when it is known, the bitrate.
 *
 * This is the source side of the chain. With "USB direct output" on, the output side (what reaches
 * the DAC) is shown separately; together they tell a listener how good a stream can possibly sound,
 * which a bit-perfect path alone does not.
 */
data class StreamInfo(
    val codec: String,
    /** Nominal bitrate in kbps, or null when neither the station nor the container says. */
    val bitrateKbps: Int?,
    /** FLAC and friends: a bitrate would only describe how well it compresses, so say "lossless". */
    val lossless: Boolean
) {
    /** "MP3 · 128 kbps", "FLAC · lossless", or just "AAC" when the bitrate is unknown. */
    val label: String
        get() = listOfNotNull(
            codec,
            when {
                lossless -> "lossless"
                bitrateKbps != null -> "$bitrateKbps kbps"
                else -> null
            }
        ).joinToString(" · ")

    companion object {
        /** Reads the selected audio track, or null while nothing is playing or the format is not known yet. */
        fun from(tracks: Tracks): StreamInfo? {
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) return from(group.getTrackFormat(i))
                }
            }
            return null
        }

        fun from(format: Format): StreamInfo? {
            val mime = format.sampleMimeType ?: format.containerMimeType ?: return null
            val (codec, lossless) = describe(mime, format.codecs)
            return StreamInfo(codec, if (lossless) null else bitrateKbps(format), lossless)
        }

        /** Codec name and whether it is lossless; unknown types fall back to the MIME subtype. */
        internal fun describe(mime: String, codecs: String?): Pair<String, Boolean> = when (mime) {
            MimeTypes.AUDIO_MPEG -> "MP3" to false
            MimeTypes.AUDIO_MPEG_L2 -> "MP2" to false
            MimeTypes.AUDIO_AAC -> (if (codecs.isHeAac()) "HE-AAC" else "AAC") to false
            MimeTypes.AUDIO_FLAC -> "FLAC" to true
            MimeTypes.AUDIO_ALAC -> "ALAC" to true
            MimeTypes.AUDIO_RAW -> "PCM" to true
            MimeTypes.AUDIO_VORBIS -> "Vorbis" to false
            MimeTypes.AUDIO_OPUS -> "Opus" to false
            MimeTypes.AUDIO_AC3 -> "AC-3" to false
            MimeTypes.AUDIO_E_AC3 -> "E-AC-3" to false
            else -> mime.substringAfter('/').uppercase() to false
        }

        // AAC audio object types 5 (SBR) and 29 (SBR + parametric stereo) are the "HE" profiles. Only
        // HLS and MP4 say so; a plain ADTS/Icecast "aac+" stream announces LC and keeps SBR implicit,
        // so those show as "AAC" even when they are HE-AAC.
        private fun String?.isHeAac(): Boolean =
            this != null && (contains("mp4a.40.5") || contains("mp4a.40.29"))

        /**
         * Shoutcast/Icecast announce the bitrate in an `icy-br` header, which is the only place a live
         * MP3 stream states it; a container or HLS variant may carry its own. Anything under 8 kbps is
         * treated as noise rather than a real figure.
         */
        private fun bitrateKbps(format: Format): Int? {
            val icy = format.metadata?.let { m ->
                (0 until m.length()).map { m[it] }.filterIsInstance<IcyHeaders>().firstOrNull()?.bitrate
            }
            val bps = listOf(icy, format.averageBitrate, format.bitrate, format.peakBitrate)
                .firstOrNull { it != null && it != Format.NO_VALUE && it >= 8_000 } ?: return null
            return Math.round(bps / 1000f)
        }
    }
}

/**
 * The station tile's info line: what the stream is, from the catalogue until a player has measured
 * it (the server overwrites the fields then). Null when nothing is known, so the tile shows no line
 * rather than a guess.
 */
fun Station.streamInfoLabel(): String? {
    val c = codec?.trim()?.takeIf { it.isNotEmpty() && !it.equals("UNKNOWN", ignoreCase = true) }
    val kbps = bitrate?.takeIf { it > 0 }
    return when {
        c != null -> StreamInfo(c, kbps, lossless).label
        lossless -> "Lossless"
        kbps != null -> "$kbps kbps"
        else -> null
    }
}

/**
 * The server derives a `lossless` tag for the directory (backend/src/directory/query.js
 * `isLossless`) but serves upstream's record untouched, so the same rule is applied here to the
 * fields that do arrive: FLAC, Ogg at 700 kbps or more, or a flac/lossless tag on an Ogg or
 * codec-less station; never when the codec says it is lossy.
 */
fun RadioBrowserStation.isLossless(): Boolean {
    val tagList = tags.split(',').map { it.trim().lowercase() }
    val claimed = "lossless" in tagList || "flac" in tagList
    return when (codec.trim().uppercase()) {
        "FLAC" -> true
        "OGG" -> bitrate >= 700 || claimed
        "", "UNKNOWN" -> claimed
        else -> false
    }
}
