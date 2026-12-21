package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Watching a display with a phone's camera: only part of the picture ([Crop]), with a fixed focus and
 * exposure ([Shot]), and noticing on the phone when it changes ([ChangeDetector]). Reading what the
 * display shows is left to Claude: its eyes are better than on-device text recognition, and the
 * phone only has to deliver small, sharp pictures and say when something happened.
 */

/** Part of the picture as shown (upright), in fractions 0..1: left, top, width, height. */
data class Crop(val x: Double, val y: Double, val w: Double, val h: Double) {
    init {
        require(x in 0.0..1.0 && y in 0.0..1.0 && w > 0 && h > 0 && x + w <= 1.0 + 1e-9 && y + h <= 1.0 + 1e-9) { "crop must lie within the picture" }
    }

    /**
     * The same area in the camera sensor's own frame, for a picture that is turned by [rotation]
     * degrees clockwise to be upright (Android's JPEG orientation: the sensor's plus the app's).
     */
    fun toSensor(rotation: Int): Crop {
        // an upright point (u, v) is the sensor's point (s, t)
        fun map(u: Double, v: Double): Pair<Double, Double> = when (((rotation % 360) + 360) % 360) {
            90 -> v to 1 - u
            180 -> 1 - u to 1 - v
            270 -> 1 - v to u
            else -> u to v
        }
        val (s1, t1) = map(x, y)
        val (s2, t2) = map(x + w, y + h)
        return Crop(min(s1, s2), min(t1, t2), abs(s2 - s1), abs(t2 - t1))
    }

    companion object {
        /** From a request's {x, y, w, h}; null when not given; an [ActionException] when wrong. */
        fun parse(o: JsonObject?): Crop? {
            if (o == null) return null
            fun n(k: String) = (o[k] as? JsonPrimitive)?.doubleOrNull ?: throw ActionException("crop needs x, y, w and h (fractions 0..1 of the picture as shown)")
            return try { Crop(n("x"), n("y"), n("w"), n("h")) } catch (e: IllegalArgumentException) { throw ActionException("crop: ${e.message}") }
        }
    }
}

/**
 * How one picture is taken beyond its size: [crop] of the picture as shown, a fixed [focusM]
 * (metres; null: autofocus) and [exposureEv] (exposure compensation in EV; null: automatic).
 */
data class Shot(val crop: Crop? = null, val focusM: Double? = null, val exposureEv: Double? = null)

/**
 * Notices when a watched area changes: fed small grids of brightness (0..1, the same size each
 * time), it takes the first [settle] grids as how the area looks, then reports the share of cells
 * whose brightness moved by more than [level] once that share reaches [percent] % (a digit of a
 * display, an LED). The exposure is held still while watching, so a change of light counts too.
 */
class ChangeDetector(val level: Double = 0.12, val percent: Double = 2.0, private val settle: Int = 5) {
    private var base: DoubleArray? = null
    private var sum: DoubleArray? = null
    private var seen = 0

    /** The changed share in percent once the area changed; null while it looks as at the start. */
    fun feed(grid: FloatArray): Double? {
        if (seen < settle) {
            val s = sum ?: DoubleArray(grid.size).also { sum = it }
            if (s.size != grid.size) throw IllegalArgumentException("grids must have the same size")
            for (i in grid.indices) s[i] += grid[i]
            seen++
            if (seen == settle) base = DoubleArray(s.size) { s[it] / settle }
            return null
        }
        val b = base!!
        var moved = 0
        for (i in grid.indices) if (abs(grid[i] - b[i]) > level) moved++
        val share = 100.0 * moved / max(1, grid.size)
        return if (share >= percent) share else null
    }

    /** True once the first grids were taken as the start. */
    val ready get() = base != null
}
