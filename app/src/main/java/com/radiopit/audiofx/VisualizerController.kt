package com.radiopit.audiofx

import android.media.audiofx.Visualizer
import com.radiopit.usb.UsbDirectController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.ln
import kotlin.math.sin

/**
 * Emits a small array of normalized (0..1) frequency-band magnitudes for the on-screen visualizer.
 *
 * Two sources, switched automatically:
 * - normally, [android.media.audiofx.Visualizer] on the player's audio session (needs the
 *   RECORD_AUDIO permission, the platform treats output capture as recording);
 * - while USB direct output is playing, the samples the DAC has just played (the driver queues
 *   audio ahead of the DAC and hands this tap back time-aligned, see `snapshot` in usb_audio.cpp). That path
 *   has no Android audio session at all, so there is nothing for the platform Visualizer to attach
 *   to; instead the driver keeps a copy of what it sends and an FFT of it is computed here. No
 *   permission is needed since nothing is being recorded.
 *
 * Both end in the same [magnitudes], shaped identically, so the visualizer modes do not care which
 * one is feeding them.
 */
object VisualizerController {

    private const val USB_FFT_SIZE = 1024 // 512 bins, the same resolution as the platform's maximum
    private const val USB_POLL_MS = 33L   // about 30 frames per second

    // The USB source works in decibels below full scale instead of the platform's 8-bit magnitudes,
    // whose range hides quiet content: anything at or below this level is an empty bar, a full-scale
    // tone is a full bar.
    private const val USB_FLOOR_DB = -75f

    private var visualizer: Visualizer? = null
    private var bars: Int = 48
    private var sessionId: Int = 0
    private var started = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var usbJob: Job? = null
    private var watchJob: Job? = null

    private val _magnitudes = MutableStateFlow(FloatArray(0))
    val magnitudes = _magnitudes.asStateFlow()

    /** True once a source has been successfully started for the current session. */
    val isRunning get() = visualizer != null || usbJob != null

    @Synchronized
    fun start(sessionId: Int, bandCount: Int = 48): Boolean {
        if (sessionId == 0) return false
        stop()
        this.sessionId = sessionId
        bars = bandCount
        started = true
        reroute(UsbDirectController.active)
        // The route can change while the screen is open: a DAC unplugged, or a station whose format
        // the DAC cannot take falls back to the normal path.
        watchJob = scope.launch {
            UsbDirectController.state.map { it.activeInfo != null }.distinctUntilChanged()
                .collect { synchronized(this@VisualizerController) { if (started) reroute(it) } }
        }
        return isRunning
    }

    @Synchronized
    fun stop() {
        started = false
        watchJob?.cancel()
        watchJob = null
        stopUsbTap()
        stopPlatformVisualizer()
        _magnitudes.value = FloatArray(0)
    }

    /** Caller holds the lock. Makes exactly one source feed [magnitudes]. */
    private fun reroute(usbActive: Boolean) {
        if (usbActive) {
            stopPlatformVisualizer()
            if (usbJob == null) startUsbTap()
        } else {
            stopUsbTap()
            if (visualizer == null) startPlatformVisualizer()
        }
    }

    // --- platform Visualizer ---

    private fun startPlatformVisualizer() {
        runCatching {
            val viz = Visualizer(sessionId).apply {
                captureSize = Visualizer.getCaptureSizeRange()[1]
            }
            val rate = Visualizer.getMaxCaptureRate()
            viz.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer, waveform: ByteArray, samplingRate: Int) {}
                    override fun onFftDataCapture(v: Visualizer, fft: ByteArray, samplingRate: Int) {
                        _magnitudes.value = computeBands(fft, bars)
                    }
                },
                rate, /* waveform = */ false, /* fft = */ true
            )
            viz.enabled = true
            visualizer = viz
        }
    }

    private fun stopPlatformVisualizer() {
        runCatching {
            visualizer?.enabled = false
            visualizer?.release()
        }
        visualizer = null
    }

    // --- USB direct tap ---

    private fun startUsbTap() {
        usbJob = scope.launch {
            val n = USB_FFT_SIZE
            val pcm = ShortArray(n)
            val re = FloatArray(n)
            val im = FloatArray(n)
            val window = FloatArray(n) { (0.5 - 0.5 * cos(2.0 * PI * it / (n - 1))).toFloat() }
            val cosT = FloatArray(n / 2) { cos(2.0 * PI * it / n).toFloat() }
            val sinT = FloatArray(n / 2) { -sin(2.0 * PI * it / n).toFloat() }
            while (isActive) {
                val stream = UsbDirectController.currentStream
                if (stream != null && stream.snapshot(pcm)) {
                    for (i in 0 until n) {
                        re[i] = pcm[i] / 32768f * window[i]
                        im[i] = 0f
                    }
                    fftInPlace(re, im, cosT, sinT)
                    _magnitudes.value = computeUsbBands(re, im, bars)
                }
                delay(USB_POLL_MS)
            }
        }
    }

    private fun stopUsbTap() {
        usbJob?.cancel()
        usbJob = null
    }

    /** Iterative radix-2 FFT; [re]/[im] length must be a power of two matching the twiddle tables. */
    private fun fftInPlace(re: FloatArray, im: FloatArray, cosT: FloatArray, sinT: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) { // bit-reversal permutation
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val step = n / len
            var i = 0
            while (i < n) {
                for (k in 0 until half) {
                    val wr = cosT[k * step]
                    val wi = sinT[k * step]
                    val a = i + k
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                }
                i += len
            }
            len = len shl 1
        }
    }

    /**
     * Collapses a windowed FFT into [bars] bars of equal width in frequency, each the average level
     * of its bins in dB below full scale, mapped from [USB_FLOOR_DB]..0 dB onto 0..1.
     */
    private fun computeUsbBands(re: FloatArray, im: FloatArray, bars: Int): FloatArray {
        val bins = re.size / 2
        val binsPerBar = (bins / bars).coerceAtLeast(1)
        // A full-scale sine under a Hann window peaks at N/4 in its bin.
        val full = re.size / 4f
        val out = FloatArray(bars)
        for (b in 0 until bars) {
            var sum = 0f
            var count = 0
            for (k in b * binsPerBar until minOf((b + 1) * binsPerBar, bins)) {
                sum += hypot(re[k], im[k])
                count++
            }
            val level = if (count > 0) sum / count / full else 0f
            val db = 20f * log10(level + 1e-6f)
            out[b] = ((db - USB_FLOOR_DB) / -USB_FLOOR_DB).coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * Collapse the FFT (interleaved real/imag bytes) into [bars] log-scaled, normalized magnitudes.
     */
    private fun computeBands(fft: ByteArray, bars: Int): FloatArray {
        val n = fft.size / 2 // number of complex bins (excluding the packed DC/Nyquist reals)
        if (n <= 0) return FloatArray(bars)
        val out = FloatArray(bars)
        val binsPerBar = (n / bars).coerceAtLeast(1)
        for (b in 0 until bars) {
            var sum = 0f
            var count = 0
            val startBin = b * binsPerBar
            for (k in startBin until (startBin + binsPerBar)) {
                val idx = k * 2
                if (idx + 1 >= fft.size) break
                val re = fft[idx].toFloat()
                val im = fft[idx + 1].toFloat()
                sum += hypot(re, im)
                count++
            }
            val avg = if (count > 0) sum / count else 0f
            // Log compression so quiet content is still visible; normalize to ~0..1.
            out[b] = (ln(1f + avg) / ln(1f + 128f)).coerceIn(0f, 1f)
        }
        return out
    }
}
