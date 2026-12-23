package io.github.angeeinstein.benchlink.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * One camera frame for [Flicker]: the mean brightness of each row of the watched area (0..1, in the order
 * the sensor reads them), when its first row began to be exposed, and the share of its pixels that were
 * at their brightest (overexposed: the light's course is cut off there).
 */
class RowFrame(val tNanos: Long, val rows: FloatArray, val clipped: Float = 0f)

/**
 * Frames for [Flicker] with how they were taken; [linear]: the camera gave brightness as it is, not brightened
 * for the eye. [lineS]: seconds from row to row, null where neither the camera tells it nor a calibration;
 * [calibrated]: it is from a calibration.
 */
class RowFrames(val frames: List<RowFrame>, val lineS: Double?, val exposureMs: Double, val iso: Int, val linear: Boolean, val calibrated: Boolean = false)

/**
 * How fast a light flickers, faster than the camera's frames: a phone's camera reads its rows one after
 * the other, so a flickering light makes stripes, and the time from row to row turns their distance into
 * a frequency. When each frame began says it more exactly, once the stripes of all frames fit together.
 */
object Flicker {
    /**
     * [hz]: null where nothing flickers. [exact]: the frames fit together, so [hz] is good to [errorHz];
     * otherwise it is as good as the camera's statement of its row time. [percent] is (max-min)/(max+min),
     * [duty] the share of a period above the middle, [wave] one period (1: the mean brightness).
     */
    class Result(val hz: Double?, val errorHz: Double, val exact: Boolean, val percent: Double, val duty: Double, val wave: DoubleArray, val minHz: Double, val maxHz: Double)

    /** How far the camera's own statement of its row time may be off. */
    private const val LINE_TOLERANCE = 0.04
    private const val WAVE = 40
    /** Less than this (amplitude against the mean) is no flicker. */
    private const val LEAST = 0.004

    /**
     * How long to make frame [k] of a measurement (ms) at a camera's shortest [least]: every one another
     * length without any pattern, so that only the light's own frequency fits them all.
     */
    fun frameMs(k: Int, least: Double): Double = least * (1 + 0.6 * ((k + 1.0) * (k + 1.0) * 0.6180339887498949 % 1.0))

    /** A camera reads its rows about this fast (seconds a row): anything else is a mistake. */
    private val LINES = 5e-7..2e-4

    /**
     * The time from row to row of a camera that does not tell it, from frames of a light that flickers with
     * exactly [hz]; null where its stripes do not show, or do not fit [hz] (another frequency, or none).
     */
    fun calibrate(frames: List<RowFrame>, hz: Double): Double? {
        val rows = frames.firstOrNull()?.rows?.size ?: 0
        require(frames.size >= 4 && rows >= 32 && hz > 0) { "too few frames or rows" }
        val t = DoubleArray(frames.size) { (frames[it].tNanos - frames[0].tNanos) / 1e9 }
        val x = flat(frames)
        val hann = hann(rows)
        val span = t.last()
        // each frame's stripes at [q] periods a row
        fun stripes(q: Double): Array<DoubleArray> {
            val turnRe = cos(2 * PI * q)
            val turnIm = -sin(2 * PI * q)
            return Array(x.size) { k ->
                var cr = 1.0
                var ci = 0.0
                var re = 0.0
                var im = 0.0
                for (y in 0 until rows) {
                    val v = x[k][y] * hann[y]
                    re += v * cr; im += v * ci
                    val n = cr * turnRe - ci * turnIm
                    ci = cr * turnIm + ci * turnRe
                    cr = n
                }
                doubleArrayOf(re, im)
            }
        }
        // all of them together: only the right row time fits the light's own beat from frame to frame
        fun together(c: Array<DoubleArray>, f: Double): Double {
            var re = 0.0
            var im = 0.0
            for (k in c.indices) {
                val a = -2 * PI * f * t[k]
                re += c[k][0] * cos(a) - c[k][1] * sin(a); im += c[k][0] * sin(a) + c[k][1] * cos(a)
            }
            return hypot(re, im)
        }
        // stripes with at least 3 periods in a frame (fewer do not tell their width exactly), and at least 1/0.45 rows wide
        val lo = max(LINES.start * hz, 3.0 / rows)
        val hi = min(LINES.endInclusive * hz, 0.45)
        // the light's clock and the phone's differ a little
        val off = 1 / (4 * span)
        val n = (hz * CLOCKS / off).toInt() + 1
        val step = 1.0 / (4 * rows)
        var most = 0.0
        var q = 0.0
        var f = hz
        var at = lo
        while (at <= hi) {
            val c = stripes(at)
            for (i in -n..n) { val a = together(c, hz + i * off); if (a > most) { most = a; q = at; f = hz + i * off } }
            at += step
        }
        if (most == 0.0) return null
        val beat = stripes(q)
        f = top(f, off / 2) { together(beat, it) }
        q = top(q, step / 2) { together(stripes(it), f) }
        if (q * rows < 3) return null
        val c = stripes(q)
        val strength = c.sumOf { hypot(it[0], it[1]) }
        // strong enough to be the light, and in step in all frames: chance alone does not get this far
        if (2 * strength / (x.size * hann.sum()) < LEAST || together(c, f) < 0.7 * strength) return null
        return (q / f).takeIf { it in LINES }
    }

    /** How far the clock of a light may be off from the phone's, of its frequency. */
    private const val CLOCKS = 5e-4

    private fun hann(rows: Int) = DoubleArray(rows) { 0.5 - 0.5 * cos(2 * PI * (it + 0.5) / rows) }

    /** The rows of [frames] around 0: what stands still (the picture itself, brighter in the middle) is the mean over all frames. */
    private fun flat(frames: List<RowFrame>): Array<DoubleArray> {
        val rows = frames[0].rows.size
        val still = DoubleArray(rows) { y -> frames.sumOf { it.rows[y].toDouble() } / frames.size }
        val dark = 0.1 * still.max()
        return Array(frames.size) { k -> DoubleArray(rows) { y -> if (still[y] <= dark || still[y] < 0.004) 0.0 else frames[k].rows[y] / still[y] - 1 } }
    }

    /** [lineS]: seconds from the exposure of one of the frames' rows to the next one's. */
    fun analyse(frames: List<RowFrame>, lineS: Double): Result {
        val rows = frames.firstOrNull()?.rows?.size ?: 0
        require(frames.size >= 4 && rows >= 32 && lineS > 0) { "too few frames or rows" }
        val t = DoubleArray(frames.size) { (frames[it].tNanos - frames[0].tNanos) / 1e9 }
        val span = t.last() + rows * lineS
        val frameS = rows * lineS
        val x = flat(frames)
        val minHz = 2 / span
        val maxHz = 0.45 / lineS
        fun none() = Result(null, 0.0, false, 0.0, 0.0, DoubleArray(0), minHz, maxHz)

        // within the frames: the stripes' distance, from the mean spectrum of all frames
        var size = 1
        while (size < 4 * rows) size *= 2
        val power = DoubleArray(size / 2)
        val hann = hann(rows)
        for (f in x) {
            val mean = f.average()
            val re = DoubleArray(size) { if (it < rows) (f[it] - mean) * hann[it] else 0.0 }
            val im = DoubleArray(size)
            Spectrum.fft(re, im)
            for (i in power.indices) power[i] += (re[i] * re[i] + im[i] * im[i]) / x.size
        }
        fun amplitude(p: Double) = 2 * Math.sqrt(p) / hann.sum()
        val first = max(1, Math.ceil(1.5 / rows * size).toInt())
        val last = (0.45 * size).toInt()
        val floorA = amplitude(power.copyOfRange(first, last).sorted()[(last - first) / 2])
        val peak = (first until last).maxByOrNull { power[it] }!!
        val fastA = amplitude(power[peak])

        // across the frames: slow flicker, of which one frame sees less than two periods
        val blocks = min(32, rows)
        val slowTop = min(maxHz, 2 / frameS)
        val bx = Array(x.size) { k -> DoubleArray(blocks) { b -> val a = b * rows / blocks; val e = (b + 1) * rows / blocks; (a until e).sumOf { x[k][it] } / (e - a) } }
        fun slowAt(hz: Double): Double {
            var re = 0.0
            var im = 0.0
            for (k in bx.indices) for (b in 0 until blocks) {
                val a = 2 * PI * hz * (t[k] + (b + 0.5) * rows / blocks * lineS)
                re += bx[k][b] * cos(a); im -= bx[k][b] * sin(a)
            }
            return 2 * hypot(re, im) / (bx.size * blocks)
        }
        val slowStep = 1 / (6 * span)
        var slowHz = 0.0
        var slowA = 0.0
        run {
            var hz = minHz
            while (hz <= slowTop) { val a = slowAt(hz); if (a > slowA) { slowA = a; slowHz = hz }; hz += slowStep }
        }

        if (max(fastA, slowA) < LEAST) return none()
        if (slowA > fastA) {
            // half or a third of it as well: the light repeats more slowly than its strongest part
            for (d in 4 downTo 2) if (slowHz / d >= minHz && slowAt(slowHz / d) > 0.25 * slowA) { slowHz /= d; break }
            val hz = top(slowHz, slowStep, ::slowAt)
            return result(hz, 0.1 / span, true, x, minHz, maxHz) { k, y -> hz * (t[k] + y * lineS) }
        }
        if (fastA < 4 * floorA) return none()

        // each frame's stripes at [q] periods a row: how strong, and where they lie
        fun stripes(q: Double) = Array(x.size) { k ->
            var re = 0.0
            var im = 0.0
            for (y in 0 until rows) { val a = 2 * PI * q * y; re += x[k][y] * hann[y] * cos(a); im -= x[k][y] * hann[y] * sin(a) }
            doubleArrayOf(re, im)
        }
        fun strength(q: Double) = stripes(q).let { s -> amplitude(s.sumOf { it[0] * it[0] + it[1] * it[1] } / s.size) }
        val step = 1.0 / size
        var q = top(peak * step, step, ::strength)
        for (d in 4 downTo 2) {
            if (q / d * rows < 2) continue
            val low = top(q / d, step / 2, ::strength)
            if (strength(low) > max(0.25 * fastA, 4 * floorA)) { q = low; break }
        }
        val c = stripes(q)
        val norm = c.sumOf { hypot(it[0], it[1]) }
        // the frequency at which the frames' stripes fit together, near the one their distance gives
        fun together(hz: Double): Double {
            var re = 0.0
            var im = 0.0
            for (k in c.indices) {
                val a = -2 * PI * hz * t[k]
                re += c[k][0] * cos(a) - c[k][1] * sin(a); im += c[k][0] * sin(a) + c[k][1] * cos(a)
            }
            return hypot(re, im) / norm
        }
        val about = q / lineS
        val fine = 1 / (8 * span)
        val near = ArrayList<Pair<Double, Double>>()
        var hz = about * (1 - LINE_TOLERANCE)
        while (hz <= about * (1 + LINE_TOLERANCE)) { near += hz to together(hz); hz += fine }
        val best = near.maxByOrNull { it.second }!!
        val other = near.filter { abs(it.first - best.first) > 1.5 / span }.maxOfOrNull { it.second } ?: 0.0
        val exact = best.second > 0.7 && other < 0.8 * best.second
        val found = if (exact) top(best.first, fine, ::together) else about
        return result(found, if (exact) 0.1 / span else about * LINE_TOLERANCE, exact, x, minHz, maxHz) { k, y -> q * y + atan2(c[k][1], c[k][0]) / (2 * PI) }
    }

    /** The top of [f] near [at], between the neighbours [step] away. */
    private fun top(at: Double, step: Double, f: (Double) -> Double): Double {
        var x = at
        var s = step
        repeat(12) {
            val here = f(x)
            val (l, r) = f(x - s) to f(x + s)
            if (l > here && l >= r) x -= s else if (r > here) x += s else s /= 2
        }
        return x
    }

    private fun result(hz: Double, error: Double, exact: Boolean, x: Array<DoubleArray>, minHz: Double, maxHz: Double, phase: (Int, Int) -> Double): Result {
        val sum = DoubleArray(WAVE)
        val n = IntArray(WAVE)
        for (k in x.indices) for (y in x[k].indices) {
            val p = phase(k, y)
            val i = ((p - floor(p)) * WAVE).toInt().coerceIn(0, WAVE - 1)
            sum[i] += x[k][y]; n[i]++
        }
        val wave = DoubleArray(WAVE) { 1 + if (n[it] == 0) 0.0 else sum[it] / n[it] }
        val (lo, hi) = max(0.0, wave.min()) to wave.max()
        // begins where the light gets brighter
        val mid = (lo + hi) / 2
        val start = (0 until WAVE).firstOrNull { wave[it] >= mid && wave[(it + WAVE - 1) % WAVE] < mid } ?: 0
        val turned = DoubleArray(WAVE) { wave[(it + start) % WAVE] }
        return Result(hz, error, exact, 100 * (hi - lo) / (hi + lo), wave.count { it >= mid }.toDouble() / WAVE, turned, minHz, maxHz)
    }
}
