package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.sin
import kotlin.math.sqrt

/** What a phone measures; the source delivers raw readings, the driver does the math. */
enum class SensorKind { ACCEL, GYRO, MAGNETIC, LIGHT, PRESSURE }

/**
 * The phone's sensors for the sensors driver: the app's Android sensors, or a simulated one.
 * Readings arrive on the source's own thread through the sink given to [start].
 */
interface SensorSource {
    /** "android" or "sim" (get_info shows it). */
    val backend: String
    val model: String? get() = null
    /** The sensors this device has. */
    fun available(): Set<SensorKind>
    /** The fastest rate a recording or a measurement can ask for (the phone's motion sensors). */
    val maxRateHz: Double get() = SensorsDriver.MAX_RATE_HZ
    /** What each sensor can do (get_hardware), or null. */
    fun hardware(): JsonObject? = null
    /** Delivers readings of every available sensor at about [rateHz] until [stop] (calling it again changes the rate). */
    fun start(rateHz: Double, sink: (kind: SensorKind, tNanos: Long, values: FloatArray) -> Unit)

    /** The same; [busy]: for a recording, a session or a measurement, so slow sensors (air pressure) too as fast as useful. */
    fun start(rateHz: Double, busy: Boolean, sink: (kind: SensorKind, tNanos: Long, values: FloatArray) -> Unit) = start(rateHz, sink)
    fun stop()
    /** Battery charge (%) and temperature (°C), each null where unknown. */
    fun battery(): Pair<Double?, Double?> = null to null
    /** Whether [location] can work at all (the configuration allows it and the device has it). */
    val hasLocation: Boolean get() = false
    /**
     * Every position fix from now on (as [location]'s) until the handle is closed, each with its age in
     * nanoseconds; or an exception saying why there are none.
     */
    fun trackLocation(sink: (ageNanos: Long, fix: JsonObject) -> Unit): AutoCloseable = throw UnsupportedOperationException("no location on this device")
    /** One position fix (lat, lon, accuracy_m, ...), or an exception saying why there is none. */
    suspend fun location(timeoutMs: Long): JsonObject = throw UnsupportedOperationException("no location on this device")
}

/**
 * A phone's motion and environment sensors (driver = "sensors"), for example as an inclinometer while
 * installing something, or to record how a motor-driven part moves while Claude drives it:
 *
 *     [[device]]
 *     id = "phone-level"
 *     driver = "sensors"
 *     key = "..."
 *     [device.options]
 *     location = false   # true: get_location (GPS) is offered; asks for explicit permission like a camera
 *
 * Telemetry (about once a second): tilt (pitch, roll and the angle from level, relative to the zero
 * set with `zero`), compass heading, vibration (RMS of the acceleration without gravity), rotation
 * rate, light, air pressure and the phone's battery. Actions: get_orientation, zero / clear_zero,
 * record (up to 20 s at once) or record_start / record_stop (up to 120 s) at up to 200 samples/s (more where the phone's sensors are faster),
 * set_watch (an event when a value leaves a range) and, opt-in, get_location.
 */
class SensorsDriver(deviceId: String, config: DeviceConfig, private val source: SensorSource) : Driver(deviceId, config) {
    override val vendor = "benchlink"
    override val model: String = config.str("model") ?: source.model ?: if (source.backend == "sim") "Simulated sensors" else "Phone sensors"
    override val kind = "sensors"
    override val category: String get() = "sensors"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() } ?: DESCRIPTION
    override val traits = listOf("telemetry/1")
    override val outputs: Boolean get() = false

    /** The sensor groups to share (`sensors` option: motion, compass, light, pressure, battery); null: all. */
    private val wanted: Set<String>? = (options["sensors"] as? JsonArray)?.map { e ->
        (e as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it in GROUPS }
            ?: throw ConfigException("device '$deviceId': sensors must list some of ${GROUPS.joinToString(", ")}")
    }?.toSet()
    private fun want(group: String) = wanted == null || group in wanted
    private val avail = source.available()
    /** What is shared: tilt and vibration, rotation, heading, light, pressure, battery. */
    private val motionOn = SensorKind.ACCEL in avail && want("motion")
    private val gyroOn = SensorKind.GYRO in avail && want("motion")
    private val compassOn = SensorKind.ACCEL in avail && SensorKind.MAGNETIC in avail && want("compass")
    private val lightOn = SensorKind.LIGHT in avail && want("light")
    private val pressureOn = SensorKind.PRESSURE in avail && want("pressure")
    private val batteryOn = want("battery")

    /** The fastest rate this phone's motion sensors give. */
    val maxRateHz: Double = source.maxRateHz

    /** Whether the position is shared and this phone has one. */
    val canLocate: Boolean get() = source.hasLocation

    /** Every position fix (a session recording), see [SensorSource.trackLocation]. */
    fun trackLocation(sink: (Long, JsonObject) -> Unit): AutoCloseable = source.trackLocation(sink)

    override suspend fun hardware(): JsonObject? = source.hardware()

    /** The battery's temperature in °C, where the phone tells it (for a measurement's report). */
    fun batteryTemp(): Double? = source.battery().second
    private val lock = Any()

    // newest readings and what is computed from them (guarded by lock)
    private var gravity: FloatArray? = null          // low-pass of the acceleration (m/s²)
    private var accel: FloatArray? = null
    private var mag: FloatArray? = null
    private var gyroDps = Double.NaN
    private var light = Double.NaN
    private var pressure = Double.NaN
    private var lastAccelT = 0L
    private val vib = ArrayDeque<Pair<Long, Double>>() // (t, |a - g|²) over the last second
    private var zero: FloatArray? = null              // the gravity direction set as level (zero)

    // a recording (guarded by lock)
    /** startT: the first reading's time (the source's own clock, e.g. Android's time since boot). */
    private class Rec(val rateHz: Double, val maxS: Double, var startT: Long = 0L) {
        val rows = ArrayList<DoubleArray>()
        /** When the next sample is due: one every 1/rate s on a fixed schedule, so the source's jitter loses none. */
        var nextT = 0L
        var full = false
    }
    private var rec: Rec? = null
    // the source runs at a recording's rate (until record_stop, or the recording is full)
    private var fastRate = false

    /** Readers of the raw readings (the measurement engine), each with the rate it wants. */
    private class Tap(val rateHz: Double, val fn: (SensorKind, Long, FloatArray) -> Unit)
    private val taps = java.util.concurrent.CopyOnWriteArrayList<Tap>()

    /** The sensors shared (the app's switches) that this phone has. */
    val sharedKinds: Set<SensorKind> = buildSet {
        if (motionOn) add(SensorKind.ACCEL)
        if (gyroOn) add(SensorKind.GYRO)
        if (SensorKind.MAGNETIC in avail && want("compass")) add(SensorKind.MAGNETIC)
        if (lightOn) add(SensorKind.LIGHT)
        if (pressureOn) add(SensorKind.PRESSURE)
    }

    /**
     * Every reading of the shared sensors, also to [fn] (on the source's thread), with the source at
     * [rateHz] or faster until the returned handle is closed.
     */
    fun tap(rateHz: Double, fn: (SensorKind, Long, FloatArray) -> Unit): AutoCloseable {
        val t = Tap(rateHz.coerceIn(1.0, maxRateHz), fn)
        taps += t
        applyRate()
        return AutoCloseable { if (taps.remove(t)) applyRate() }
    }

    /** The rate the source runs at: the idle one, or faster for a recording or a tap. */
    private fun applyRate() {
        // closed: a tap that closes later (a measurement ending) must not start the sensors again
        if (closed) return
        val recRate = synchronized(lock) { if (fastRate) rec?.rateHz else null } ?: 0.0
        source.start(maxOf(IDLE_RATE_HZ, recRate, taps.maxOfOrNull { it.rateHz } ?: 0.0), recRate > 0 || taps.isNotEmpty(), ::onReading)
    }

    // watches: channel -> (min, max, currently out?)
    private class Watch(val min: Double?, val max: Double?) { var out = false }
    private val watches = java.util.concurrent.ConcurrentHashMap<String, Watch>()
    private val watchLock = Any()
    private var lastWatchCheck = 0L

    override val telemetryChannels: List<JsonObject> = buildList {
        fun ch(name: String, unit: String, label: String) = add(buildJsonObject { put("name", name); put("unit", unit); put("label", label) })
        if (motionOn) {
            ch("tilt.pitch", "°", "Pitch"); ch("tilt.roll", "°", "Roll"); ch("tilt.angle", "°", "Tilt")
            ch("vibration", "m/s²", "Vibration")
        }
        if (compassOn) ch("heading", "°", "Heading")
        if (gyroOn) ch("rotation", "°/s", "Rotation")
        if (lightOn) ch("light", "lx", "Light")
        if (pressureOn) ch("pressure", "hPa", "Air pressure")
        if (batteryOn) { ch("battery.level", "%", "Battery"); ch("battery.temp", "°C", "Battery temp.") }
    }

    init {
        if (SensorKind.ACCEL !in avail) Log.w(tag, "this device has no accelerometer: no tilt, vibration or recording")
        action(ActionSpec("get_info", "The sensors of this device and the zero (level reference), if one is set.", ui = group())) {
            buildJsonObject {
                put("backend", source.backend)
                putJsonArray("sensors") { avail.sortedBy { it.ordinal }.forEach { add(it.name.lowercase()) } }
                putJsonArray("shared") { GROUPS.filter { g -> when (g) { "motion" -> motionOn || gyroOn; "compass" -> compassOn; "light" -> lightOn; "pressure" -> pressureOn; else -> batteryOn } }.forEach { add(it) } }
                put("zero_set", synchronized(lock) { zero != null })
                put("location", source.hasLocation)
                put("max_rate_hz", maxRateHz)
            }
        }
        if (motionOn) {
            action(ActionSpec(
                "get_orientation",
                "Current tilt (pitch: top edge up +, roll: right edge down +, tilt: angle from level, all in degrees " +
                    "and relative to the zero if one is set), compass heading, vibration and the other sensors' newest values.",
                ui = group(),
            )) { current() ?: throw ActionException("no readings from the sensors yet") }
            action(ActionSpec(
                "zero",
                "Take the current position as level (0°): pitch, roll and tilt are then reported relative to it, e.g. " +
                    "to align something parallel to a reference surface. Lasts until clear_zero or the app restarts.",
                ui = group(),
            )) {
                val g = synchronized(lock) { gravity?.copyOf() } ?: throw ActionException("no readings from the accelerometer yet")
                synchronized(lock) { zero = g }
                buildJsonObject { put("zero", true); put("reference", angles(g, null)) }
            }
            action(ActionSpec("clear_zero", "Report the tilt relative to true level again.", ui = group())) {
                synchronized(lock) { zero = null }
                buildJsonObject { put("zero", false) }
            }
            val recProps = buildJsonObject {
                putJsonObject("rate_hz") { put("type", "number"); put("minimum", 1); put("maximum", maxRateHz); put("description", "samples per second (default 100)") }
                putJsonObject("max_points") { put("type", "integer"); put("minimum", 10); put("maximum", MAX_POINTS); put("description", "at most this many points in the answer (longer recordings are averaged down; default 2000)") }
            }
            action(ActionSpec(
                "record",
                "Record the motion for some seconds (at most ${MAX_RECORD_S.toInt()}) and return it: pitch, roll, tilt, " +
                    "acceleration without gravity and rotation rate over time, with min/max/mean. For longer ones, or " +
                    "while something else is done, use record_start and record_stop.",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("seconds") { put("type", "number"); put("minimum", 0.1); put("maximum", MAX_RECORD_S); put("description", "how long") }
                        for ((k, v) in recProps) put(k, v)
                    }
                    putJsonArray("required") { add("seconds") }
                    put("additionalProperties", false)
                },
                ui = group(),
            )) { a ->
                val s = a.num("seconds") ?: throw ActionException("seconds is required")
                val r = startRecording(a.num("rate_hz") ?: DEFAULT_RATE_HZ, s)
                try {
                    delay((s * 1000).toLong() + 50)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // the request timed out or the connection went: no recording left behind, the normal rate again
                    discardRecording(r)
                    throw e
                }
                stopRecording(a.num("max_points")?.toInt() ?: DEFAULT_POINTS, fixedLength = true)
            }
            action(ActionSpec(
                "record_start",
                "Start recording the motion (at most ${MAX_LONG_RECORD_S.toInt()} s; it stops by itself then); record_stop " +
                    "returns it. For example: record_start, then move the part with another device's action, then record_stop.",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("rate_hz") { put("type", "number"); put("minimum", 1); put("maximum", maxRateHz); put("description", "samples per second (default 100)") }
                        putJsonObject("max_s") { put("type", "number"); put("minimum", 1); put("maximum", MAX_LONG_RECORD_S); put("description", "stop after this many seconds (default ${MAX_LONG_RECORD_S.toInt()})") }
                    }
                    put("additionalProperties", false)
                },
                ui = group(),
            )) { a ->
                startRecording(a.num("rate_hz") ?: DEFAULT_RATE_HZ, a.num("max_s") ?: MAX_LONG_RECORD_S)
                buildJsonObject { put("recording", true) }
            }
            action(ActionSpec(
                "record_stop",
                "Stop the recording started with record_start and return it (as record does).",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") { put("max_points", recProps["max_points"]!!) }
                    put("additionalProperties", false)
                },
                ui = group(),
            )) { a -> stopRecording(a.num("max_points")?.toInt() ?: DEFAULT_POINTS) }
        }
        val names = telemetryChannels.map { it.str("name")!! }
        action(ActionSpec(
            "set_watch",
            "Report an event (warning) when a value leaves a range, and another when it is back; e.g. tilt.angle " +
                "above 2°, or vibration above 0.5 m/s². Without min and max the watch is removed.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("channel") { put("type", "string"); put("enum", JsonArray(names.map { JsonPrimitive(it) })) }
                    putJsonObject("min") { put("type", "number") }
                    putJsonObject("max") { put("type", "number") }
                }
                putJsonArray("required") { add("channel") }
                put("additionalProperties", false)
            },
            ui = group(),
        )) { a ->
            val ch = a.strOrNull("channel") ?: throw ActionException("channel is required")
            if (ch !in names) throw ActionException("unknown channel '$ch' (channels: ${names.joinToString(", ")})")
            val min = a.num("min"); val max = a.num("max")
            if (min != null && max != null && min > max) throw ActionException("min must not be above max")
            synchronized(watchLock) {
                val prev = if (min == null && max == null) watches.remove(ch) else watches.put(ch, Watch(min, max))
                if (prev?.out == true) {
                    if (min == null && max == null) {
                        // the warning of a watch that is gone would otherwise stay on the dashboard
                        emitEvent("in_range:$ch", buildJsonObject {
                            put("channel", ch); put("message", "the watch on $ch was removed")
                        }, clears = listOf("out_of_range:$ch"))
                    } else {
                        // new bounds: the next check reports the recovery if the value is inside them now
                        watches[ch]?.out = true
                    }
                }
            }
            if (min != null || max != null) checkWatches()
            buildJsonObject {
                putJsonObject("watches") { for ((k, w) in watches) putJsonObject(k) { put("min", w.min); put("max", w.max) } }
            }
        }
        if (source.hasLocation) {
            action(ActionSpec(
                "get_location",
                "The phone's position (GPS or network): latitude, longitude, accuracy in metres, altitude where known.",
                access = "explicit",
                accessMin = "normal",
                ui = group(),
                category = "location",
            )) {
                try {
                    source.location(LOCATION_TIMEOUT_MS)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw ActionException("no position: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
        action(ActionSpec("emergency_stop", "Nothing to switch off on sensors; stops a recording.", mutating = true)) {
            val r = synchronized(lock) { rec }
            if (r == null) return@action "nothing to switch off: the sensors only measure"
            discardRecording(r) // the idle rate again
            "the recording was stopped; nothing else to switch off: the sensors only measure"
        }
    }

    private fun group() = buildJsonObject { put("group", "Sensors") }

    override suspend fun start() {
        applyRate()
    }

    @Volatile private var closed = false

    override suspend fun close() {
        closed = true
        source.stop()
    }

    /** One reading from the source's thread. */
    fun onReading(kind: SensorKind, t: Long, v: FloatArray) {
        if (taps.isNotEmpty() && kind in sharedKinds) for (tp in taps) tp.fn(kind, t, v)
        var watch = false
        synchronized(lock) {
            when (kind) {
                SensorKind.ACCEL -> {
                    accel = v.copyOf(3)
                    val g = gravity
                    // low-pass with about 0.2 s time constant, whatever the rate
                    val dt = if (lastAccelT == 0L) 0.0 else (t - lastAccelT) / 1e9
                    lastAccelT = t
                    val k = if (g == null) 1.0 else (dt / (0.2 + dt)).coerceIn(0.0, 1.0)
                    gravity = if (g == null) v.copyOf(3) else FloatArray(3) { i -> (g[i] + k * (v[i] - g[i])).toFloat() }
                    val gg = gravity!!
                    val d2 = (0..2).sumOf { i -> ((v[i] - gg[i]) * (v[i] - gg[i])).toDouble() }
                    vib.addLast(t to d2)
                    while (vib.isNotEmpty() && t - vib.first().first > 1_000_000_000L) vib.removeFirst()
                    record(t, v, gg)
                }
                SensorKind.GYRO -> gyroDps = Math.toDegrees(sqrt((v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).toDouble()))
                SensorKind.MAGNETIC -> mag = v.copyOf(3)
                SensorKind.LIGHT -> light = v[0].toDouble()
                SensorKind.PRESSURE -> pressure = v[0].toDouble()
            }
            // watches on any sensor's channels, at most every 0.1 s (also on a phone without an accelerometer)
            if (t - lastWatchCheck > 100_000_000L) { lastWatchCheck = t; watch = watches.isNotEmpty() }
        }
        if (watch) checkWatches()
    }

    private fun record(t: Long, a: FloatArray, g: FloatArray) {
        val r = rec ?: return
        if (r.full) return
        if (r.startT == 0L) r.startT = t
        // on schedule: a reading up to a tenth of a period early counts; one that falls a whole period
        // behind (the source paused) starts the schedule again instead of catching up with a burst
        val p = (1e9 / r.rateHz).toLong()
        if (r.nextT != 0L && t < r.nextT - p / 10) return
        r.nextT = if (r.nextT == 0L || t - r.nextT > p) t + p else r.nextT + p
        val s = (t - r.startT) / 1e9
        if (s > r.maxS) { r.full = true; return }
        val ang = tilt(g, zero)
        val dyn = sqrt((0..2).sumOf { i -> ((a[i] - g[i]) * (a[i] - g[i])).toDouble() })
        r.rows += doubleArrayOf(s, ang[0], ang[1], ang[2], dyn, if (gyroDps.isNaN()) Double.NaN else gyroDps)
    }

    private fun startRecording(rateHz: Double, maxS: Double): Rec {
        val rate = rateHz.coerceIn(1.0, maxRateHz)
        val r = synchronized(lock) {
            if (rec != null && !rec!!.full) throw ActionException("a recording is running already: record_stop first")
            Rec(rate, maxS.coerceIn(0.1, MAX_LONG_RECORD_S)).also { rec = it; fastRate = true }
        }
        applyRate()
        return r
    }

    /** A recording nobody will collect (its request was cancelled): dropped, the idle rate again. */
    private fun discardRecording(r: Rec) {
        synchronized(lock) { if (rec === r) rec = null; fastRate = false }
        applyRate()
    }

    /** fixedLength: record's own end (its seconds), not a record_start that ran into its max_s. */
    private fun stopRecording(maxPoints: Int, fixedLength: Boolean = false): JsonObject {
        val r = synchronized(lock) { rec.also { rec = null; fastRate = false } } ?: throw ActionException("no recording is running (record_start first)")
        applyRate()
        return recording(r.rows, r.rateHz, maxPoints.coerceIn(10, MAX_POINTS), r.full && !fixedLength)
    }

    /** Current values (relative to the zero), or null before the first reading. */
    private fun current(): JsonObject? {
        val vals = synchronized(lock) { values() } ?: return null
        return buildJsonObject {
            for ((k, v) in vals) put(k, v)
            put("zero_set", synchronized(lock) { zero != null })
        }
    }

    /** name -> value of every channel, or null before the first acceleration reading. Call with lock held. */
    private fun values(): Map<String, Double?>? {
        val out = LinkedHashMap<String, Double?>()
        val g = gravity
        if (motionOn || compassOn) {
            if (g == null) return null
            if (motionOn) {
                val (p, r, a) = tilt(g, zero).toList()
                out["tilt.pitch"] = round(p, 2); out["tilt.roll"] = round(r, 2); out["tilt.angle"] = round(a, 2)
                out["vibration"] = round(if (vib.isEmpty()) 0.0 else sqrt(vib.sumOf { it.second } / vib.size), 3)
            }
            if (compassOn) out["heading"] = mag?.let { round(heading(g, it), 1) }
        }
        if (gyroOn) out["rotation"] = gyroDps.takeIf { !it.isNaN() }?.let { round(it, 2) }
        if (lightOn) out["light"] = light.takeIf { !it.isNaN() }?.let { round(it, 1) }
        if (pressureOn) out["pressure"] = pressure.takeIf { !it.isNaN() }?.let { round(it, 2) }
        if (batteryOn) {
            val (level, temp) = source.battery()
            out["battery.level"] = level; out["battery.temp"] = temp
        }
        // a heading with the field along gravity (NaN), or any other non-finite value: no value, not an invalid number
        for (k in out.keys.toList()) if (out[k]?.isFinite() == false) out[k] = null
        return out
    }

    override suspend fun readTelemetry(): JsonObject? {
        // a recording that is full (max_s reached) waits for record_stop at the idle rate
        if (synchronized(lock) { (fastRate && rec?.full == true).also { if (it) fastRate = false } }) applyRate()
        // watches on channels no sensor callback drives (the battery) are checked here too
        if (watches.isNotEmpty()) checkWatches()
        val vals = synchronized(lock) { values() } ?: return null
        return buildJsonObject { for ((k, v) in vals) put(k, v) }
    }

    // from the sensor thread and the telemetry loop: one at a time, so a change is reported once
    private fun checkWatches() = synchronized(watchLock) {
        val vals = synchronized(lock) { values() } ?: return
        for ((ch, w) in watches) {
            val v = vals[ch] ?: continue
            val out = (w.min != null && v < w.min) || (w.max != null && v > w.max)
            if (out == w.out) continue
            w.out = out
            val range = listOfNotNull(w.min?.let { "min $it" }, w.max?.let { "max $it" }).joinToString(", ")
            val data = buildJsonObject {
                put("channel", ch); put("value", v); put("min", w.min); put("max", w.max)
                put("message", if (out) "$ch is $v, outside $range" else "$ch is back in range ($v)")
            }
            // one name per channel: a channel back in range clears only its own warning
            if (out) emitEvent("out_of_range:$ch", data, level = "warning") else emitEvent("in_range:$ch", data, clears = listOf("out_of_range:$ch"))
        }
    }

    companion object {
        /** Sensor groups for the `sensors` option (the app's switches). */
        val GROUPS = listOf("motion", "compass", "light", "pressure", "battery")

        const val DESCRIPTION = "A phone's motion and environment sensors: tilt (as a spirit level, with a zero you set), " +
            "compass heading, vibration, rotation, light, air pressure; recordings of a movement over time."
        const val IDLE_RATE_HZ = 25.0
        /** Air pressure while something records or measures (otherwise 5 a second). */
        const val PRESSURE_HZ = 25.0
        const val DEFAULT_RATE_HZ = 100.0
        /** Only where a source does not tell its own [SensorSource.maxRateHz]. */
        const val MAX_RATE_HZ = 200.0
        const val MAX_RECORD_S = 20.0
        const val MAX_LONG_RECORD_S = 120.0
        const val DEFAULT_POINTS = 2000
        const val MAX_POINTS = 10000
        const val LOCATION_TIMEOUT_MS = 20_000L

        private fun round(v: Double, digits: Int): Double {
            if (v.isNaN() || v.isInfinite()) return v
            val f = Math.pow(10.0, digits.toDouble())
            return Math.round(v * f) / f
        }

        /**
         * Pitch (top edge up +), roll (right edge down +) and the angle from level, in degrees, of a phone
         * whose gravity reading is [g]; relative to [zero] (another gravity reading) if given.
         */
        fun tilt(g: FloatArray, zero: FloatArray?): DoubleArray {
            fun pr(v: FloatArray): Pair<Double, Double> {
                val x = v[0].toDouble(); val y = v[1].toDouble(); val z = v[2].toDouble()
                return Math.toDegrees(atan2(y, sqrt(x * x + z * z))) to Math.toDegrees(atan2(-x, sqrt(y * y + z * z)))
            }
            val (p, r) = pr(g)
            val ref = zero ?: floatArrayOf(0f, 0f, 1f)
            val (p0, r0) = if (zero == null) 0.0 to 0.0 else pr(zero)
            return doubleArrayOf(p - p0, r - r0, angleBetween(g, ref))
        }

        fun angles(g: FloatArray, zero: FloatArray?): JsonObject {
            val t = tilt(g, zero)
            return buildJsonObject { put("pitch", round(t[0], 2)); put("roll", round(t[1], 2)); put("tilt", round(t[2], 2)) }
        }

        fun angleBetween(a: FloatArray, b: FloatArray): Double {
            val dot = (0..2).sumOf { (a[it] * b[it]).toDouble() }
            val na = sqrt((0..2).sumOf { (a[it] * a[it]).toDouble() })
            val nb = sqrt((0..2).sumOf { (b[it] * b[it]).toDouble() })
            if (na == 0.0 || nb == 0.0) return Double.NaN
            return Math.toDegrees(acos((dot / (na * nb)).coerceIn(-1.0, 1.0)))
        }

        /** Compass heading (0 = north, 90 = east) of the phone's top edge, tilt-compensated (as Android's getOrientation). */
        fun heading(g: FloatArray, m: FloatArray): Double {
            val ax = g[0].toDouble(); val ay = g[1].toDouble(); val az = g[2].toDouble()
            val ex = m[0].toDouble(); val ey = m[1].toDouble(); val ez = m[2].toDouble()
            var hx = ey * az - ez * ay; var hy = ez * ax - ex * az; var hz = ex * ay - ey * ax
            val nh = sqrt(hx * hx + hy * hy + hz * hz)
            if (nh < 0.1) return Double.NaN // in free fall, or next to a strong magnet
            hx /= nh; hy /= nh; hz /= nh
            val na = sqrt(ax * ax + ay * ay + az * az)
            val nx = ax / na; val ny = ay / na; val nz = az / na
            val my = nz * hx - nx * hz
            return (Math.toDegrees(atan2(hy, my)) + 360.0) % 360.0
        }

        /** A recording as the answer: time and channels, averaged down to [maxPoints], with min/max/mean. */
        fun recording(rows: List<DoubleArray>, rateHz: Double, maxPoints: Int, cutShort: Boolean): JsonObject {
            val names = listOf("pitch", "roll", "tilt", "acceleration", "rotation")
            val units = listOf("°", "°", "°", "m/s²", "°/s")
            val step = maxOf(1, (rows.size + maxPoints - 1) / maxPoints)
            val out = rows.chunked(step).map { c -> DoubleArray(6) { i -> c.map { it[i] }.filter { !it.isNaN() }.average() } }
            return buildJsonObject {
                put("samples", rows.size)
                put("rate_hz", rateHz)
                // what the phone delivered: below rate_hz when its sensor cannot go as fast
                put("rate_hz_actual", if (rows.size < 2 || rows.last()[0] <= 0.0) JsonNull else JsonPrimitive(round((rows.size - 1) / rows.last()[0], 1)))
                put("duration_s", if (rows.isEmpty()) 0.0 else round(rows.last()[0], 3))
                if (step > 1) put("averaged_over", step)
                if (cutShort) put("note", "the recording reached its maximum length and stopped")
                putJsonObject("units") { names.forEachIndexed { i, n -> put(n, units[i]) } }
                putJsonObject("summary") {
                    names.forEachIndexed { i, n ->
                        val v = rows.map { it[i + 1] }.filter { !it.isNaN() }
                        putJsonObject(n) {
                            if (v.isEmpty()) { put("min", JsonNull); put("max", JsonNull); put("mean", JsonNull) } else {
                                put("min", round(v.min(), 3)); put("max", round(v.max(), 3)); put("mean", round(v.average(), 3))
                            }
                        }
                    }
                }
                put("t_s", JsonArray(out.map { JsonPrimitive(round(it[0], 4)) }))
                putJsonObject("channels") { names.forEachIndexed { i, n -> put(n, JsonArray(out.map { num(it[i + 1]) })) } }
            }
        }

        private fun num(v: Double): JsonElement = if (v.isNaN()) JsonNull else JsonPrimitive(round(v, 3))
    }
}

/** Simulated sensors: a phone lying on a slowly rocking surface (tests, and the dashboard without a phone). */
class SimSensorSource : SensorSource {
    override val backend = "sim"
    @Volatile private var job: Thread? = null

    override fun available() = setOf(SensorKind.ACCEL, SensorKind.GYRO, SensorKind.MAGNETIC, SensorKind.LIGHT, SensorKind.PRESSURE)

    override fun start(rateHz: Double, sink: (SensorKind, Long, FloatArray) -> Unit) {
        stop()
        val period = (1000.0 / rateHz).toLong().coerceAtLeast(1)
        job = Thread {
            val t0 = System.nanoTime()
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val t = System.nanoTime()
                    val s = (t - t0) / 1e9
                    val p = Math.toRadians(2.0 * sin(s * 0.5))   // ±2° pitch
                    val r = Math.toRadians(1.0 * sin(s * 0.3))   // ±1° roll
                    val gx = (-9.81 * sin(r)).toFloat(); val gy = (9.81 * sin(p)).toFloat()
                    val gz = sqrt(abs(9.81 * 9.81 - gx * gx - gy * gy).toDouble()).toFloat()
                    sink(SensorKind.ACCEL, t, floatArrayOf(gx, gy, gz))
                    sink(SensorKind.GYRO, t, floatArrayOf(0.01f, 0f, 0f))
                    sink(SensorKind.MAGNETIC, t, floatArrayOf(0f, 22f, -40f))
                    sink(SensorKind.LIGHT, t, floatArrayOf(320f))
                    sink(SensorKind.PRESSURE, t, floatArrayOf(1013.2f))
                    Thread.sleep(period)
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; name = "sim-sensors"; start() }
    }

    override fun stop() {
        job?.interrupt()
        job = null
    }

    override fun battery() = 87.0 to 28.5
}
