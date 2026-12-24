package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Waveform preamble, conversion to volts and compact summaries: a port of
 * agent/benchlink_agent/waveform.py with the same results (docs/RIGOL_MHO900.md):
 *
 *     volts[i] = (raw[i] - yorigin - yreference) * yincrement
 *     time[i]  = xorigin + (i - xreference) * xincrement
 */
object Waveform {
    val FORMATS = mapOf(0 to "BYTE", 1 to "WORD", 2 to "ASC")
    val MODES = mapOf(0 to "NORM", 1 to "MAX", 2 to "RAW")

    /** Rigol returns this (or larger) for invalid measurements. */
    const val INVALID_THRESHOLD = 9.0e37

    data class Preamble(
        val format: Int,
        val type: Int,
        val points: Int,
        val count: Int,
        val xincrement: Double,
        val xorigin: Double,
        val xreference: Double,
        val yincrement: Double,
        val yorigin: Double,
        val yreference: Double,
    ) {
        val formatName get() = FORMATS[format] ?: format.toString()
        val modeName get() = MODES[type] ?: type.toString()

        fun toJson() = buildJsonObject {
            put("format", formatName); put("type", modeName); put("points", points); put("count", count)
            put("xincrement", xincrement); put("xorigin", xorigin); put("xreference", xreference)
            put("yincrement", yincrement); put("yorigin", yorigin); put("yreference", yreference)
        }
    }

    fun parsePreamble(text: String): Preamble {
        val p = text.trim().split(",").map { it.trim() }
        require(p.size >= 10) { "preamble has ${p.size} fields, expected 10: '$text'" }
        try {
            return Preamble(
                p[0].toDouble().toInt(), p[1].toDouble().toInt(), p[2].toDouble().toInt(), p[3].toDouble().toInt(),
                p[4].toDouble(), p[5].toDouble(), p[6].toDouble(), p[7].toDouble(), p[8].toDouble(), p[9].toDouble(),
            )
        } catch (e: NumberFormatException) {
            throw IllegalArgumentException("cannot parse preamble '$text': ${e.message}")
        }
    }

    /** WORD samples (uint16); an odd last byte is dropped. */
    fun decodeWords(data: ByteArray, littleEndian: Boolean = true): IntArray {
        val n = data.size / 2
        return IntArray(n) { i ->
            val a = data[2 * i].toInt() and 0xFF
            val b = data[2 * i + 1].toInt() and 0xFF
            if (littleEndian) a or (b shl 8) else (a shl 8) or b
        }
    }

    fun rawToVolts(raw: IntArray, pre: Preamble): DoubleArray {
        val off = pre.yorigin + pre.yreference
        return DoubleArray(raw.size) { (raw[it] - off) * pre.yincrement }
    }

    fun timeOf(index: Int, pre: Preamble, startIndex: Int = 0): Double =
        pre.xorigin + (startIndex + index - pre.xreference) * pre.xincrement

    /** C/Python `%.<digits>g` (Java's %g differs: no trailing-zero removal, other thresholds). */
    fun formatG(x: Double, digits: Int): String {
        if (x.isNaN()) return "nan"
        if (x.isInfinite()) return if (x > 0) "inf" else "-inf"
        if (x == 0.0) return if (1.0 / x < 0) "-0" else "0"
        val p = maxOf(1, digits)
        val bd = BigDecimal(x).round(MathContext(p, RoundingMode.HALF_EVEN))
        val exp = bd.precision() - bd.scale() - 1
        val sign = if (bd.signum() < 0) "-" else ""
        return if (exp < -4 || exp >= p) {
            val ds = bd.unscaledValue().abs().toString().trimEnd('0').ifEmpty { "0" }
            val mant = if (ds.length > 1) ds[0] + "." + ds.substring(1) else ds
            sign + mant + "e" + (if (exp < 0) "-" else "+") + abs(exp).toString().padStart(2, '0')
        } else {
            var s = bd.abs().setScale(maxOf(0, p - 1 - exp), RoundingMode.HALF_EVEN).toPlainString()
            if ('.' in s) s = s.trimEnd('0').trimEnd('.')
            sign + s
        }
    }

    /** A number rounded to [digits] significant digits, as JSON (null for NaN and infinities). */
    fun sig(x: Double?, digits: Int = 6): JsonElement =
        if (x == null || x.isNaN() || x.isInfinite()) JsonNull else JsonPrimitive(formatG(x, digits).toDouble())

    /** Frequency from midpoint crossings with 10 % hysteresis; null for DC, noise or irregular crossings. */
    fun estimateFrequency(volts: DoubleArray, xincrement: Double): Double? {
        val n = volts.size
        if (n < 4 || xincrement <= 0) return null
        val vmin = volts.min()
        val vmax = volts.max()
        val vpp = vmax - vmin
        if (vpp <= 0) return null
        val mid = (vmax + vmin) / 2
        val hi = mid + 0.1 * vpp
        val lo = mid - 0.1 * vpp
        var state = 0 // 0 unknown, 1 high, -1 low
        val transitions = ArrayList<Int>()
        for ((i, v) in volts.withIndex()) {
            if (v >= hi && state != 1) {
                if (state != 0) transitions += i
                state = 1
            } else if (v <= lo && state != -1) {
                if (state != 0) transitions += i
                state = -1
            }
        }
        if (transitions.size < 3) return null
        val periods = (0 until transitions.size - 2).map { (transitions[it + 2] - transitions[it]).toDouble() }
        val mean = periods.sum() / periods.size
        if (mean <= 0) return null
        if (periods.size >= 3) {
            val variance = periods.sumOf { (it - mean) * (it - mean) } / periods.size
            if (sqrt(variance) / mean > 0.2) return null
        }
        val last = transitions.size - 1 - (transitions.size - 1) % 2
        return 1.0 / ((transitions[last] - transitions[0]).toDouble() / (last / 2.0) * xincrement)
    }

    /**
     * Correctly rounded sum, the algorithm of Python's math.fsum (Shewchuk's exact partials and its
     * final half-even correction), so the summary matches the Python agent to the last digit.
     */
    fun fsum(values: DoubleArray, f: (Double) -> Double = { it }): Double {
        var parts = DoubleArray(64)
        var np = 0
        for (v in values) {
            var x = f(v)
            var i = 0
            for (j in 0 until np) {
                var y = parts[j]
                if (abs(x) < abs(y)) { val t = x; x = y; y = t }
                val hi = x + y
                val lo = y - (hi - x)
                if (lo != 0.0) parts[i++] = lo
                x = hi
            }
            if (i == parts.size) parts = parts.copyOf(parts.size * 2)
            parts[i] = x
            np = i + 1
        }
        var n = np
        var hi = 0.0
        if (n > 0) {
            n--
            hi = parts[n]
            var lo = 0.0
            while (n > 0) {
                val x = hi
                n--
                val y = parts[n]
                hi = x + y
                val yr = hi - x
                lo = y - yr
                if (lo != 0.0) break
            }
            if (n > 0 && ((lo < 0 && parts[n - 1] < 0) || (lo > 0 && parts[n - 1] > 0))) {
                val y = lo * 2
                val x = hi + y
                val yr = x - hi
                if (y == yr) hi = x
            }
        }
        return hi
    }

    fun summarize(volts: DoubleArray, pre: Preamble, startIndex: Int = 0): JsonObject {
        val n = volts.size
        if (n == 0) return buildJsonObject { put("points", 0) }
        val vmin = volts.min()
        val vmax = volts.max()
        val mean = fsum(volts) / n
        val rms = sqrt(fsum(volts) { it * it } / n)
        val freq = estimateFrequency(volts, pre.xincrement)
        return buildJsonObject {
            put("points", n)
            put("min_v", sig(vmin)); put("max_v", sig(vmax)); put("vpp_v", sig(vmax - vmin))
            put("mean_v", sig(mean)); put("rms_v", sig(rms))
            put("frequency_hz", if (freq != null && freq != 0.0) sig(freq) else JsonNull)
            put("xincrement_s", sig(pre.xincrement))
            put("t_start_s", sig(timeOf(0, pre, startIndex)))
            put("duration_s", sig(n * pre.xincrement))
        }
    }

    /** At most [maxPoints] voltages: all of them, or min and max per bucket (short peaks stay). */
    fun decimateMinMax(volts: DoubleArray, pre: Preamble, maxPoints: Int = 100, startIndex: Int = 0): JsonObject {
        val n = volts.size
        val t0 = sig(timeOf(0, pre, startIndex))
        if (n <= maxPoints) {
            return buildJsonObject {
                put("points_total", n); put("points_returned", n); put("method", "all points")
                put("t0_s", t0); put("dt_s", sig(pre.xincrement))
                put("v", JsonArray(volts.map { sig(it, 4) }))
            }
        }
        val buckets = maxOf(1, maxPoints / 2)
        val size = n.toDouble() / buckets
        val vMin = ArrayList<JsonElement>(buckets)
        val vMax = ArrayList<JsonElement>(buckets)
        for (b in 0 until buckets) {
            val i0 = (b * size).toInt()
            val i1 = maxOf(i0 + 1, minOf(n, ((b + 1) * size).toInt()))
            var lo = Double.POSITIVE_INFINITY
            var hi = Double.NEGATIVE_INFINITY
            for (i in i0 until i1) { lo = minOf(lo, volts[i]); hi = maxOf(hi, volts[i]) }
            vMin += sig(lo, 4)
            vMax += sig(hi, 4)
        }
        return buildJsonObject {
            put("points_total", n); put("points_returned", 2 * buckets); put("method", "min/max per bucket")
            put("buckets", buckets); put("t0_s", t0); put("bucket_s", sig(size * pre.xincrement))
            put("v_min", JsonArray(vMin)); put("v_max", JsonArray(vMax))
        }
    }

    /** A NumPy file (.npy, version 1.0) with the first [count] voltages as float32. */
    fun toNpy(volts: DoubleArray, count: Int = volts.size): ByteArray {
        var head = "{'descr': '<f4', 'fortran_order': False, 'shape': ($count,), }"
        head += " ".repeat(Math.floorMod(-(head.length + 11), 64)) + "\n"
        val out = java.nio.ByteBuffer.allocate(10 + head.length + 4 * count).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.put(0x93.toByte()).put("NUMPY".toByteArray(Charsets.ISO_8859_1)).put(1).put(0)
        out.putShort(head.length.toShort()).put(head.toByteArray(Charsets.ISO_8859_1))
        for (i in 0 until count) out.putFloat(volts[i].toFloat())
        return out.array()
    }

    fun toCsv(volts: DoubleArray, pre: Preamble, maxBytes: Int = 100_000, startIndex: Int = 0): String =
        String(csvPoints(volts, pre, maxBytes, startIndex).first, Charsets.ISO_8859_1)

    /** The CSV (as bytes: half the memory of a string on an old Android) and how many points are in it. */
    fun csvPoints(volts: DoubleArray, pre: Preamble, maxBytes: Int, startIndex: Int = 0): Pair<ByteArray, Int> {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 32 * volts.size + 100))
        fun line(s: String) { out.write(s.toByteArray(Charsets.ISO_8859_1)); out.write('\n'.code) }
        line("time_s,volts")
        var size = out.size()
        var written = 0
        for (i in volts.indices) {
            val line = formatG(timeOf(i, pre, startIndex), 9) + "," + formatG(volts[i], 6)
            if (size + line.length + 1 > maxBytes) break
            line(line)
            size += line.length + 1
            written++
        }
        if (written < volts.size) line("# truncated: $written of ${volts.size} points returned (limit $maxBytes bytes)")
        return out.toByteArray() to written
    }
}
