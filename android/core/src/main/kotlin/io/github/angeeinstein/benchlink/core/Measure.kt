package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The measurement engine: a measurement is a pipeline the caller describes (a JSON object, see
 * docs/MEASURE.md), run on the phone at the inputs' full rate, so that what is too fast for a
 * request per value (a stopwatch to the millisecond, a pendulum's period, a fan's speed) is
 * measured where it happens; the caller gets numbers back.
 *
 * Inputs arrive as clocks: a clock is one stream of samples (the accelerometer, the microphone's
 * level, a camera area, ...) with its channels (acc.x, acc.y, acc.z). Steps run in the order given,
 * each on the clock of what it reads: a formula computes a new value per sample, a block keeps
 * state (statistics, events at a threshold, a frequency, ...). Before a start condition comes true,
 * only formulas and filters run; afterwards every block, until the duration, a stop condition or
 * the timeout ends the measurement.
 *
 * New kinds of steps register in [StepTypes] (one could later run a script); nothing else changes.
 * Not thread-safe by itself: the driver feeds it under one lock.
 */
class MeasureEngine(
    val spec: JsonObject,
    /** clock -> its channels, as the inputs of this phone offer them. */
    available: Map<String, List<String>>,
    /**
     * Clocks whose values may not leave the phone at their own rate (the microphone's samples: that
     * would be the recording itself): no curves of them, no event times; numbers computed from them only.
     */
    private val privateClocks: Set<String> = emptySet(),
) {
    enum class State { WAITING, RUNNING, DONE }

    /** The clocks this measurement reads (the driver starts only those inputs). */
    val clocks: Set<String>
    val params: Map<String, Double>
    val durationS: Double?
    val timeoutS: Double
    val maxPoints: Int

    var state = State.WAITING
        private set
    /** Seconds after the beginning when the start condition came true (0 without one). */
    var startedAt = Double.NaN
        private set
    var endedAt = Double.NaN
        private set
    var reason: String? = null
        private set
    /** The newest time any input delivered (seconds since the beginning). */
    var now = 0.0
        private set
    val warnings = mutableListOf<String>()

    private val channelSlot = HashMap<String, Int>()     // "acc.x" -> slot in values
    private val channelClock = HashMap<String, String>()  // "acc.x" -> "acc"
    private val clockSlots = HashMap<String, IntArray>()  // clock -> slots in the order of its channels
    private var values = DoubleArray(0)
    private val steps = mutableListOf<Step>()
    private val stepsById = LinkedHashMap<String, Step>()
    private val onClock = HashMap<String, MutableList<Step>>()
    private val startCond: Formula?
    private val stopCond: Formula?
    private val results = LinkedHashMap<String, Formula>()
    private val curves = LinkedHashMap<String, Curve>()
    private val samples = HashMap<String, Long>()
    private val firstT = HashMap<String, Double>()
    /** The newest time of each clock: a sample never goes back before it (a source's clock may jitter). */
    private val lastT = HashMap<String, Double>()
    private val usedClocks = LinkedHashSet<String>()
    /** Set while compiling when a formula reads a private value per sample (a sound sample, or a step made of them). */
    private var tainted = false

    init {
        var n = 0
        for ((clock, chans) in available) {
            val slots = IntArray(chans.size)
            for ((k, c) in chans.withIndex()) {
                slots[k] = n
                channelSlot[c] = n++
                channelClock[c] = clock
            }
            clockSlots[clock] = slots
        }
        values = DoubleArray(n) { Double.NaN }

        params = (spec["params"] as? JsonObject)?.mapValues { (k, v) ->
            if (!NAME_RE.matches(k) || k in RESERVED) throw MeasureException("params: '$k' is not a usable name (letters, digits, _; not t, elapsed or a constant)")
            (v as? JsonPrimitive)?.doubleOrNull ?: throw MeasureException("params: $k must be a number")
        } ?: emptyMap()

        val stepList = spec["steps"] as? JsonArray ?: JsonArray(emptyList())
        if (stepList.size > MAX_STEPS) throw MeasureException("at most $MAX_STEPS steps")
        for ((i, e) in stepList.withIndex()) {
            val o = e as? JsonObject ?: throw MeasureException("steps[$i] must be an object")
            val id = o.strOrNull("id") ?: throw MeasureException("steps[$i] needs an id")
            idProblem(id)?.let { throw MeasureException("steps[$i]: id '$id' is not usable: $it") }
            val type = o.strOrNull("type") ?: if ("formula" in o) "formula" else throw MeasureException("step $id needs a type (${StepTypes.names().joinToString(", ")}) or a formula")
            val make = StepTypes.get(type) ?: throw MeasureException("step $id: unknown type '$type' (there are ${StepTypes.names().joinToString(", ")})")
            tainted = false
            val step = try {
                make(StepContext(this, id, o))
            } catch (e: FormulaException) {
                throw MeasureException("step $id: ${e.message}")
            }
            // on the sound's clock, or reading it per sample from another: its values stay on the phone
            if ((step.clock != null && step.clock in privateClocks) || tainted) step.private = true
            steps += step
            stepsById[id] = step
            step.clock?.let { c -> onClock.getOrPut(c) { mutableListOf() } += step; usedClocks += c }
        }

        fun cond(key: String): Formula? = spec.strOrNull(key)?.takeIf { it.isNotBlank() }?.let {
            try { compile(it) } catch (e: FormulaException) { throw MeasureException("$key: ${e.message}") }
        }
        startCond = cond("start")
        stopCond = cond("stop")
        (spec["results"] as? JsonObject)?.forEach { (k, v) ->
            if (!NAME_RE.matches(k)) throw MeasureException("results: '$k' is not a usable name")
            val text = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw MeasureException("results: $k must be a formula (text)")
            results[k] = try { compile(text) } catch (e: FormulaException) { throw MeasureException("results.$k: ${e.message}") }
        }
        maxPoints = (spec.num("max_points")?.toInt() ?: 400).coerceIn(10, MAX_POINTS)
        (spec["record"] as? JsonArray)?.forEach { e ->
            val name = (e as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw MeasureException("record lists names of steps or inputs")
            val step = stepsById[name]
            val clock = step?.clock ?: channelClock[name]
                ?: throw MeasureException("record: '$name' is no step with a value per sample and no input (${availableText()})")
            if (clock in privateClocks || step?.private == true) {
                throw MeasureException("record: '$name' runs at the rate of the microphone's sound, which would be a recording (record_audio is for that, with its own access): record mic.level, mic.freq or a step on them instead")
            }
            val get: () -> Double = if (step != null) ({ step.value() }) else channelSlot.getValue(name).let { s -> { values[s] } }
            curves[name] = Curve(clock, get)
            usedClocks += clock
        }
        if (curves.size > MAX_CURVES) throw MeasureException("record at most $MAX_CURVES curves")
        durationS = paramOrNum("duration_s")?.also { if (it <= 0) throw MeasureException("duration_s must be above 0") }
        timeoutS = (paramOrNum("timeout_s") ?: ((durationS ?: 60.0) + if (startCond != null) 60.0 else 0.0)).coerceAtLeast(0.1)
        if (!fastest) paramOrNum("rate_hz")?.let { if (it <= 0) throw MeasureException("rate_hz must be above 0") }
        if (durationS == null && stopCond == null && paramOrNum("timeout_s") == null) {
            warnings += "no duration_s, stop or timeout_s: the measurement ends after ${timeoutS.toInt()} s"
        }
        if (usedClocks.isEmpty()) throw MeasureException("the measurement reads no input: a step or record must use one (${availableText()})")
        clocks = usedClocks
        if (startCond == null) { state = State.RUNNING; startedAt = 0.0; steps.forEach { it.begin(0.0) } }
    }

    private val fastest: Boolean get() = (spec["rate_hz"] as? JsonPrimitive)?.let { it.isString && it.content == "max" } == true

    /** The sensors' rate asked for (`rate_hz`: a number, a param or "max"), at most [max], the fastest this phone gives. */
    fun sensorRate(max: Double): Double = if (fastest) max else minOf(paramOrNum("rate_hz") ?: 100.0, max).coerceAtLeast(1.0)

    /** A number of the measurement, or the name of a param. */
    fun paramOrNum(k: String): Double? {
        val p = spec[k] as? JsonPrimitive ?: return null
        return p.doubleOrNull ?: (if (p.isString) params[p.content] else null) ?: throw MeasureException("$k must be a number or a param")
    }

    /** Why [id] cannot name a step, or null. */
    private fun idProblem(id: String): String? = when {
        !NAME_RE.matches(id) -> "only letters, digits and _, not starting with a digit, at most 32"
        id in Formula.FUNCTIONS.keys -> "it is the name of a formula function; call the step e.g. ${id}_1"
        id in Formula.CONSTANTS.keys -> "it is the name of a constant"
        id in RESERVED -> "it is the name of a time (t, elapsed)"
        id in params -> "a param has this name"
        id in stepsById -> "another step has this id"
        isInputName(id) -> "an input has this name"
        else -> null
    }

    private fun isInputName(n: String) = n in channelSlot || channelSlot.keys.any { it.startsWith("$n.") }

    fun availableText(): String = clockSlots.keys.joinToString("; ") { c -> channelSlot.filter { channelClock[it.key] == c }.keys.joinToString(", ") }

    /** Compiles a formula against the inputs, params, earlier steps, t and elapsed. */
    internal fun compile(text: String, clocksUsed: MutableList<String>? = null): Formula = Formula.compile(text) { name -> resolve(name, clocksUsed) }

    private fun resolve(name: String, clocksUsed: MutableList<String>?): (() -> Double)? {
        when (name) {
            "t" -> return { now }
            "elapsed" -> return { if (startedAt.isNaN()) Double.NaN else now - startedAt }
        }
        params[name]?.let { v -> return { v } }
        channelSlot[name]?.let { s ->
            if (channelClock.getValue(name) in privateClocks) tainted = true
            clocksUsed?.add(channelClock.getValue(name))
            usedClocks += channelClock.getValue(name)
            return { values[s] }
        }
        val dot = name.indexOf('.')
        val id = if (dot < 0) name else name.substring(0, dot)
        val step = stepsById[id] ?: return null
        if (dot < 0) {
            if (step.private) tainted = true
            step.clock?.let { clocksUsed?.add(it) }
            return { step.value() }
        }
        val out = name.substring(dot + 1)
        return step.output(out) ?: throw FormulaException("step $id has no output '$out' (it has ${step.outputNames().joinToString(", ")})")
    }

    fun step(id: String): Step? = stepsById[id]

    // -- feeding -------------------------------------------------------------------------------

    /** One sample of [clock] at [t] seconds after the beginning: its channels' values in order. */
    fun feed(clock: String, t: Double, v: DoubleArray) {
        if (state == State.DONE) return
        val slots = clockSlots[clock] ?: return
        for (k in slots.indices) if (k < v.size) values[slots[k]] = v[k]
        tick(clock, t)
        conditions(t)
    }

    /** Many samples of a one-channel clock (the microphone's sound): [n] samples from [t0], [dt] apart. */
    fun feedBlock(clock: String, t0: Double, dt: Double, v: FloatArray, n: Int) {
        if (state == State.DONE) return
        val slot = clockSlots[clock]?.firstOrNull() ?: return
        for (i in 0 until n) {
            values[slot] = v[i].toDouble()
            tick(clock, t0 + i * dt)
            // per sample: a start or stop to the sample, and nothing counted after the end
            conditions(t0 + i * dt)
            if (state == State.DONE) return
        }
    }

    private fun tick(clock: String, time: Double) {
        val prev = lastT[clock]
        val t = if (prev != null && time < prev) prev else time
        lastT[clock] = t
        if (t > now) now = t
        samples[clock] = (samples[clock] ?: 0L) + 1
        if (clock !in firstT) firstT[clock] = t
        val list = onClock[clock]
        if (list != null) {
            val running = state == State.RUNNING
            for (s in list) if (running || !s.gated) s.tick(t)
        }
        if (state == State.RUNNING) for (c in curves.values) if (c.clock == clock) c.add(t)
    }

    private fun conditions(t: Double) {
        if (state == State.WAITING && startCond != null && truth(startCond.eval())) {
            state = State.RUNNING
            startedAt = t
            steps.forEach { it.begin(t) }
        }
        if (state == State.RUNNING) {
            when {
                durationS != null && t - startedAt >= durationS -> finish(t, "duration")
                stopCond != null && truth(stopCond.eval()) -> finish(t, "stop condition")
            }
        }
        if (state != State.DONE && t >= timeoutS) finish(t, if (state == State.WAITING) "timeout: the start condition never came true" else "timeout")
    }

    /** The clock's time passed without samples (an input that delivers nothing): the time limits still apply. */
    fun checkTime(t: Double) {
        if (state == State.DONE) return
        if (t > now) now = t
        conditions(t)
    }

    /** Ends the measurement ([why]: stopped, an error, ...); what was measured so far stays. */
    fun finish(t: Double, why: String) {
        if (state == State.DONE) return
        endedAt = max(t, now)
        reason = why
        state = State.DONE
    }

    // -- reports -------------------------------------------------------------------------------

    /** What the measurement found so far ([withCurves]: with the recorded curves, of at most [points] points each). */
    fun report(withCurves: Boolean, points: Int = maxPoints): JsonObject = buildJsonObject {
        put("state", state.name.lowercase())
        reason?.let { put("ended_by", it) }
        put("t_s", r4(if (state == State.DONE) endedAt else now))
        if (!startedAt.isNaN()) put("started_at_s", r4(startedAt))
        if (!startedAt.isNaN()) put("measured_s", r4((if (state == State.DONE) endedAt else now) - startedAt))
        putJsonObject("steps") { for (s in steps) put(s.id, s.report()) }
        if (results.isNotEmpty()) putJsonObject("results") { for ((k, f) in results) put(k, num(f.eval())) }
        putJsonObject("inputs") {
            for (c in usedClocks) putJsonObject(c) {
                val n = samples[c] ?: 0L
                put("samples", n)
                val f = firstT[c]
                if (n > 1 && f != null && now > f) put("rate_hz", r4((n - 1) / (now - f)))
            }
        }
        if (withCurves && curves.isNotEmpty()) putJsonObject("curves") { for ((k, c) in curves) put(k, c.json(points.coerceIn(10, MAX_POINTS))) }
        if (warnings.isNotEmpty()) putJsonArray("warnings") { warnings.forEach { add(JsonPrimitive(it)) } }
    }

    /**
     * A recorded value over time (only while running). It keeps up to [KEEP] points; when they are full,
     * each two become their mean, and from then on a point is the mean of twice as many samples.
     */
    private class Curve(val clock: String, val get: () -> Double) {
        private var t = DoubleArray(256)
        private var v = DoubleArray(256)
        private var n = 0
        /** Samples per kept point. */
        private var stride = 1
        private var samples = 0L
        // the point being filled: its first time, the sum and count of its values, and how many samples it saw
        private var pt = 0.0
        private var sum = 0.0
        private var count = 0
        private var seen = 0

        fun add(time: Double) {
            samples++
            if (seen == 0) { pt = time; sum = 0.0; count = 0 }
            val x = get()
            if (!x.isNaN()) { sum += x; count++ }
            if (++seen < stride) return
            seen = 0
            if (n == t.size) {
                if (n >= KEEP) {
                    for (i in 0 until n / 2) { t[i] = t[2 * i]; v[i] = mean(v[2 * i], v[2 * i + 1]) }
                    n /= 2
                    stride *= 2
                    // this point is only the first half of one of the new width
                    seen = stride / 2
                    return
                }
                t = t.copyOf(n * 2); v = v.copyOf(n * 2)
            }
            t[n] = pt; v[n] = if (count == 0) Double.NaN else sum / count; n++
        }

        private fun mean(a: Double, b: Double) = if (a.isNaN()) b else if (b.isNaN()) a else (a + b) / 2

        fun json(maxPoints: Int): JsonObject {
            val step = max(1, (n + maxPoints - 1) / maxPoints)
            return buildJsonObject {
                // thinned: say so, or a short event looks as if it had not happened
                if (step * stride > 1) {
                    put("averaged_over", step * stride)
                    put("samples", samples)
                }
                putJsonArray("t") { var i = 0; while (i < n) { add(r4(t[i])); i += step } }
                putJsonArray("v") {
                    var i = 0
                    while (i < n) {
                        // the mean of each bucket
                        var s = 0.0; var c = 0
                        for (k in i until min(n, i + step)) if (!v[k].isNaN()) { s += v[k]; c++ }
                        add(if (c == 0) JsonNull else num(s / c))
                        i += step
                    }
                }
            }
        }
    }

    companion object {
        val NAME_RE = Regex("^[A-Za-z_][A-Za-z0-9_]{0,31}$")
        val RESERVED = setOf("t", "elapsed") + Formula.CONSTANTS.keys + Formula.FUNCTIONS.keys
        const val MAX_STEPS = 40
        const val MAX_CURVES = 8
        const val MAX_POINTS = 5000
        /** Points a curve keeps on the phone (a power of two times 256): more than a report gives, so max_points can ask for them. */
        const val KEEP = 16384

        fun truth(v: Double) = v != 0.0 && !v.isNaN()
        fun r1(v: Double): Double = Math.round(v * 10) / 10.0
        fun r4(v: Double): Double = if (v.isNaN() || v.isInfinite()) v else Math.round(v * 10000) / 10000.0
        /** A number for JSON, with 6 significant digits; NaN and infinity as null. */
        fun num(v: Double): JsonElement {
            if (v.isNaN() || v.isInfinite()) return JsonNull
            if (v == 0.0) return JsonPrimitive(0)
            val mag = kotlin.math.floor(kotlin.math.log10(abs(v))).toInt()
            val f = Math.pow(10.0, (5 - mag).toDouble())
            return JsonPrimitive(Math.rint(v * f) / f)
        }
    }
}

class MeasureException(message: String) : Exception(message)

/** What a step's factory gets: its JSON, its id and the engine to compile formulas against. */
class StepContext(val engine: MeasureEngine, val id: String, val json: JsonObject) {
    fun str(k: String): String? = json.strOrNull(k)
    /** A number, or the name of a param (presets let the caller set a threshold). */
    fun num(k: String): Double? = json[k]?.let { e ->
        val p = e as? JsonPrimitive ?: throw MeasureException("step $id: $k must be a number")
        p.doubleOrNull ?: if (p.isString) (engine.params[p.content] ?: throw MeasureException("step $id: $k is neither a number nor a param ('${p.content}')")) else null
            ?: throw MeasureException("step $id: $k must be a number")
    }

    /** The input a block reads ([key], default "input"): a step or an input channel, with its clock. */
    fun input(key: String = "input"): Pair<String, Formula> {
        val name = str(key) ?: throw MeasureException("step $id needs $key (a step or an input: ${engine.availableText()})")
        val clocks = mutableListOf<String>()
        val f = engine.compile(name, clocks)
        val clock = clocks.firstOrNull() ?: throw MeasureException("step $id: $key '$name' has no samples (a param or an output of a block cannot be an input)")
        return clock to f
    }

    /** A formula step's clock: `on` if given, else the first input it reads. */
    fun formula(key: String = "formula"): Pair<String, Formula> {
        val text = str(key) ?: throw MeasureException("step $id needs $key")
        val clocks = mutableListOf<String>()
        val f = engine.compile(text, clocks)
        val on = str("on")
        if (on != null) {
            val c = mutableListOf<String>()
            engine.compile(on, c)
            return (c.firstOrNull() ?: throw MeasureException("step $id: on must name an input or a step with samples")) to f
        }
        return (clocks.firstOrNull() ?: throw MeasureException("step $id: the formula reads no input; say which input's samples it runs on with on")) to f
    }
}

/**
 * One step of a pipeline. [tick] runs for every sample of its [clock] (blocks only while the
 * measurement runs: [gated]); [value] is its value per sample, [output] its named results.
 */
abstract class Step(val id: String, val clock: String?) {
    open val gated = true
    /** On a private clock (the microphone's samples): the report keeps no values at that rate. */
    var private = false
    open fun begin(t: Double) {}
    abstract fun tick(t: Double)
    abstract fun value(): Double
    /** The getter of a named result (`hits.count`), or null. */
    open fun output(name: String): (() -> Double)? = null
    open fun outputNames(): List<String> = emptyList()
    /** What it found, for the report. */
    open fun report(): JsonElement = MeasureEngine.num(value())
}

/** Kinds of steps by name. New kinds (a script, say) are added here and need nothing else. */
object StepTypes {
    private val types = LinkedHashMap<String, (StepContext) -> Step>()

    fun register(name: String, make: (StepContext) -> Step) { types[name] = make }
    fun get(name: String) = types[name]
    fun names(): List<String> = types.keys.toList()

    init {
        register("formula") { c -> val (clock, f) = c.formula(); FormulaStep(c.id, clock, f) }
        register("smooth") { c -> val (clock, f) = c.input(); SmoothStep(c.id, clock, f, c.num("tau_s"), c.num("window_s")) }
        register("derivative") { c -> val (clock, f) = c.input(); DerivativeStep(c.id, clock, f) }
        register("integral") { c -> val (clock, f) = c.input(); IntegralStep(c.id, clock, f) }
        register("baseline") { c -> val (clock, f) = c.input(); BaselineStep(c.id, clock, f, c.num("seconds") ?: 1.0) }
        register("stats") { c -> val (clock, f) = c.input(); StatsStep(c.id, clock, f) }
        register("events") { c ->
            val (clock, f) = c.input()
            val above = c.num("above") ?: throw MeasureException("step ${c.id}: events needs above (the threshold)")
            val edge = c.str("edge") ?: "rising"
            if (edge !in listOf("rising", "falling", "both")) throw MeasureException("step ${c.id}: edge must be rising, falling or both")
            EventsStep(c.id, clock, f, above, c.num("below") ?: above, edge, c.num("min_gap_s") ?: 0.0)
        }
        register("timer") { c ->
            fun ev(k: String) = (c.str(k) ?: throw MeasureException("step ${c.id}: timer needs $k (an events step)")).let { n ->
                c.engine.step(n) as? EventsStep ?: throw MeasureException("step ${c.id}: $k must be an earlier events step, not '$n'")
            }
            TimerStep(c.id, ev("start"), ev("stop"))
        }
        register("frequency") { c ->
            val (clock, f) = c.input()
            FrequencyStep(c.id, clock, f, c.num("min_hz"), c.num("max_hz"), c.num("window_s"))
        }
        register("spectrum") { c ->
            val (clock, f) = c.input()
            SpectrumStep(c.id, clock, f, c.num("min_hz"), c.num("max_hz"), c.num("window_s"), (c.num("peaks") ?: 5.0).toInt().coerceIn(1, 20))
        }
        register("slope") { c -> val (clock, f) = c.input(); SlopeStep(c.id, clock, f, c.num("window_s")) }
    }
}

// -- the steps ---------------------------------------------------------------------------------

/** A new value per sample from a formula. */
class FormulaStep(id: String, clock: String, private val f: Formula) : Step(id, clock) {
    override val gated = false
    private var v = Double.NaN
    override fun tick(t: Double) { v = f.eval() }
    override fun value() = v
}

/** A smoothed input: exponential with time constant tau_s (default 0.1 s), or the mean over window_s (at most [MAX_SAMPLES] samples). */
class SmoothStep(id: String, clock: String, private val f: Formula, tau: Double?, private val window: Double?) : Step(id, clock) {
    override val gated = false
    private val tau = (tau ?: 0.1).coerceAtLeast(1e-6)
    private var v = Double.NaN
    private var lastT = Double.NaN
    private val win = if (window != null) SampleBuffer(MAX_SAMPLES) else null
    private var sum = 0.0

    init {
        if (window != null && window <= 0) throw MeasureException("step $id: window_s must be above 0")
    }

    override fun tick(t: Double) {
        val x = f.eval()
        if (x.isNaN()) return
        val w = win
        if (w != null) {
            // the oldest samples leave the window by time, or when it is full (a very long window on the sound)
            while (w.size > 0 && (w.oldestT() < t - window!! || w.size == MAX_SAMPLES)) sum -= w.removeOldest()
            w.add(t, x); sum += x
            v = sum / w.size
            return
        }
        v = if (v.isNaN() || lastT.isNaN()) x else { val dt = (t - lastT).coerceAtLeast(0.0); v + dt / (tau + dt) * (x - v) }
        lastT = t
    }

    override fun value() = v

    companion object { const val MAX_SAMPLES = 1 shl 16 }
}

/** Change per second of its input. */
class DerivativeStep(id: String, clock: String, private val f: Formula) : Step(id, clock) {
    override val gated = false
    private var v = Double.NaN
    private var px = Double.NaN
    private var pt = Double.NaN

    override fun tick(t: Double) {
        val x = f.eval()
        if (!px.isNaN() && t > pt && !x.isNaN()) v = (x - px) / (t - pt)
        if (!x.isNaN()) { px = x; pt = t }
    }

    override fun value() = v
}

/** Its input summed over time (trapezoids) from the start. */
class IntegralStep(id: String, clock: String, private val f: Formula) : Step(id, clock) {
    private var v = 0.0
    private var px = Double.NaN
    private var pt = Double.NaN
    override fun begin(t: Double) { v = 0.0; px = Double.NaN }

    override fun tick(t: Double) {
        val x = f.eval()
        if (x.isNaN()) return
        if (!px.isNaN() && t > pt) v += (x + px) / 2 * (t - pt)
        px = x; pt = t
    }

    override fun value() = v
}

/**
 * The mean of its input over its first seconds (from its first sample after the start: an input
 * that begins late, such as a camera, still gets the whole time), then fixed: a reference.
 */
class BaselineStep(id: String, clock: String, private val f: Formula, private val seconds: Double) : Step(id, clock) {
    private var from = Double.NaN
    private var sum = 0.0
    private var n = 0
    private var v = Double.NaN
    private var m2 = 0.0
    private var last = Double.NaN
    override fun begin(t: Double) { from = Double.NaN; sum = 0.0; n = 0; v = Double.NaN; m2 = 0.0 }

    override fun tick(t: Double) {
        last = t
        if (!from.isNaN() && t - from > seconds) return
        val x = f.eval()
        if (x.isNaN()) return
        if (from.isNaN()) from = t
        val before = v
        sum += x; n++
        // the running mean until the time is over (so there is a value from the first sample on)
        v = sum / n
        if (n > 1) m2 += (x - before) * (x - v)
    }

    override fun value() = v
    override fun output(name: String): (() -> Double)? = when (name) {
        "ready" -> ({ if (n > 0 && last >= from + seconds) 1.0 else 0.0 })
        "std" -> ({ if (n > 1) sqrt(m2 / (n - 1)) else 0.0 })
        else -> null
    }
    override fun outputNames() = listOf("ready", "std")
}

/** min, max, mean, std, rms, pp (max - min), count, first, last of its input since the start. */
class StatsStep(id: String, clock: String, private val f: Formula) : Step(id, clock) {
    private var n = 0L
    private var sum = 0.0
    private var sum2 = 0.0
    private var lo = Double.NaN
    private var hi = Double.NaN
    private var first = Double.NaN
    private var last = Double.NaN
    private var mean = 0.0
    private var m2 = 0.0

    override fun begin(t: Double) { n = 0; sum = 0.0; sum2 = 0.0; lo = Double.NaN; hi = Double.NaN; first = Double.NaN; last = Double.NaN; mean = 0.0; m2 = 0.0 }

    override fun tick(t: Double) {
        val x = f.eval()
        if (x.isNaN()) return
        n++
        sum += x; sum2 += x * x
        if (lo.isNaN() || x < lo) lo = x
        if (hi.isNaN() || x > hi) hi = x
        if (first.isNaN()) first = x
        last = x
        // Welford: a steady standard deviation also for large values
        val d = x - mean
        mean += d / n
        m2 += d * (x - mean)
    }

    private val outs: Map<String, () -> Double> = mapOf(
        "mean" to { if (n == 0L) Double.NaN else mean },
        "min" to { lo }, "max" to { hi }, "pp" to { hi - lo },
        "std" to { if (n < 2) Double.NaN else sqrt(m2 / (n - 1)) },
        "rms" to { if (n == 0L) Double.NaN else sqrt(sum2 / n) },
        "count" to { n.toDouble() }, "first" to { first }, "last" to { last },
    )

    override fun value() = outs.getValue("mean")()
    override fun output(name: String) = outs[name]
    override fun outputNames() = outs.keys.toList()
    override fun report(): JsonElement = buildJsonObject { for ((k, g) in outs) put(k, MeasureEngine.num(g())) }
}

/**
 * Moments its input crosses a threshold: rising (at or above `above` after having been below
 * `below`), falling (below `below` after having been at or above `above`) or both; at most one per
 * min_gap_s. The moment is interpolated between the two samples around the crossing. The newest
 * [MAX_TIMES] moments are kept; count, first, last and the interval statistics cover all of them.
 */
class EventsStep(
    id: String, clock: String, private val f: Formula,
    private val above: Double, private val below: Double, private val edge: String, private val minGap: Double,
) : Step(id, clock) {
    /** The newest moments (a ring). */
    private val ring = SampleBuffer(MAX_TIMES)
    private var high: Boolean? = null
    private var px = Double.NaN
    private var pt = Double.NaN
    private var count = 0L
    private var first = Double.NaN
    private var last = Double.NaN
    private var lastInterval = Double.NaN
    // the intervals: Welford's running mean and spread, min, max
    private var iN = 0L
    private var iMean = 0.0
    private var iM2 = 0.0
    private var iMin = Double.NaN
    private var iMax = Double.NaN
    private var medianAt = -1L
    private var medianV = Double.NaN

    init {
        if (below > above) throw MeasureException("step $id: below must not be above above")
    }

    /** The kept moments, oldest first. */
    val times: List<Double> get() = ring.last(null).first.toList()

    override fun begin(t: Double) {
        ring.clear(); count = 0; high = null; px = Double.NaN
        first = Double.NaN; last = Double.NaN; lastInterval = Double.NaN
        iN = 0; iMean = 0.0; iM2 = 0.0; iMin = Double.NaN; iMax = Double.NaN; medianAt = -1
    }

    override fun tick(t: Double) {
        val x = f.eval()
        if (x.isNaN()) return
        val h = high
        // high from above upwards, low only strictly below below: a signal held at the threshold
        // (below = above) stays in its state instead of counting a crossing per sample
        if (h == null) {
            high = if (x >= above) true else if (x < below) false else null
        } else if (!h && x >= above) {
            high = true
            if (edge != "falling") hit(cross(above, x, t))
        } else if (h && x < below) {
            high = false
            if (edge != "rising") hit(cross(below, x, t))
        }
        px = x; pt = t
    }

    private fun cross(level: Double, x: Double, t: Double): Double =
        if (px.isNaN() || x == px || t <= pt) t else (pt + (level - px) / (x - px) * (t - pt)).coerceIn(pt, t)

    /** Told of every event as it happens (a timer pairs them so, whatever the kept history). */
    val listeners = mutableListOf<(Double) -> Unit>()

    private fun hit(at: Double) {
        if (!last.isNaN() && at - last < minGap) return
        count++
        for (l in listeners) l(at)
        if (!last.isNaN()) {
            val d = at - last
            lastInterval = d
            iN++
            val dm = d - iMean
            iMean += dm / iN
            iM2 += dm * (d - iMean)
            if (iMin.isNaN() || d < iMin) iMin = d
            if (iMax.isNaN() || d > iMax) iMax = d
        }
        if (first.isNaN()) first = at
        last = at
        ring.add(at, 0.0)
    }

    /** The median of the kept intervals, worked out again only after new events. */
    private fun median(): Double {
        if (medianAt != count) {
            medianAt = count
            val t = ring.last(null).first
            medianV = if (t.size < 2) Double.NaN else median(DoubleArray(t.size - 1) { t[it + 1] - t[it] })
        }
        return medianV
    }

    private val outs: Map<String, () -> Double> = mapOf(
        "count" to { count.toDouble() },
        "first" to { first },
        "last" to { last },
        "last_interval" to { lastInterval },
        "interval_mean" to { if (iN == 0L) Double.NaN else iMean },
        "interval_median" to { median() },
        "interval_std" to { if (iN < 2) Double.NaN else sqrt(iM2 / (iN - 1)) },
        "interval_min" to { iMin },
        "interval_max" to { iMax },
        // events per second over the whole span (first to last)
        "rate_hz" to { if (count < 2) Double.NaN else (count - 1) / (last - first) },
    )

    override fun value() = count.toDouble()
    override fun output(name: String) = outs[name]
    override fun outputNames() = outs.keys.toList()
    override fun report(): JsonElement = buildJsonObject {
        for ((k, g) in outs) put(k, MeasureEngine.num(g()))
        if (private) {
            // crossings at the sound's own rate would sketch the sound itself: counts and intervals only
            put("times_note", "no times: the input is the microphone's sound")
        } else {
            val all = times
            putJsonArray("times") { all.takeLast(REPORT_TIMES).forEach { add(MeasureEngine.r4(it)) } }
            if (count > REPORT_TIMES) put("times_note", "the last $REPORT_TIMES of $count")
        }
        if (count > MAX_TIMES) put("median_note", "interval_median of the last $MAX_TIMES events")
    }

    companion object {
        const val MAX_TIMES = 100_000
        const val REPORT_TIMES = 200
        fun median(a: DoubleArray): Double { val s = a.sortedArray(); return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }
    }
}

/**
 * A stopwatch between two events steps: each start event (when not running) starts it, the next
 * stop event after it stops it. With the same step for both, events pair up: 1-2, 3-4, ...
 */
class TimerStep(id: String, start: EventsStep, stop: EventsStep) : Step(id, null) {
    override fun tick(t: Double) {}
    // paired as the events happen: the events' kept history may roll over in long runs
    private var pending = Double.NaN
    private var n = 0L
    private var sum = 0.0
    private var lo = Double.NaN
    private var hi = Double.NaN
    private var first = Double.NaN
    private var last = Double.NaN
    private val recent = ArrayDeque<Double>()

    init {
        if (start === stop) {
            start.listeners += { t -> if (pending.isNaN()) pending = t else { done(t - pending); pending = Double.NaN } }
        } else {
            start.listeners += { t -> if (pending.isNaN()) pending = t }
            stop.listeners += { t -> if (!pending.isNaN() && t > pending) { done(t - pending); pending = Double.NaN } }
        }
    }

    override fun begin(t: Double) {
        pending = Double.NaN; n = 0; sum = 0.0; lo = Double.NaN; hi = Double.NaN; first = Double.NaN; last = Double.NaN; recent.clear()
    }

    private fun done(d: Double) {
        n++; sum += d
        if (lo.isNaN() || d < lo) lo = d
        if (hi.isNaN() || d > hi) hi = d
        if (first.isNaN()) first = d
        last = d
        recent.addLast(d)
        while (recent.size > EventsStep.REPORT_TIMES) recent.removeFirst()
    }

    /** The newest durations (at most [EventsStep.REPORT_TIMES]). */
    fun durations(): List<Double> = recent.toList()

    private val outs: Map<String, () -> Double> = mapOf(
        "count" to { n.toDouble() },
        "last" to { last },
        "first" to { first },
        "mean" to { if (n == 0L) Double.NaN else sum / n },
        "min" to { lo },
        "max" to { hi },
    )

    override fun value() = last
    override fun output(name: String) = outs[name]
    override fun outputNames() = outs.keys.toList()
    override fun report(): JsonElement = buildJsonObject {
        for ((k, g) in outs) put(k, MeasureEngine.num(g()))
        putJsonArray("durations") { recent.forEach { add(MeasureEngine.r4(it)) } }
        if (n > recent.size) put("durations_note", "the last ${recent.size} of $n")
    }
}

/** The newest samples of an input with their times, up to [cap] of them (it grows as samples come). */
class SampleBuffer(private val cap: Int) {
    private var t = DoubleArray(minOf(cap, 1024))
    private var v = DoubleArray(minOf(cap, 1024))
    var size = 0
        private set
    private var head = 0 // the next write

    private fun grow() {
        val n = minOf(cap, t.size * 2)
        val nt = DoubleArray(n); val nv = DoubleArray(n)
        // oldest first into the new arrays
        for (i in 0 until size) { val k = (head - size + i + 2 * t.size) % t.size; nt[i] = t[k]; nv[i] = v[k] }
        t = nt; v = nv; head = size % n
    }

    fun add(time: Double, x: Double) {
        if (size == t.size && t.size < cap) grow()
        t[head] = time; v[head] = x
        head = (head + 1) % t.size
        if (size < t.size) size++
    }

    fun clear() { size = 0; head = 0 }

    fun oldestT(): Double = t[(head - size + 2 * t.size) % t.size]

    /** Drops the oldest sample and gives its value. */
    fun removeOldest(): Double {
        val k = (head - size + 2 * t.size) % t.size
        size--
        return v[k]
    }

    /** The samples of the last [seconds] (all with null), oldest first. */
    fun last(seconds: Double?): Pair<DoubleArray, DoubleArray> {
        if (size == 0) return DoubleArray(0) to DoubleArray(0)
        val c = t.size
        val newest = t[(head - 1 + c) % c]
        var n = size
        if (seconds != null) {
            n = 0
            while (n < size && newest - t[(head - 1 - n + 2 * c) % c] <= seconds) n++
        }
        val tt = DoubleArray(n); val vv = DoubleArray(n)
        for (i in 0 until n) { val k = (head - n + i + 2 * c) % c; tt[i] = t[k]; vv[i] = v[k] }
        return tt to vv
    }
}

/** A block that keeps its input's newest samples and works on them now and then (a frequency, a spectrum, a fit). */
abstract class BufferedStep(id: String, clock: String, private val f: Formula, cap: Int) : Step(id, clock) {
    protected val buf = SampleBuffer(cap)
    private var cachedAt = -1L
    private var added = 0L
    private var lastCompute = Double.NEGATIVE_INFINITY
    private var lastT = 0.0

    override fun begin(t: Double) { buf.clear(); added = 0; cachedAt = -1 }

    override fun tick(t: Double) {
        val x = f.eval()
        if (x.isNaN()) return
        buf.add(t, x); added++
        lastT = t
    }

    /** The input's rate from the newest samples (0 before there are some). */
    protected fun rateGuess(): Double = Signal.rate(buf.last(0.2).first).takeIf { !it.isNaN() } ?: 0.0

    /** Works on the buffer again only when samples came and at most every [minEvery] s (formulas may ask per sample). */
    protected fun <T> cached(minEvery: Double, compute: () -> T, store: (T) -> Unit) {
        if (cachedAt == added) return
        if (cachedAt >= 0 && lastT - lastCompute < minEvery) return
        cachedAt = added
        lastCompute = lastT
        store(compute())
    }
}

/**
 * The main frequency of its input (a pendulum, a spring, a vibration, a tone): the strongest
 * repetition of the newest window_s (autocorrelation, refined between samples), within min_hz..max_hz.
 */
class FrequencyStep(
    id: String, clock: String, f: Formula,
    private val minHz: Double?, private val maxHz: Double?, private val window: Double?,
) : BufferedStep(id, clock, f, 1 shl 17) {
    private var res = Signal.Periodicity(Double.NaN, Double.NaN, Double.NaN)

    private fun get(): Signal.Periodicity {
        cached(0.25, {
            // default: the last 10 s, of sound the last 0.5 s (an autocorrelation of a few seconds of sound is slow)
            val (tt, vv) = buf.last(window ?: if (rateGuess() > 2000) 0.5 else 10.0)
            Signal.periodicity(tt, vv, minHz, maxHz)
        }) { res = it }
        return res
    }

    private val outs: Map<String, () -> Double> = mapOf(
        "hz" to { get().hz }, "period_s" to { 1 / get().hz },
        "rpm" to { get().hz * 60 }, "amplitude" to { get().amplitude }, "clarity" to { get().clarity },
    )

    override fun value() = outs.getValue("hz")()
    override fun output(name: String) = outs[name]
    override fun outputNames() = outs.keys.toList()
    override fun report(): JsonElement = buildJsonObject { for ((k, g) in outs) put(k, MeasureEngine.num(g())) }
}

/** The spectrum of its input's newest window_s: the strongest peaks (frequency and amplitude) and the curve. */
class SpectrumStep(
    id: String, clock: String, f: Formula,
    private val minHz: Double?, private val maxHz: Double?, private val window: Double?, private val peaks: Int,
) : BufferedStep(id, clock, f, 1 shl 17) {
    private var res = Signal.Spectrum(DoubleArray(0), DoubleArray(0))

    private fun get(): Signal.Spectrum {
        cached(0.5, { val (tt, vv) = buf.last(window ?: if (rateGuess() > 2000) 2.0 else 30.0); Signal.spectrum(tt, vv) }) { res = it }
        return res
    }

    private fun top() = get().peaks(peaks, minHz ?: 0.0, maxHz ?: Double.MAX_VALUE)

    override fun value() = top().firstOrNull()?.first ?: Double.NaN
    override fun output(name: String): (() -> Double)? = when (name) {
        "peak_hz" -> ({ value() })
        "peak_amplitude" -> ({ top().firstOrNull()?.second ?: Double.NaN })
        else -> null
    }
    override fun outputNames() = listOf("peak_hz", "peak_amplitude")
    override fun report(): JsonElement = buildJsonObject {
        val p = top()
        put("peak_hz", MeasureEngine.num(p.firstOrNull()?.first ?: Double.NaN))
        putJsonArray("peaks") { for ((hz, a) in p) add(buildJsonObject { put("hz", MeasureEngine.num(hz)); put("amplitude", MeasureEngine.num(a)) }) }
        val s = get()
        if (s.hz.isNotEmpty()) {
            put("resolution_hz", MeasureEngine.num(s.hz.getOrElse(1) { 0.0 }))
            // the curve, thinned to about 200 points by the largest amplitude in each bucket
            val lo = minHz ?: 0.0; val hi = maxHz ?: Double.MAX_VALUE
            val idx = s.hz.indices.filter { s.hz[it] in lo..hi }
            val step = max(1, (idx.size + 199) / 200)
            putJsonArray("curve_hz") { for (c in idx.chunked(step)) add(MeasureEngine.num(s.hz[c.maxByOrNull { s.amp[it] }!!])) }
            putJsonArray("curve_amplitude") { for (c in idx.chunked(step)) add(MeasureEngine.num(c.maxOf { s.amp[it] })) }
        }
    }
}

/** A straight line through its input over time (the newest window_s): the change per second (an elevator's speed from its height). */
class SlopeStep(id: String, clock: String, f: Formula, private val window: Double?) : BufferedStep(id, clock, f, 1 shl 16) {
    private var res = doubleArrayOf(Double.NaN, Double.NaN, Double.NaN)

    private fun get(): DoubleArray {
        cached(0.1, { val (tt, vv) = buf.last(window); Signal.line(tt, vv) }) { res = it }
        return res
    }

    override fun value() = get()[0]
    override fun output(name: String): (() -> Double)? = when (name) {
        "per_s" -> ({ get()[0] }); "at_start" -> ({ get()[1] }); "r2" -> ({ get()[2] }); else -> null
    }
    override fun outputNames() = listOf("per_s", "at_start", "r2")
    override fun report(): JsonElement = buildJsonObject { put("per_s", MeasureEngine.num(get()[0])); put("at_start", MeasureEngine.num(get()[1])); put("r2", MeasureEngine.num(get()[2])) }
}

/** Signal math of the blocks, on samples with their times (evenly spaced as far as the inputs deliver them). */
object Signal {
    class Periodicity(val hz: Double, val amplitude: Double, val clarity: Double)

    class Spectrum(val hz: DoubleArray, val amp: DoubleArray) {
        /** The strongest local maxima within lo..hi, strongest first. */
        fun peaks(n: Int, lo: Double, hi: Double): List<Pair<Double, Double>> {
            val out = mutableListOf<Pair<Double, Double>>()
            for (i in 1 until hz.size - 1) {
                if (hz[i] < lo || hz[i] > hi) continue
                if (amp[i] >= amp[i - 1] && amp[i] > amp[i + 1]) {
                    // between bins: a parabola through the peak and its neighbours
                    val a = amp[i - 1]; val b = amp[i]; val c = amp[i + 1]
                    val d = a - 2 * b + c
                    val off = if (d == 0.0) 0.0 else (0.5 * (a - c) / d).coerceIn(-0.5, 0.5)
                    out += (hz[i] + off * (hz[1] - hz[0])) to (b - 0.25 * (a - c) * off)
                }
            }
            return out.sortedByDescending { it.second }.take(n)
        }
    }

    /** The mean sample rate of [t] (samples per second). */
    fun rate(t: DoubleArray): Double = if (t.size < 2 || t.last() <= t.first()) Double.NaN else (t.size - 1) / (t.last() - t.first())

    /**
     * The strongest repetition: the first high peak of the autocorrelation (after it first falls
     * below zero), within the lags min_hz..max_hz allow; clarity is its height (1: a perfect repeat).
     */
    fun periodicity(t: DoubleArray, v: DoubleArray, minHz: Double?, maxHz: Double?): Periodicity {
        val n = v.size
        val rate = rate(t)
        if (n < 8 || rate.isNaN()) return Periodicity(Double.NaN, Double.NaN, Double.NaN)
        val mean = v.average()
        val x = DoubleArray(n) { v[it] - mean }
        val r = autocorrelation(x)
        if (r[0] <= 0) return Periodicity(Double.NaN, 0.0, 0.0)
        val minLag = max(2, ((maxHz?.let { rate / it }) ?: 2.0).toInt())
        val maxLag = min(n * 2 / 3, ((minHz?.let { rate / it }) ?: (n * 2 / 3).toDouble()).toInt())
        if (minLag >= maxLag) return Periodicity(Double.NaN, Double.NaN, Double.NaN)
        // past the central peak: from where the correlation first goes below zero
        var k = 1
        while (k < maxLag && r[k] > 0) k++
        var best = -1
        var bestV = 0.0
        // the highest peak, but an earlier one at least 90 % as high wins (not a multiple of the period)
        var maxV = 0.0
        for (i in max(k, minLag)..maxLag) if (r[i] / r[0] > maxV && r[i] >= r[i - 1] && r[i] >= r.getOrElse(i + 1) { 0.0 }) maxV = r[i] / r[0]
        for (i in max(k, minLag)..maxLag) {
            val c = r[i] / r[0]
            if (c >= 0.9 * maxV && c > 0 && r[i] >= r[i - 1] && r[i] >= r.getOrElse(i + 1) { 0.0 }) { best = i; bestV = c; break }
        }
        val amp = (v.maxOrNull()!! - v.minOrNull()!!) / 2
        if (best < 0) return Periodicity(Double.NaN, amp, 0.0)
        val a = r[best - 1]; val b = r[best]; val c = r.getOrElse(best + 1) { b }
        val d = a - 2 * b + c
        val lag = best + if (d == 0.0) 0.0 else (0.5 * (a - c) / d).coerceIn(-0.5, 0.5)
        return Periodicity(rate / lag, amp, bestV.coerceAtMost(1.0))
    }

    /** Unbiased autocorrelation (each lag divided by its overlap) through the FFT. */
    fun autocorrelation(x: DoubleArray): DoubleArray {
        val n = x.size
        var size = 1
        while (size < 2 * n) size = size shl 1
        val re = DoubleArray(size); val im = DoubleArray(size)
        x.copyInto(re)
        io.github.angeeinstein.benchlink.core.Spectrum.fft(re, im)
        for (i in 0 until size) { re[i] = re[i] * re[i] + im[i] * im[i]; im[i] = 0.0 }
        // the inverse through the forward transform of the conjugate
        io.github.angeeinstein.benchlink.core.Spectrum.fft(re, im)
        return DoubleArray(n) { re[it] / size / (n - it) }
    }

    /** Amplitude spectrum (in the input's unit) by Welch's method: Hann windows, half overlapping, averaged. */
    fun spectrum(t: DoubleArray, v: DoubleArray): Spectrum {
        val n = v.size
        val rate = rate(t)
        if (n < 16 || rate.isNaN()) return Spectrum(DoubleArray(0), DoubleArray(0))
        var size = 16
        while (size * 2 <= min(n, 16384)) size *= 2
        val win = DoubleArray(size) { 0.5 - 0.5 * kotlin.math.cos(2 * Math.PI * it / (size - 1)) }
        val wsum = win.sum()
        val acc = DoubleArray(size / 2 + 1)
        var segs = 0
        var from = 0
        val mean = v.average()
        while (from + size <= n) {
            val re = DoubleArray(size) { (v[from + it] - mean) * win[it] }
            val im = DoubleArray(size)
            io.github.angeeinstein.benchlink.core.Spectrum.fft(re, im)
            for (k in acc.indices) acc[k] += sqrt(re[k] * re[k] + im[k] * im[k])
            segs++
            from += size / 2
        }
        val hz = DoubleArray(acc.size) { it * rate / size }
        val amp = DoubleArray(acc.size) { acc[it] / segs * 2 / wsum }
        return Spectrum(hz, amp)
    }

    /** Least squares line: slope, value at the first time, r². */
    fun line(t: DoubleArray, v: DoubleArray): DoubleArray {
        val n = v.size
        if (n < 2) return doubleArrayOf(Double.NaN, Double.NaN, Double.NaN)
        val t0 = t[0]
        val mt = t.sumOf { it - t0 } / n
        val mv = v.average()
        var sxy = 0.0; var sxx = 0.0; var syy = 0.0
        for (i in 0 until n) { val dx = t[i] - t0 - mt; val dy = v[i] - mv; sxy += dx * dy; sxx += dx * dx; syy += dy * dy }
        if (sxx == 0.0) return doubleArrayOf(Double.NaN, mv, Double.NaN)
        val slope = sxy / sxx
        val r2 = if (syy == 0.0) 1.0 else sxy * sxy / (sxx * syy)
        return doubleArrayOf(slope, mv - slope * mt, r2)
    }
}
