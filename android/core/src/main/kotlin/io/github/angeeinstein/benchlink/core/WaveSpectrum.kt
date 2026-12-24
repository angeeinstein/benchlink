package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The spectrum of a recorded waveform: its strongest frequencies as numbers. A port of
 * agent/benchlink_agent/spectrum.py with the same results (RigolParityTest compares them).
 *
 * The whole record counts, however many points it has: for frequencies far below the sample rate it
 * is low-pass filtered and thinned out first (four moving averages one after the other, whose fall
 * towards maxHz is corrected afterwards), so a ripple of some kHz can be found at 1 GSa/s.
 */
object WaveSpectrum {
    private const val MAX_FFT = 65536
    private const val MAX_AVERAGES = 8
    private const val MIN_POINTS = 64
    /** Samples kept per period of maxHz: what folds back into the range is 68 dB down. */
    private const val OVERSAMPLE = 8
    private const val STAGES = 4
    /** A peak is at least this far above the noise (power). */
    private const val PEAK_POWER = 30.0
    /** Noise: its median power by that of its lower quarter. */
    private const val QUARTER = 2.41
    private const val MAX_TOPS = 300
    /** Lines on each side of a peak that show the noise there. */
    private const val AROUND = 160

    private fun volts(x: Double): JsonElement = if (x >= 1e-9) Waveform.sig(x, 4) else JsonPrimitive(0.0)
    private fun hz(x: Double) = Waveform.formatG(x, 3) + " Hz"

    /** Every [d]-th sample after [STAGES] moving averages over [d] samples. */
    private fun thinOut(samples: DoubleArray, d: Int): DoubleArray {
        var x = samples
        repeat(STAGES) {
            val s = DoubleArray(x.size + 1)
            for (i in x.indices) s[i + 1] = s[i] + x[i]
            x = DoubleArray(x.size - d + 1) { (s[it + d] - s[it]) / d }
        }
        return DoubleArray((x.size + d - 1) / d) { x[it * d] }
    }

    fun analyze(volts: DoubleArray, dt: Double, minHz: Double?, maxHz: Double?, peaks: Int = 10, maxPoints: Int = 100): JsonObject {
        val n = volts.size
        if (!(dt > 0)) throw ActionException("the scope gave no time step for this record")
        if (n < MIN_POINTS) throw ActionException("a spectrum needs at least $MIN_POINTS points (got $n)")
        val fs = 1.0 / dt
        val top = min(maxHz?.takeIf { it > 0 } ?: (fs / 2), fs / 2)
        var lowest = 3.0 / (n * dt) // below: not to be told from the mean value
        if (top <= lowest) {
            throw ActionException(
                "the record is only ${Waveform.formatG(n * dt, 3)} s long, so nothing below ${hz(lowest)} can be told from it. " +
                    "Record longer (a slower timebase)",
            )
        }
        if (minHz != null && minHz > 0 && minHz >= top) throw ActionException("min_hz must be below max_hz and half the sample rate (${hz(top)})")
        val mean = Waveform.fsum(volts) / n
        var x = DoubleArray(n) { volts[it] - mean }
        val d = max(1L, min((fs / (OVERSAMPLE * top)).toLong(), (n / 256).toLong())).toInt()
        if (d > 1) x = thinOut(x, d)
        val rate = fs / d
        val m = x.size
        val seg = min(m, MAX_FFT)
        var size = 1
        while (size < seg) size *= 2
        val averages = if (m == seg) 1 else min(MAX_AVERAGES, 1 + (m - seg + seg / 2 - 1) / (seg / 2))
        val window = DoubleArray(seg) { 0.5 - 0.5 * cos(2 * PI * it / seg) }
        val weight = window.sum()
        val middle = seg / 2.0
        var lever = 0.0
        for (i in 0 until seg) lever += window[i] * (i - middle) * (i - middle)
        val half = size / 2
        val power = DoubleArray(half + 1)
        for (a in 0 until averages) {
            val at = if (averages > 1) ((m - seg).toLong() * a / (averages - 1)).toInt() else 0
            // without mean and drift, as the window sees them: otherwise they leave some of themselves at the low end
            var rest = 0.0
            for (i in 0 until seg) rest += x[at + i] * window[i]
            rest /= weight
            var drift = 0.0
            for (i in 0 until seg) drift += (x[at + i] - rest) * window[i] * (i - middle)
            drift /= lever
            val re = DoubleArray(size)
            val im = DoubleArray(size)
            for (i in 0 until seg) re[i] = (x[at + i] - rest - drift * (i - middle)) * window[i]
            Spectrum.fft(re, im)
            for (k in 0..half) power[k] += (re[k] * re[k] + im[k] * im[k]) / averages
        }
        val binHz = rate / size
        if (d > 1) { // what the moving averages took away
            for (k in 1..half) {
                val w = PI * k * binHz / fs
                val g = (sin(w * d) / (d * sin(w))).pow(STAGES)
                power[k] = if (g * g > 1e-6) power[k] / (g * g) else 0.0
            }
        }
        lowest = 3.0 * rate / seg
        val first = max(1, ceil(max(minHz ?: 0.0, lowest) / binHz).toInt())
        val last = min(half - 1, (top / binHz + 1e-9).toInt())
        if (last < first) throw ActionException("the range is narrower than one step of this record (${hz(binHz)}). Widen it, or record longer (a slower timebase)")
        val byEnergy = 2.0 / (size * window.sumOf { it * it })
        val byHeight = sqrt(2.0) / weight
        val perLine = size.toDouble() / seg
        val width = Math.rint(AROUND * perLine).toInt()
        // the noise where it is strongest in the range
        val end = max(last, min(first + width - 1, half - 1))
        var noise = 0.0
        for (k in first..end step width) if (k == first || k + width - 1 <= end) noise = max(noise, noise(power, k, min(k + width - 1, end)))
        val lobe = ceil(2 * perLine).toInt()

        // Every top counts for telling side lobes from frequencies, also one outside the range (hum below it);
        // listed are those within it, or within one line of its ends.
        val line = ceil(perLine).toInt()
        val low = max(ceil(lowest / binHz).toInt(), first - line)
        val high = min(half - 1, last + line)
        val tops = (1..min(half - 1, 2 * last)).filter { power[it] >= power[it - 1] && power[it] > power[it + 1] }
        val strong = ArrayList<Int>()
        val found = ArrayList<Int>()
        for (k in tops.sortedWith(compareBy({ -power[it] }, { it }))) {
            if (found.size >= peaks || strong.size >= MAX_TOPS || power[k] <= 0) break
            var leaks = 0.0
            for (f in strong) leaks += sqrt(power[f]) * leak(abs(k - f) / perLine, f / perLine)
            if (sqrt(power[k]) > leaks && power[k] > PEAK_POWER * noise(power, k - width, k + width)) {
                strong += k
                if (k in low..high) found += k
            }
        }
        val listed = found.map { k ->
            var at = k * binHz
            if (power[k - 1] > 0 && power[k + 1] > 0) {
                val a = ln(power[k - 1]); val b = ln(power[k]); val c = ln(power[k + 1])
                if (a - 2 * b + c < 0) at += 0.5 * (a - c) / (a - 2 * b + c) * binHz
            }
            // its whole main lobe, but nothing of a neighbour's: only as far as it falls
            var lo = k
            var hi = k
            while (lo > max(1, k - lobe) && power[lo - 1] <= power[lo]) lo--
            while (hi < min(half, k + lobe) && power[hi + 1] <= power[hi]) hi++
            var sum = 0.0
            for (i in lo..hi) sum += power[i]
            val rms = sqrt(byEnergy * sum)
            buildJsonObject { put("hz", Waveform.sig(at, 5)); put("rms_v", volts(rms)); put("vpp_v", volts(rms * 2 * sqrt(2.0))) }
        }

        val bins = last - first + 1
        val buckets = min(maxPoints, bins)
        val curve = (0 until buckets).map { b ->
            val from = first + (b.toLong() * bins / buckets).toInt()
            val to = first + ((b + 1).toLong() * bins / buckets).toInt()
            var high = 0.0
            for (i in from until to) high = max(high, power[i])
            volts(byHeight * sqrt(high))
        }
        var all = 0.0
        for (k in first..last) all += power[k]
        return buildJsonObject {
            put("peaks", JsonArray(listed))
            put("min_hz", Waveform.sig(first * binHz, 5))
            put("max_hz", Waveform.sig(last * binHz, 5))
            put("resolution_hz", Waveform.sig(2.5 * rate / seg, 3))
            put("lowest_hz", Waveform.sig(lowest, 3))
            put("rms_v", volts(sqrt(byEnergy * all)))
            put("floor_v", volts(byHeight * sqrt(noise)))
            put("averages", averages)
            put("duration_s", Waveform.sig(n * dt, 6))
            putJsonObject("curve") {
                put("from_hz", Waveform.sig(first * binHz, 5))
                put("step_hz", Waveform.sig(bins * binHz / buckets, 5))
                put("rms_v", JsonArray(curve))
            }
        }
    }

    /** The noise from [a] to [b]. From the lower quarter: with many lines close together the median is no noise any more. */
    private fun noise(power: DoubleArray, a: Int, b: Int): Double {
        val some = power.copyOfRange(max(1, a), min(power.size - 1, b + 1)).also { it.sort() }
        return some[some.size / 4] * QUARTER
    }

    /** How much of a line's height can show up as side lobes that far away (Hann window, with a margin of 2). */
    private fun leak(lines: Double, fromZero: Double): Double {
        if (lines < 1) return 1e9 // the same line
        val d = max(lines, 2.0)
        val leak = 2.0 / (PI * d * (d * d - 1.0))
        // next to 0 Hz it is hum or drift with less than a few periods in the record, which reaches further
        return if (fromZero < 4) 10 * leak else leak
    }
}
