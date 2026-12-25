package com.radiopit.usb

/**
 * A DAC's volume control (the playback feature unit's volume), as the DAC reports it. Levels are in
 * the units the USB Audio Class uses: 1/256 dB, signed, 0 being full scale.
 */
internal class VolumeControl(
    /** `wIndex` for control requests: feature unit id in the high byte, control interface in the low. */
    val unitIndex: Int,
    /** Channels carrying a volume control (0 is the master). The same level is written to each. */
    val channels: List<Int>,
    val minDb256: Int,
    val maxDb256: Int,
    /** Smallest step the DAC accepts. */
    val resDb256: Int
) {
    /** Clamps [level] into the DAC's range and rounds it to a step the DAC accepts. */
    fun snap(level: Int): Int {
        val clamped = level.coerceIn(minDb256, maxDb256)
        val steps = Math.round((clamped - minDb256).toDouble() / resDb256).toInt()
        return (minDb256 + steps * resDb256).coerceIn(minDb256, maxDb256)
    }
}

/**
 * Maps the phone's volume keys onto a DAC's volume. The keys move through [UsbDirectController.VOLUME_STEPS]
 * equal steps; what level each step means is decided here.
 */
internal object UsbVolumeCurve {

    /**
     * The DAC level for [step] (0 is the quietest, [steps] the loudest), in 1/256 dB between
     * [minDb256] and [maxDb256].
     *
     * TODO: choose the curve. The placeholder below spreads the steps evenly over the DAC's
     * whole range, which is poor in practice: a DAC that reports -127 dB at the bottom spends most
     * of its steps below anything audible, and the last audible step is a big jump. Decide how many
     * dB the range should span, whether step 0 means silence, and whether the steps should be even in
     * dB or finer near the top. Whatever you pick, the top step should stay at [maxDb256] (full
     * scale, the bit-perfect level).
     */
    fun levelFor(step: Int, steps: Int, minDb256: Int, maxDb256: Int): Int =
        minDb256 + ((maxDb256 - minDb256).toLong() * step / steps).toInt()

    /** The step whose level is closest to [level]; used to show where an existing DAC volume sits. */
    fun nearestStep(level: Int, steps: Int, minDb256: Int, maxDb256: Int): Int =
        (0..steps).minByOrNull { Math.abs(levelFor(it, steps, minDb256, maxDb256) - level) } ?: steps
}
