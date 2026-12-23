package io.github.angeeinstein.benchlink.core

/**
 * A picture that would come too dark, as the camera's automatic exposure stops early (a Galaxy S24 Ultra's 5x lens at
 * 40 ms, though it can do 117): exposed longer by itself, but only as long as the phone's own movement does not blur it.
 */
object DimLight {
    /**
     * The brightest parts of a picture that is not too dark reach this (of 255), whatever it shows: a dark scene with a
     * lamp in it is as it should be. A darker one is to come up to this, no further: so the pictures of a series at dusk
     * do not jump in brightness.
     */
    const val DARK = 130.0
    /** No longer than this by itself, however still the phone is: what it looks at may move. */
    const val LONGEST_MS = 250.0
    /** Where the phone does not tell how it moves (no gyroscope). */
    const val UNKNOWN_MS = 100.0
    /** Less than this is not worth it. */
    private const val LEAST_GAIN = 1.3

    /** How bright the brightest parts of [s] are: 0.3 % of it is brighter, so a small display counts, a single point does not. */
    fun brightest(s: Sharpness.Small): Double {
        val bins = IntArray(256)
        for (v in s.a) bins[v.toInt().coerceIn(0, 255)]++
        var left = s.a.size * 3 / 1000
        for (i in 255 downTo 0) { left -= bins[i]; if (left < 0) return i.toDouble() }
        return 0.0
    }

    /**
     * The longest exposure (ms) that a phone turning with [radPerS] does not blur: [pxPerRad] is how far (pixels) the
     * picture moves per radian (its focal length in pixels), [side] its longer side in pixels.
     */
    fun stillMs(radPerS: Double?, pxPerRad: Double, side: Int): Double {
        if (radPerS == null || !(pxPerRad > 0)) return UNKNOWN_MS
        val allowed = maxOf(1.5, side / 1000.0)
        return if (radPerS <= 0) LONGEST_MS else minOf(LONGEST_MS, 1000 * allowed / (radPerS * pxPerRad))
    }

    /**
     * How to expose instead of the automatic [autoMs] at [autoIso], whose picture's brightest parts are [bright]; null:
     * as it is. First longer, up to [stillMs] (there is less noise), then with more sensitivity.
     */
    fun plan(bright: Double, autoMs: Double?, autoIso: Double?, can: CameraManual, stillMs: Double): ByHand? {
        val times = can.exposureMs ?: return null
        val isos = can.iso ?: return null
        if (bright >= DARK || autoMs == null || autoIso == null || autoMs <= 0 || autoIso <= 0) return null
        // brightness as shown rises slower than the light, by how much differs from phone to phone: rather a little too dark
        val more = Math.pow(DARK / maxOf(1.0, bright), 1.5)
        val longest = minOf(times.endInclusive, LONGEST_MS, maxOf(stillMs, autoMs)).coerceAtLeast(times.start)
        val ms = minOf(autoMs * more, longest).coerceIn(times)
        val iso = Math.round(autoMs * autoIso * more / ms).coerceIn(isos.first.toLong(), isos.last.toLong()).toInt()
        val gain = ms * iso / (autoMs * autoIso)
        return if (gain < LEAST_GAIN) null else ByHand(ms, iso, Math.log(gain) / Math.log(2.0))
    }
}
