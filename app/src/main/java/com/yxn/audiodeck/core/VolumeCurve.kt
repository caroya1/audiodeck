package com.yxn.audiodeck.core

object VolumeCurve {
    const val FULL = 100
    const val MIN_NON_ZERO = 1

    fun clampPercent(percent: Int): Int = percent.coerceIn(0, FULL)

    /**
     * Perceptual slider curve. 100% means "do not override the app's own gain",
     * so callers must skip the setVolume call at 100%. 50% is about -12 dB.
     */
    fun gainForPercent(percent: Int): Float {
        val p = clampPercent(percent) / 100.0
        return (p * p).toFloat()
    }

    fun shouldOverride(percent: Int): Boolean = clampPercent(percent) in 0 until FULL

    fun restoreNonZero(lastNonZero: Int): Int =
        lastNonZero.coerceIn(MIN_NON_ZERO, FULL)
}
