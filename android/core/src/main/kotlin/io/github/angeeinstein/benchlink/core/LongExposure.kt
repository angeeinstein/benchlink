package io.github.angeeinstein.benchlink.core

import java.nio.ByteBuffer

/**
 * Exposures of minutes to hours: no phone camera exposes that long, and one bright light would spoil an hour of it. So
 * the camera takes one frame after the other, each as long as it can, and they are put together here ([LongLight]).
 */
enum class Combine(val key: String) {
    /** The light of all frames together, as one exposure of that length: something faint gets visible. */
    SUM("sum"),
    /** Of every point the brightest it ever was: star trails, a moving light. */
    BRIGHTEST("brightest"),
}

/** What a [CameraSource] is asked for: [totalS] of light, put together as [combine] says, with the picture so far about every [everyS], as JPEGs of [quality]. */
class LongAsk(val totalS: Double, val combine: Combine, val everyS: Double, val quality: Int = 92)

/** The picture so far: of [frames] with [lightS] of light, each [frameMs] at [iso]; it is as bright as one exposure of [likeS]. [end]: no more follow, as it is complete or why else. */
class LongPicture(val data: ByteArray, val frames: Int, val lightS: Double, val frameMs: Double, val iso: Int, val likeS: Double, val end: String? = null)

object LongPlan {
    /** No phone was seen to expose longer than this at once; many state far less, and do more. */
    const val LONGEST_MS = 30_000.0
    /** By itself: a lamp switched on or a knock then costs no more than this. */
    const val FRAME_MS = 10_000.0
    /** Little noise is added when reading the sensor from about here on, and bright things have room. */
    private const val ISO = 800

    /**
     * How to expose each frame of [totalMs] where the camera chose [autoMs] at [autoIso] by itself, which gave a picture whose
     * brightest parts are [bright] (0..255). [longest]: what the camera does at most (its stated time is often less).
     */
    fun frame(totalMs: Double, autoMs: Double, autoIso: Double, bright: Double, can: CameraManual, longest: Double, ms: Double? = null, iso: Int? = null): ByHand {
        val times = can.exposureMs!!
        val isos = can.iso!!
        val top = minOf(longest, totalMs).coerceAtLeast(times.start)
        // how much light (ms x ISO) a well exposed picture needs
        val need = maxOf(1e-3, autoMs * autoIso) * maxOf(1.0, Math.pow(DimLight.DARK / maxOf(1.0, bright), 2.2))
        if (ms != null || iso != null) {
            val t = (ms ?: minOf(need / iso!!, FRAME_MS)).coerceIn(times.start, top)
            return ByHand(t, (iso ?: Math.round(need / t).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()).coerceIn(isos), null)
        }
        var t = need / ISO.coerceIn(isos)
        // brighter than that: little sensitivity rather than short frames with gaps between them
        if (t < SHORT_MS) t = minOf(SHORT_MS, need / isos.first)
        t = t.coerceIn(times.start, minOf(top, FRAME_MS).coerceAtLeast(times.start))
        // no rest is left that is too short for a frame
        if (t > SHORT_MS) t = totalMs / Math.ceil(totalMs / t - 1e-6)
        return ByHand(t, Math.round(need / t).coerceIn(isos.first.toLong(), isos.last.toLong()).toInt(), null)
    }

    /** Cameras take about 30 frames a second. */
    private const val SHORT_MS = 34.0
}

/**
 * How the camera turns light into the values of its frames, and back. The values rise steeply where it is dark: so
 * faint light still counts, which would be lost in even steps.
 */
object ToneCurve {
    private const val GAMMA = 2.2

    /** The curve to ask the camera for: [n] points (at least 2) as x, y, x, y, ... in 0..1. */
    fun points(n: Int): FloatArray = FloatArray(2 * n) { i -> (i / 2 / (n - 1.0)).let { y -> if (i % 2 == 1) y else Math.pow(y, GAMMA) }.toFloat() }

    /** The light (0..65535) of each value (0..255) of a frame taken with [points]; null: with a curve of its own, which is about this one. */
    fun light(points: FloatArray?): IntArray = IntArray(256) { v ->
        val y = v / 255.0
        val x = if (points == null) Math.pow(y, GAMMA) else {
            val n = points.size / 2
            val i = (1 until n).firstOrNull { points[2 * it + 1] >= y - 1e-7 } ?: (n - 1)
            val (x0, y0) = points[2 * i - 2].toDouble() to points[2 * i - 1].toDouble()
            val (x1, y1) = points[2 * i].toDouble() to points[2 * i + 1].toDouble()
            if (y1 <= y0) x1 else x0 + (y - y0) / (y1 - y0) * (x1 - x0)
        }
        Math.round(x.coerceIn(0.0, 1.0) * 65535).toInt()
    }

    /** The value to show for each light 0..65535. */
    internal val shown: ByteArray by lazy { ByteArray(65536) { Math.round(255 * Math.pow(it / 65535.0, 1 / GAMMA)).toInt().toByte() } }
}

/** A plane of a frame (YUV 4:2:0) as Android gives it. */
class Plane(val data: ByteBuffer, val rowStride: Int, val pixelStride: Int) {
    /** Row [r]'s [n] values into [to]; [line] is for what lies in between. */
    internal fun row(r: Int, n: Int, to: ByteArray, line: ByteArray) {
        val b = data.duplicate()
        b.position(r * rowStride)
        if (pixelStride == 1) { b.get(to, 0, n); return }
        val len = minOf(b.remaining(), (n - 1) * pixelStride + 1)
        b.get(line, 0, len)
        var p = 0
        for (i in 0 until n) { to[i] = line[p]; p += pixelStride }
    }
}

/** Puts the frames of a long exposure together: [w] × [h] (even) pixels, each with the light of its three colours. */
class LongLight(val w: Int, val h: Int, val combine: Combine, private val light: IntArray) {
    private val r = IntArray(w * h)
    private val g = IntArray(w * h)
    private val b = IntArray(w * h)
    /** The sums are kept halved this often, so that they never run over. */
    private var halved = 0
    /** How many frames the sums may still take before that. */
    private var room = MOST
    var frames = 0
        private set
    /** The light of all frames, in ms. */
    var lightMs = 0.0
        private set

    /** Adds a frame that was exposed for [ms]. */
    fun add(y: Plane, u: Plane, v: Plane, ms: Double) {
        if (combine == Combine.SUM && room == 0) {
            for (a in arrayOf(r, g, b)) for (i in a.indices) a[i] = a[i] shr 1
            halved++
            room = MOST / 2 shl halved
        }
        val ys = ByteArray(w)
        val us = ByteArray(w / 2)
        val vs = ByteArray(w / 2)
        val line = ByteArray(maxOf(w * y.pixelStride, w / 2 * maxOf(u.pixelStride, v.pixelStride)))
        val sum = combine == Combine.SUM
        val s = halved
        for (row in 0 until h) {
            y.row(row, w, ys, line)
            if (row % 2 == 0) { u.row(row / 2, w / 2, us, line); v.row(row / 2, w / 2, vs, line) }
            var o = row * w
            for (c in 0 until w) {
                val yy = (ys[c].toInt() and 0xff) shl 10
                val cb = (us[c shr 1].toInt() and 0xff) - 128
                val cr = (vs[c shr 1].toInt() and 0xff) - 128
                val lr = light[clip(yy + 1436 * cr)]
                val lg = light[clip(yy - 352 * cb - 731 * cr)]
                val lb = light[clip(yy + 1815 * cb)]
                if (sum) {
                    r[o] += lr shr s; g[o] += lg shr s; b[o] += lb shr s
                } else {
                    if (lr > r[o]) r[o] = lr
                    if (lg > g[o]) g[o] = lg
                    if (lb > b[o]) b[o] = lb
                }
                o++
            }
        }
        room--
        frames++
        lightMs += ms
    }

    private fun clip(v: Int): Int { val x = (v + 512) shr 10; return if (x < 0) 0 else if (x > 255) 255 else x }

    /**
     * How often a single frame's light the picture shows. The whole sum where that is not too bright; else as
     * much as leaves the brightest parts (all but 0.5 %) and the background in range: a lamp does not spoil it.
     */
    fun gain(): Double {
        if (frames == 0) return 1.0
        val n = w * h
        val step = maxOf(1, n / 200_000)
        val some = FloatArray((n + step - 1) / step) { i -> (i * step).let { (r[it] + 2f * g[it] + b[it]) / 4 } }
        some.sort()
        val per = per() / 65535
        val high = some[((some.size - 1) * 0.995).toInt()] * per
        val mid = some[some.size / 2] * per
        val most = if (combine == Combine.SUM) frames.toDouble() else MOST_BRIGHTEST
        return minOf(0.8 / maxOf(1e-9, high), 0.15 / maxOf(1e-9, mid)).coerceIn(1.0, maxOf(1.0, most))
    }

    /** What makes a kept value the light of one frame. */
    private fun per(): Double = if (combine == Combine.SUM) (1 shl halved).toDouble() / maxOf(1, frames) else 1.0

    /** The picture so far as 0xAARRGGBB, shown with [gain]; [every]: only each so many-th point and row, which takes less memory. */
    fun picture(gain: Double = gain(), every: Int = 1): IntArray {
        val f = gain * per()
        val shown = ToneCurve.shown
        fun v(x: Int): Int = shown[minOf(65535.0, x * f).toInt()].toInt() and 0xff
        val pw = w / every
        return IntArray(pw * (h / every)) { i -> (i / pw * every * w + i % pw * every).let { (0xff shl 24) or (v(r[it]) shl 16) or (v(g[it]) shl 8) or v(b[it]) } }
    }

    companion object {
        /** So many frames of the brightest light fit into an Int. */
        const val MOST = 32_768
        /** Brighter than this a picture of the brightest values shows little but noise. */
        private const val MOST_BRIGHTEST = 4.0
    }
}
