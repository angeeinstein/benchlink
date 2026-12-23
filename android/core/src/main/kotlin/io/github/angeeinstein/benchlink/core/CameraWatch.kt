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
 * (metres; null: autofocus) and [exposureEv] (exposure compensation in EV; null: automatic). By hand,
 * where the camera can ([CameraManual]): [exposureMs] and [iso] (only one: the other follows from the
 * automatic brightness, [ByHand.of]) and a fixed [whiteBalance], one of the camera's.
 */
data class Shot(
    val crop: Crop? = null, val focusM: Double? = null, val exposureEv: Double? = null,
    val exposureMs: Double? = null, val iso: Int? = null, val whiteBalance: String? = null,
) {
    val byHand get() = exposureMs != null || iso != null
}

/**
 * What a camera lets one set by hand, as its hardware says: its exposure times (ms), its ISO values, its fixed white balances; [rowTime]: whether it tells how long its rows take ([Flicker]).
 * [tryMs]: longer than it says is worth trying up to this (many cameras do more than they state; the picture's report shows it).
 */
data class CameraManual(val exposureMs: ClosedFloatingPointRange<Double>? = null, val iso: IntRange? = null, val whiteBalance: List<String> = emptyList(), val rowTime: Boolean = false, val tryMs: Double? = null) {
    /** The longest time that may be asked for. */
    val longestMs get() = maxOf(exposureMs?.endInclusive ?: 0.0, tryMs ?: 0.0)
    val exposure get() = exposureMs != null && iso != null
}

/** An exposure set by hand; [offEv]: how much brighter (+) or darker (-) than automatic it had to become, where that is known. */
data class ByHand(val ms: Double, val iso: Int, val offEv: Double?) {
    /** Whether a picture the camera says it took with [gotMs] and [gotIso] was exposed as asked, but for the camera's own steps; what it does not say counts as right. */
    fun met(gotMs: Double?, gotIso: Int?): Boolean = (gotMs == null || gotMs / ms in NEAR) && (gotIso == null || gotIso.toDouble() / iso in NEAR)

    /** [offEv] for a picture that was really taken with [gotMs] and [gotIso]. */
    fun offEv(gotMs: Double?, gotIso: Int?): Double? = offEv?.plus(Math.log((gotMs ?: ms) * (gotIso ?: iso) / (ms * iso)) / Math.log(2.0))

    /** What to say about a picture that was not exposed as asked, or null. */
    fun warning(gotMs: Double?, gotIso: Int?): String? = if (met(gotMs, gotIso)) null else
        "not exposed as asked: the camera took it with ${short(gotMs)} ms and ISO ${gotIso ?: "?"} instead of ${short(ms)} ms and ISO $iso"

    private fun short(v: Double?) = v?.let { java.math.BigDecimal(it).round(java.math.MathContext(3)).stripTrailingZeros().toPlainString() } ?: "?"

    companion object {
        private val NEAR = 0.8..1.25

        /**
         * [shot]'s exposure on a camera that [can]: with only the time or only the ISO given, the other one
         * keeps the brightness the automatic exposure chose ([autoMs] at [autoIso]), as far as the camera goes.
         */
        fun of(shot: Shot, can: CameraManual, autoMs: Double?, autoIso: Double?): ByHand? {
            val times = can.exposureMs ?: return null
            val isos = can.iso ?: return null
            if (!shot.byHand) return null
            val auto = if (autoMs != null && autoIso != null && autoMs > 0 && autoIso > 0) autoMs * autoIso else null
            // the ISO alone does not make it longer than the camera says
            val ms = shot.exposureMs?.coerceIn(times.start, can.longestMs) ?: (auto?.let { it / shot.iso!! } ?: 10.0).coerceIn(times)
            val iso = shot.iso ?: Math.round((auto ?: (ms * 4 * isos.first)) / ms).coerceIn(isos.first.toLong(), isos.last.toLong()).toInt()
            return ByHand(ms, iso.coerceIn(isos), auto?.let { Math.log(ms * iso / it) / Math.log(2.0) })
        }
    }
}

/**
 * How the pictures of a series lie on a contact sheet: [columns] of cells of [cellW] × [cellH] pixels,
 * each with its picture ([pictureH] high) and a line of text below, on [width] × [height].
 */
data class SheetLayout(val columns: Int, val rows: Int, val cellW: Int, val pictureH: Int) {
    val cellH get() = pictureH + TEXT_H
    val width get() = columns * cellW
    val height get() = rows * cellH

    companion object {
        const val TEXT_H = 24
        /** Free pixels at the right of every picture. */
        const val GAP = 4
        /** A cell is at least this wide: its text needs it. */
        const val MIN_W = 40

        /** For [n] pictures of [w] × [h]: as large as they get within [side] × [side], never larger than they are. */
        fun of(n: Int, w: Int, h: Int, side: Int, columns: Int? = null): SheetLayout {
            val aspect = w.toDouble() / h
            // with the columns given it may get higher than wide, up to twice
            fun high(c: Int) = (if (columns == null) side else side * 2).toDouble() / ((n + c - 1) / c) - TEXT_H
            fun cell(c: Int): Double = minOf(side.toDouble() / c, high(c) * aspect + GAP, w.toDouble() + GAP)
            // no more columns than fit with the least width of a cell
            val most = minOf(n, maxOf(1, side / MIN_W))
            val c = columns?.coerceIn(1, most) ?: (1..most).maxByOrNull { cell(it) }!!
            // a very narrow picture leaves some of its cell free
            val cw = maxOf(MIN_W, cell(c).toInt())
            return SheetLayout(c, (n + c - 1) / c, cw, minOf((cw - GAP) / aspect, high(c)).toInt().coerceAtLeast(8))
        }
    }
}

/**
 * Notices the changes of a watched area for a picture series, over hours: fed grids of brightness as
 * [ChangeDetector], it compares each with how the area looked at the last picture. Watching goes in
 * rounds ([restart]): the camera is opened again and sets its exposure anew, so the first grids of a
 * round are compared in proportion to their mean brightness, and what changed between two rounds counts.
 * How the area looks when the watching begins gets a picture too: it may have changed since the one
 * taken at the start.
 */
class SeriesDetector(private val level: Double = 0.12, private val percent: Double = 2.0, private val settle: Int = 5) {
    private var base: DoubleArray? = null
    private var sum: DoubleArray? = null
    private var seen = 0
    /** Whether [base] still needs its picture. */
    private var fresh = false

    fun restart() { seen = 0; sum = null }

    /**
     * The changed share in percent where this grid's frame is to become the next picture. While a
     * picture is not [allowed] (the last one was just taken) the change waits: the area as it then is
     * gets its picture.
     */
    fun feed(grid: FloatArray, allowed: Boolean): Double? {
        if (seen < settle) {
            val s = sum ?: DoubleArray(grid.size).also { sum = it }
            for (i in grid.indices) s[i] += grid[i]
            if (++seen < settle) return null
            val now = DoubleArray(s.size) { s[it] / settle }
            val old = base
            val gain = if (old == null || old.average() < 0.01) 1.0 else now.average() / old.average()
            val was = old?.let { o -> DoubleArray(o.size) { minOf(1.0, o[it] * gain) } }
            if (old == null) fresh = true
            // changed meanwhile: the next grid finds it
            base = if (was != null && share(was) { now[it] } >= percent) was else now
            return null
        }
        val moved = share(base!!) { grid[it].toDouble() }
        if ((moved < percent && !fresh) || !allowed) return null
        fresh = false
        base = DoubleArray(grid.size) { grid[it].toDouble() }
        return moved
    }

    private inline fun share(b: DoubleArray, now: (Int) -> Double): Double = 100.0 * b.indices.count { abs(now(it) - b[it]) > level } / max(1, b.size)
}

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
