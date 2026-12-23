package io.github.angeeinstein.benchlink.core

/**
 * How sharp a picture is, whatever it shows: the steepest steps from one pixel to the next against the steepest
 * over [FAR] pixels, on a small copy of it ([shrink]) that averages the noise away. In a picture out of focus every
 * edge is wide, so [value] comes near 1/[FAR]; a sharp one has 0.3 and more. A lens's own word is not enough: in dim
 * light a telephoto lens can report that it is in focus while everything is a blur (a Galaxy S24 Ultra does).
 * [contrast]: those steps over [FAR] pixels (of 255); where there are none, nothing can be said.
 */
class Sharpness(val value: Double, val contrast: Double) {
    /** Certainly out of focus: [value] under [below]. */
    fun blurred(below: Double = BELOW) = contrast >= LEAST && value < below

    /** Certainly in focus: [value] is not under [below], and there is something to tell it by. */
    fun sharp(below: Double = BELOW) = contrast >= LEAST && value >= below

    /**
     * Whether a picture is worth more than [other] of the same thing. Without contrast of its own its value is only that
     * of its noise: such a one is no better than one that shows something.
     */
    fun beats(other: Sharpness) = if (contrast < LEAST || contrast < other.contrast / 3) other.contrast < LEAST else other.contrast < LEAST || value > other.value

    /** A small brightness picture (0..255), row by row. */
    class Small(val w: Int, val h: Int, val a: FloatArray)

    companion object {
        const val BELOW = 0.25
        const val FAR = 6
        /** The shorter side of the small copy. */
        const val SIDE = 160
        private const val LEAST = 8.0
        private const val BINS = 1024

        /** The small copy of a [w] × [h] picture with the brightness [at] (x, y); of a large one not every pixel is read. */
        inline fun shrink(w: Int, h: Int, at: (Int, Int) -> Int): Small {
            val f = maxOf(1.0, minOf(w, h).toDouble() / SIDE)
            val sw = maxOf(1, (w / f).toInt())
            val sh = maxOf(1, (h / f).toInt())
            val n = Math.ceil(f).toInt().coerceIn(1, 6)
            val a = FloatArray(sw * sh)
            for (y in 0 until sh) for (x in 0 until sw) {
                var sum = 0
                for (j in 0 until n) for (i in 0 until n) sum += at(minOf(w - 1, ((x + (i + 0.5) / n) * f).toInt()), minOf(h - 1, ((y + (j + 0.5) / n) * f).toInt()))
                a[y * sw + x] = sum.toFloat() / (n * n)
            }
            return Small(sw, sh, a)
        }

        /** The sharpness of [s]; its middle counts by itself too, so that a sharp thing before a plain wall is sharp. */
        fun of(s: Small): Sharpness {
            val all = part(s, 0, 0, s.w, s.h)
            val mid = part(s, s.w / 4, s.h / 4, s.w - s.w / 4, s.h - s.h / 4)
            return if (mid.contrast >= LEAST && mid.value > all.value) Sharpness(mid.value, all.contrast) else all
        }

        private fun part(s: Small, x0: Int, y0: Int, x1: Int, y1: Int): Sharpness {
            val far = steep(s, x0, y0, x1, y1, FAR)
            return Sharpness(if (far > 0) steep(s, x0, y0, x1, y1, 1) / far else 0.0, far)
        }

        /** The step over [d] pixels that only 2 % of them exceed. */
        private fun steep(s: Small, x0: Int, y0: Int, x1: Int, y1: Int, d: Int): Double {
            val bins = IntArray(BINS)
            var n = 0
            fun add(a: Float, b: Float) { bins[(Math.abs(a - b) * (BINS / 256f)).toInt().coerceIn(0, BINS - 1)]++; n++ }
            for (y in y0 until y1) for (x in x0 until x1) {
                val v = s.a[y * s.w + x]
                if (x + d < x1) add(v, s.a[y * s.w + x + d])
                if (y + d < y1) add(v, s.a[(y + d) * s.w + x])
            }
            var left = n / 50
            for (i in BINS - 1 downTo 0) { left -= bins[i]; if (left < 0) return (i + 0.5) * 256 / BINS }
            return 0.0
        }
    }
}
