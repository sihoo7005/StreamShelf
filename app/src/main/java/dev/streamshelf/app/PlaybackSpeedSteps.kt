package dev.streamshelf.app

import kotlin.math.roundToInt

/**
 * Playback speed is stored as hundredths so +/- and presets never accumulate
 * floating-point errors. The UI moves in exact 0.05x increments.
 */
object PlaybackSpeedSteps {
    const val MIN = 25
    const val MAX = 300
    const val STEP = 5
    const val PROGRESS_MAX = (MAX - MIN) / STEP
    val presets = intArrayOf(100, 125, 150, 200, 300)

    fun clampHundredths(hundredths: Int): Int {
        val raw = hundredths.coerceIn(MIN, MAX)
        return (MIN + (((raw - MIN).toFloat() / STEP).roundToInt() * STEP))
            .coerceIn(MIN, MAX)
    }
    fun asHundredths(speed: Float): Int = clampHundredths((speed * 100f).roundToInt())
    fun asSpeed(hundredths: Int): Float = clampHundredths(hundredths) / 100f
    fun fromProgress(progress: Int): Int = MIN + progress.coerceIn(0, PROGRESS_MAX) * STEP
    fun toProgress(hundredths: Int): Int = (clampHundredths(hundredths) - MIN) / STEP
    fun step(hundredths: Int, direction: Int): Int =
        clampHundredths(hundredths + STEP * direction)
}
