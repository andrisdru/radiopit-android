package com.radiopit.audiofx

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A 10-band graphic equalizer that runs inside ExoPlayer's audio pipeline, matching the web
 * player's Web Audio EQ band-for-band (see `web/public/viz/viz.js`): the same center frequencies,
 * the same Q, and the same lowshelf / 8x peaking / highshelf topology.
 *
 * The platform [android.media.audiofx.Equalizer] was used before, but its band count and center
 * frequencies are chosen by the device (usually 5), so a preset built for the web player could not
 * be reproduced on Android. Doing the filtering ourselves makes the two players sound the same.
 *
 * Filters are RBJ cookbook biquads in direct form I, one cascade per channel, computed in double
 * precision. Gains are pushed from the UI thread and picked up by the audio thread on the next
 * buffer; coefficient changes take effect without resetting filter state.
 */
class EqualizerProcessor : BaseAudioProcessor() {

    companion object {
        /** Band center frequencies (Hz) — identical to EQ_FREQS in viz.js. */
        val FREQS = intArrayOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

        /** Matches `f.Q.value = 1.1` in viz.js. */
        private const val Q = 1.1

        const val MIN_GAIN_DB = -12f
        const val MAX_GAIN_DB = 12f
    }

    @Volatile private var gainsDb = FloatArray(FREQS.size)
    @Volatile private var enabled = false
    @Volatile private var coeffsDirty = true

    // [channel][band]
    private var filters: Array<Array<Biquad>> = emptyArray()
    private var sampleRate = 0
    private var channelCount = 0

    /** Replaces the current gains (dB, one per [FREQS] band). Safe to call from any thread. */
    fun setGains(gains: FloatArray) {
        gainsDb = FloatArray(FREQS.size) { i ->
            gains.getOrElse(i) { 0f }.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
        }
        coeffsDirty = true
    }

    fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        // ExoPlayer decodes to 16-bit PCM for everything we stream; anything else (float output,
        // or a passthrough/offload format) is handed back unhandled so the sink skips us.
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        filters = Array(channelCount) { Array(FREQS.size) { Biquad() } }
        coeffsDirty = true
        return inputAudioFormat
    }

    /**
     * Stay active for every supported format rather than only when a band is boosted: the sink
     * would otherwise have to be reconfigured to pick the processor up, so toggling the EQ mid-song
     * would not be heard until the next track.
     */
    override fun isActive(): Boolean = outputAudioFormat.encoding == C.ENCODING_PCM_16BIT

    override fun queueInput(inputBuffer: ByteBuffer) {
        val position = inputBuffer.position()
        val limit = inputBuffer.limit()
        if (limit <= position) return

        val output = replaceOutputBuffer(limit - position)

        if (!enabled || channelCount == 0) {
            output.put(inputBuffer)
        } else {
            if (coeffsDirty) updateCoefficients()
            var i = position
            var channel = 0
            while (i + 1 < limit) {
                val x = inputBuffer.getShort(i).toDouble()
                var y = x
                for (biquad in filters[channel]) y = biquad.process(y)
                output.putShort(y.coerceIn(-32768.0, 32767.0).toInt().toShort())
                i += 2
                channel = (channel + 1) % channelCount
            }
            inputBuffer.position(limit)
        }

        output.flip()
    }

    override fun onFlush() {
        for (chain in filters) for (biquad in chain) biquad.reset()
    }

    override fun onReset() {
        filters = emptyArray()
        sampleRate = 0
        channelCount = 0
    }

    private fun updateCoefficients() {
        coeffsDirty = false
        if (sampleRate <= 0) return
        val gains = gainsDb
        for (band in FREQS.indices) {
            val type = when (band) {
                0 -> ShelfType.LOW
                FREQS.size - 1 -> ShelfType.HIGH
                else -> ShelfType.PEAKING
            }
            val c = coefficients(type, FREQS[band].toDouble(), gains[band].toDouble(), sampleRate)
            for (chain in filters) chain[band].setCoefficients(c)
        }
    }

    private enum class ShelfType { LOW, PEAKING, HIGH }

    /** RBJ audio-EQ-cookbook coefficients, normalized by a0. Shelves use S = 1, as Web Audio does. */
    private fun coefficients(type: ShelfType, freq: Double, gainDb: Double, sampleRate: Int): DoubleArray {
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * freq / sampleRate
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)

        val b0: Double; val b1: Double; val b2: Double
        val a0: Double; val a1: Double; val a2: Double

        when (type) {
            ShelfType.PEAKING -> {
                val alpha = sinW0 / (2.0 * Q)
                b0 = 1.0 + alpha * a
                b1 = -2.0 * cosW0
                b2 = 1.0 - alpha * a
                a0 = 1.0 + alpha / a
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha / a
            }
            ShelfType.LOW -> {
                val alpha = shelfAlpha(sinW0)
                val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                b0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
                b2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
                a2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha
            }
            ShelfType.HIGH -> {
                val alpha = shelfAlpha(sinW0)
                val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
                b0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
                b2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
                a2 = (a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha
            }
        }

        return doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    /**
     * Shelf alpha for slope S = 1, which is what Web Audio's lowshelf/highshelf use (they ignore Q).
     * The cookbook expression `sin(w0)/2 * sqrt((A + 1/A)(1/S - 1) + 2)` collapses to this at S = 1.
     */
    private fun shelfAlpha(sinW0: Double): Double = sinW0 / 2.0 * sqrt(2.0)

    private class Biquad {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0

        private var x1 = 0.0
        private var x2 = 0.0
        private var y1 = 0.0
        private var y2 = 0.0

        fun setCoefficients(c: DoubleArray) {
            b0 = c[0]; b1 = c[1]; b2 = c[2]; a1 = c[3]; a2 = c[4]
        }

        fun process(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            return y
        }

        fun reset() {
            x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0
        }
    }
}
