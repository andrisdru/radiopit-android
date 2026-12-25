package com.radiopit.ui.screens

import kotlin.math.exp

/**
 * Turns the choppy ~20-30 Hz stream of spectrum snapshots from `VisualizerController` into motion
 * that can be drawn at the display's refresh rate.
 *
 * The visualizer source delivers a new array only every 33-50 ms and each array jumps straight to
 * the new level. [step] is called once per drawn frame instead: every bar eases toward the latest
 * snapshot, rising quickly and falling slowly (the same feel as the web player's analyser
 * smoothing), and a peak marker above each bar drops under gravity like the web's bars mode.
 *
 * All levels are 0..1. The easing uses `1 - exp(-dt / tau)`, so it behaves the same at 60 and 120 Hz.
 */
class SpectrumSmoother {

    /** The bar heights to draw, 0..1. Empty until the first [step] with data. */
    var levels = FloatArray(0)
        private set

    /** The falling peak markers, 0..1, never below the matching [levels] entry. */
    var peaks = FloatArray(0)
        private set

    private var peakVelocity = FloatArray(0)

    /**
     * Advances the animation by [dtSec] seconds toward [target]. An empty [target] (the visualizer
     * stopped or has no data yet) is read as silence, so bars fall away instead of freezing.
     */
    fun step(target: FloatArray, dtSec: Float) {
        val n = if (target.isNotEmpty()) target.size else levels.size
        if (n != levels.size) {
            levels = FloatArray(n)
            peaks = FloatArray(n)
            peakVelocity = FloatArray(n)
        }
        if (n == 0) return

        val dt = dtSec.coerceIn(0f, MAX_DT)
        val rise = 1f - exp(-dt / RISE_TAU)
        val fall = 1f - exp(-dt / FALL_TAU)
        for (i in 0 until n) {
            val goal = if (target.isNotEmpty()) target[i] else 0f
            val current = levels[i]
            val next = current + (goal - current) * (if (goal > current) rise else fall)
            levels[i] = next

            if (next >= peaks[i]) {
                peaks[i] = next
                peakVelocity[i] = 0f
            } else {
                dropPeak(i, dt)
            }
        }
    }

    /**
     * Moves peak marker [i] down for one frame of [dt] seconds, using and updating
     * `peakVelocity[i]` (levels per second).
     *
     * TODO: this is a placeholder with the web's constant gravity. Decide how the marker
     * should fall: a short hang before it drops, a different gravity, or a speed cap. Keep the peak
     * from going below 0.
     */
    private fun dropPeak(i: Int, dt: Float) {
        peakVelocity[i] += GRAVITY * dt
        peaks[i] = (peaks[i] - peakVelocity[i] * dt).coerceAtLeast(0f)
    }

    private companion object {
        const val RISE_TAU = 0.035f // seconds: a bar reaches ~63 % of a louder sample in this long
        const val FALL_TAU = 0.18f  // slower, so bars glide down instead of flickering
        const val GRAVITY = 1.6f    // bar heights per second squared; the web's 0.00045 H/frame at 60 fps
        const val MAX_DT = 0.1f     // a stalled frame must not teleport the bars
    }
}
