package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Measurements on the phone (docs/MEASURE.md): the measurement engine ([MeasureEngine]) fed by the
 * phone's shared sensors, microphone and camera, and switching its flashlight. One measurement at a
 * time; `measure` waits for it, `measure_start` runs it in the background with `measure_status`
 * (what it found so far), `measure_result` and `measure_stop`. Presets ([MeasurePresets]) are
 * ready pipelines, and examples of what a pipeline can do.
 *
 * Only what the app's switches share is offered: a measurement of the microphone returns numbers
 * (levels, frequencies, times), never the sound; of the camera numbers about an area, never a picture.
 */
class MeasureDriver(
    deviceId: String,
    config: DeviceConfig,
    private val sensors: SensorsDriver?,
    private val mic: AudioSource?,
    private val micLock: MicrophoneLock,
    private val camera: CameraDriver?,
) : Driver(deviceId, config) {
    override val vendor = "benchlink"
    override val model = "Measurement engine"
    override val kind = "measure"
    override val category: String get() = "measure"
    override val traits = listOf("measure/1")
    /** A measurement switches something only where it may blink the flashlight; otherwise it only reads. */
    override val outputs: Boolean get() = camera?.lightOffered == true

    // a failure inside a run is caught there; this handler only keeps any other from ending the app
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        Log.e(tag, "measurement: ${e.message ?: e.javaClass.simpleName}")
    })
    private val runLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var current: Run? = null
    private var runs = 0

    /** clock -> its channels, as this phone shares them now. */
    val inputs: Map<String, List<String>> = buildMap {
        val k = sensors?.sharedKinds ?: emptySet()
        if (SensorKind.ACCEL in k) put("acc", listOf("acc.x", "acc.y", "acc.z", "lin.x", "lin.y", "lin.z"))
        if (SensorKind.GYRO in k) put("gyro", listOf("gyro.x", "gyro.y", "gyro.z"))
        if (SensorKind.MAGNETIC in k) put("mag", listOf("mag.x", "mag.y", "mag.z"))
        if (SensorKind.LIGHT in k) put("light", listOf("light"))
        if (SensorKind.PRESSURE in k) put("pressure", listOf("pressure"))
        if (mic != null) { put("mic", listOf("mic.level", "mic.peak", "mic.freq")); put("audio", listOf("audio")) }
        if (camera?.canStream == true) put("cam", listOf("cam.bright", "cam.motion", "cam.r", "cam.g", "cam.b"))
        if (camera?.lightOffered == true) put("flash", listOf("flash"))
    }

    init {
        val pipelineP = buildJsonObject {
            put("type", "object")
            put("description", "the measurement: steps, start, stop, duration_s, results, record, ... (docs/MEASURE.md; measure_presets shows examples). Not with preset.")
        }
        val presetP = buildJsonObject { put("type", "string"); put("description", "a ready measurement by name (measure_presets lists them); not with pipeline") }
        val paramsP = buildJsonObject { put("type", "object"); put("description", "with preset: its params to change, e.g. {\"threshold_db\": -25}") }
        val cameraP = buildJsonObject {
            put("type", "object")
            put("description", "camera options, also for a preset: crop {x, y, w, h} (fractions of the picture as capture shows it), focus_m, exposure_ev; exposure_ms, iso and white_balance where the phone's default camera has them by hand (as in capture)")
        }
        val pointsP = buildJsonObject {
            put("type", "integer"); put("minimum", 10); put("maximum", MeasureEngine.MAX_POINTS)
            put("description", "points per curve (default 400, or the pipeline's max_points); a curve with more samples is averaged, its averaged_over says how many per point. 5000 is long: about 85,000 characters per curve, and an answer over 200,000 is cut off")
        }
        fun runSchema(waits: Boolean) = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                put("pipeline", pipelineP); put("preset", presetP); put("params", paramsP); put("camera", cameraP)
                putJsonObject("light") { put("type", "boolean"); put("description", "with a camera preset: the flashlight on while it measures (dim light)") }
                if (waits) put("max_points", pointsP)
            }
            put("additionalProperties", false)
        }
        val runP = buildJsonObject { put("type", "integer"); put("description", "the run measure_start answered with: another one is an error instead of its numbers (default: the latest)") }
        action(ActionSpec(
            "measure",
            "Run a measurement on the phone and wait for its result (at most ${MAX_WAIT_S.toInt()} s; longer ones: " +
                "measure_start). The phone measures at its sensors' full rate and computes on the spot: stopwatches " +
                "to the millisecond, frequencies, periods, events, statistics, curves. Give a preset (with params) or a " +
                "pipeline of steps and formulas; get_info lists the inputs. Pass timeout_ms of the measurement's " +
                "duration × 1000 + 20000 in the call.",
            runSchema(true),
            mutating = true, // it may switch the flashlight
            ui = group(),
        )) { a -> runAndWait(a) }
        action(ActionSpec(
            "measure_start",
            "Start a measurement in the background (up to ${MAX_RUN_S.toInt() / 60} min): as measure, but answers at once. " +
                "measure_status shows what it found so far, measure_result its result, measure_stop ends it.",
            runSchema(false),
            mutating = true,
            ui = group(),
        )) { a ->
            val r = startRun(a, MAX_RUN_S)
            buildJsonObject {
                put("run", r.id); put("state", "started"); r.preset?.let { put("preset", it) }
                put("started", r.startedIso)
                putJsonArray("inputs") { r.engine.clocks.forEach { add(JsonPrimitive(it)) } }
                put("ends_after_s", MeasureEngine.r4(r.engine.timeoutS))
            }
        }
        action(ActionSpec(
            "measure_status",
            "How the measurement runs: its state (waiting for its start condition, running, done), the time, and every " +
                "step's values so far (curves: with the recorded curves so far).",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("curves") { put("type", "boolean"); put("description", "include the recorded curves (default false)") }
                    put("run", runP); put("max_points", pointsP)
                }
                put("additionalProperties", false)
            },
            ui = group(),
        )) { a ->
            run(a).report((a["curves"] as? JsonPrimitive)?.booleanOrNull == true, points(a))
        }
        action(ActionSpec(
            "measure_result",
            "The result of the latest measurement with its curves; waits up to wait_s for one still running (else answers with its " +
                "status). run, started and age_s say which measurement it is; pass run to be sure.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("wait_s") { put("type", "number"); put("minimum", 0); put("maximum", MAX_WAIT_S); put("description", "how long to wait for the end (default 0)") }
                    put("run", runP); put("max_points", pointsP)
                }
                put("additionalProperties", false)
            },
            ui = group(),
        )) { a ->
            val r = run(a)
            val wait = (a.num("wait_s") ?: 0.0).coerceIn(0.0, MAX_WAIT_S)
            withTimeoutOrNull((wait * 1000).toLong()) { r.job.join() }
            r.report(true, points(a))
        }
        action(ActionSpec(
            "measure_stop",
            "End the measurement now; answers with what it found.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { put("run", runP); put("max_points", pointsP) }
                put("additionalProperties", false)
            },
            mutating = true,
            ui = group(),
        )) { a ->
            val r = run(a)
            r.stop("stopped")
            r.report(true, points(a))
        }
        action(ActionSpec(
            "measure_presets",
            "Ready measurements: names, what they do, their params and inputs; with name, also its pipeline (an example to build your own).",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { putJsonObject("name") { put("type", "string"); put("description", "one preset with its pipeline") } }
                put("additionalProperties", false)
            },
            ui = group(),
        )) { a ->
            val name = a.strOrNull("name")
            if (name != null) {
                val p = MeasurePresets.get(name) ?: throw ActionException("no preset '$name' (there are ${MeasurePresets.names().joinToString(", ")})")
                p.json(available = missing(p).isEmpty(), withPipeline = true, missing = missing(p))
            } else buildJsonObject {
                putJsonArray("presets") { for (p in MeasurePresets.all) add(p.json(available = missing(p).isEmpty(), withPipeline = false, missing = missing(p))) }
            }
        }
        action(ActionSpec("get_info", "The inputs a measurement can read on this phone (with units), the kinds of steps, the formula functions and the limits.", ui = group())) {
            buildJsonObject {
                putJsonObject("inputs") {
                    for ((clock, chans) in inputs) putJsonObject(clock) {
                        put("about", CLOCK_INFO[clock] ?: "")
                        if (clock == "acc" || clock == "gyro") sensors?.let { put("max_rate_hz", it.maxRateHz) }
                        putJsonArray("channels") { chans.forEach { add(JsonPrimitive(it)) } }
                    }
                }
                putJsonArray("step_types") { StepTypes.names().forEach { add(JsonPrimitive(it)) } }
                putJsonArray("functions") { Formula.FUNCTIONS.keys.forEach { add(JsonPrimitive(it)) } }
                putJsonArray("constants") { Formula.CONSTANTS.keys.forEach { add(JsonPrimitive(it)) } }
                put("max_wait_s", MAX_WAIT_S)
                put("max_run_s", MAX_RUN_S)
                put("running", current?.let { it.job.isActive } ?: false)
                put("docs", "docs/MEASURE.md in the benchlink repository")
            }
        }
        action(ActionSpec("emergency_stop", "Ends a measurement and switches its flashlight off.", mutating = true)) {
            val r = current
            if (r == null || !r.job.isActive) return@action "no measurement was running"
            r.stop("emergency stop")
            "the measurement was stopped"
        }
    }

    override suspend fun stopRecording(): String? = current?.takeIf { it.job.isActive && it.listens }?.let { it.stop(SessionDriver.ON_PHONE); "the measurement" }

    private fun group() = buildJsonObject { put("group", "Measure") }

    /** The measurement a request means: the latest, which must be [a]'s run where it names one. */
    private fun run(a: JsonObject): Run {
        val wanted = a.num("run")?.toInt()
        val r = current ?: throw ActionException("no measurement yet (measure_start first)" + (rejected?.let { "; the last start was refused: $it" } ?: ""))
        if (wanted != null && wanted != r.id) throw ActionException("run $wanted is not there: only the latest one is kept (run ${r.id}, started ${r.startedIso})")
        return r
    }

    private fun points(a: JsonObject): Int? = a.num("max_points")?.toInt()

    /** What a preset needs that this phone does not share now: its inputs, and the flashlight if it switches it. */
    private fun missing(p: MeasurePresets.Preset): List<String> =
        p.needs.filter { it !in inputs } + if ("light" in p.pipeline && "flash" !in inputs && "flash" !in p.needs) listOf("flash") else emptyList()

    // -- runs ----------------------------------------------------------------------------------

    private suspend fun runAndWait(a: JsonObject): JsonObject {
        val r = startRun(a, MAX_WAIT_S)
        try {
            r.job.join()
        } catch (e: kotlinx.coroutines.CancellationException) {
            // the request was cancelled (a timeout, the hub gone): nobody collects this measurement
            withContext(NonCancellable) { r.stop("the request was cancelled") }
            throw e
        }
        return r.report(true, points(a))
    }

    /** Why the last start was refused, until one succeeds: a result asked for after it is an older measurement's. */
    @Volatile private var rejected: String? = null

    private suspend fun startRun(a: JsonObject, maxS: Double): Run = try {
        prepareRun(a, maxS).also { rejected = null }
    } catch (e: ActionException) {
        rejected = e.message
        throw e
    }

    private suspend fun prepareRun(a: JsonObject, maxS: Double): Run {
        val presetName = a.strOrNull("preset")
        val given = a["pipeline"] as? JsonObject
        if ((presetName == null) == (given == null)) throw ActionException("give either preset or pipeline")
        val base = if (presetName != null) {
            val p = MeasurePresets.get(presetName) ?: throw ActionException("no preset '$presetName' (there are ${MeasurePresets.names().joinToString(", ")})")
            val miss = missing(p)
            if (miss.isNotEmpty()) throw ActionException("preset $presetName needs ${miss.joinToString(", ") { CLOCK_NEEDS[it] ?: it }}, which this phone does not share now (the app's switches)")
            p.withParams(a["params"] as? JsonObject)
        } else {
            if (a["params"] != null) throw ActionException("params go into the pipeline's own params")
            given!!
        }
        // the camera's area (and focus, exposure) also for a preset
        val withCamera = (a["camera"] as? JsonObject)?.let { cam ->
            JsonObject(base + ("camera" to JsonObject(((base["camera"] as? JsonObject) ?: JsonObject(emptyMap())) + cam)))
        } ?: base
        val spec = if ((a["light"] as? JsonPrimitive)?.booleanOrNull != true) withCamera else {
            if (presetName == null) throw ActionException("light goes into the pipeline's own light ({\"mode\": \"on\"})")
            if ("cam" !in MeasurePresets.get(presetName)!!.needs) throw ActionException("light is for the camera presets; $presetName does not use the camera")
            JsonObject(withCamera + ("light" to buildJsonObject { put("mode", "on") }))
        }
        val engine = try {
            MeasureEngine(spec, inputs, privateClocks = PRIVATE_CLOCKS)
        } catch (e: MeasureException) {
            throw ActionException("measurement: ${e.message}")
        }
        if (engine.timeoutS > maxS) {
            throw ActionException("this measurement may take ${engine.timeoutS.toInt()} s (duration, timeout_s): at most ${maxS.toInt()} s here" +
                if (maxS < MAX_RUN_S) "; use measure_start for longer ones" else "")
        }
        val light = Light.parse(spec["light"] as? JsonObject, "flash" in engine.clocks || spec["light"] != null, engine.params)
        if (light != null && camera?.lightOffered != true) throw ActionException("the measurement switches the flashlight, which this phone does not share (the app's light switch)")
        if (light != null && light.mode != "on" && "cam" in engine.clocks) throw ActionException("the flashlight can only stay on while the camera measures (light mode on), not blink")
        micLock.longUse?.let { if ("mic" in engine.clocks || "audio" in engine.clocks) throw ActionException("the microphone is busy ($it): try again when it is done") }
        return runLock.withLock {
            current?.let { if (it.job.isActive) throw ActionException("a measurement is running (run ${it.id}): measure_stop first, or wait for it") }
            val r = Run(++runs, engine, presetName, spec, light)
            // the job exists before the run is visible (emergency_stop reads it at any moment)
            // who started it stays with it after measure_start returned (the app's "in use now" line)
            val caller = kotlin.coroutines.coroutineContext[ActivityLog.Caller] ?: kotlin.coroutines.EmptyCoroutineContext
            r.job = scope.launch(caller, start = kotlinx.coroutines.CoroutineStart.LAZY) { r.execute() }
            current = r
            r.job.start()
            r
        }
    }

    /** The flashlight in a measurement: on throughout, blinking at a frequency, or blinking through a range of them. */
    class Light(val mode: String, val fromHz: Double, val toHz: Double, val duty: Double, val sweepS: Double) {
        fun hzAt(t: Double) = when (mode) {
            "sweep" -> fromHz * Math.pow(toHz / fromHz, (t / sweepS).coerceIn(0.0, 1.0))
            else -> fromHz
        }

        companion object {
            const val MAX_HZ = 20.0

            fun parse(o: JsonObject?, wanted: Boolean, params: Map<String, Double>): Light? {
                if (o == null) return if (wanted) throw ActionException("the input flash needs light: {mode: on, blink or sweep}") else null
                // a number, or a param's name (a preset's hz)
                fun n(k: String) = (o[k] as? JsonPrimitive)?.let { p -> p.doubleOrNull ?: if (p.isString) params[p.content] else null }
                return when (val mode = o.strOrNull("mode") ?: "on") {
                    "on" -> Light("on", 0.0, 0.0, 1.0, 0.0)
                    "blink" -> {
                        val hz = n("hz") ?: throw ActionException("light: blink needs hz")
                        Light("blink", check(hz), check(hz), (n("duty") ?: 0.2).coerceIn(0.05, 0.95), 0.0)
                    }
                    "sweep" -> {
                        val a = check(n("from_hz") ?: throw ActionException("light: sweep needs from_hz")); val b = check(n("to_hz") ?: throw ActionException("light: sweep needs to_hz"))
                        Light("sweep", a, b, (n("duty") ?: 0.2).coerceIn(0.05, 0.95), (n("seconds") ?: 30.0).coerceAtLeast(1.0))
                    }
                    else -> throw ActionException("light: mode must be on, blink or sweep (not '$mode')")
                }
            }

            private fun check(hz: Double): Double {
                if (hz <= 0 || hz > MAX_HZ) throw ActionException("light: a phone's flashlight blinks at most about $MAX_HZ times a second (hz 0..$MAX_HZ)")
                return hz
            }
        }
    }

    private inner class Run(val id: Int, val engine: MeasureEngine, val preset: String?, val spec: JsonObject, val light: Light?) {
        lateinit var job: Job
        /** Whether it uses the microphone or the camera (others in the room may not want that). */
        val listens: Boolean get() = engine.clocks.any { it == "mic" || it == "audio" || it == "cam" }
        private val lock = Any()
        private val t0 = System.nanoTime()
        /** When it was started, by the phone's clock. */
        val startedIso: String = Protocol.isoNow()
        /** The battery's temperature then: a pressure sensor drifts with the phone's. */
        private val tempAtStart: Double? = if ("pressure" in engine.clocks) sensors?.batteryTemp() else null
        private var tempAtEnd: Double? = null
        private val silence = SilenceFinder()
        /** True once Android said that another app has the microphone. */
        private var silenced = false
        private val ended = AtomicBoolean(false)
        @Volatile private var error: String? = null
        private val notes = mutableListOf<String>()

        fun report(curves: Boolean, points: Int? = null): JsonObject {
            val base = synchronized(lock) { engine.report(curves, points ?: engine.maxPoints) }
            val quiet = synchronized(lock) { silence.json(silenced) }
            val temp = tempAtEnd ?: if (tempAtStart != null) sensors?.batteryTemp() else null
            return buildJsonObject {
                put("run", id)
                preset?.let { put("preset", it) }
                put("started", startedIso)
                put("age_s", MeasureEngine.r1(nowS()))
                rejected?.let { put("note", "this is the measurement before the last start, which was refused: $it") }
                for ((k, v) in base) put(k, v)
                for ((k, v) in quiet) put(k, v)
                if (tempAtStart != null && temp != null) putJsonObject("battery_temp_c") {
                    put("start", tempAtStart); put("end", temp); put("change", MeasureEngine.r1(temp - tempAtStart))
                }
                error?.let { put("error", it) }
                if (notes.isNotEmpty()) putJsonArray("notes") { synchronized(lock) { notes.toList() }.forEach { add(JsonPrimitive(it)) } }
            }
        }

        private fun nowS() = (System.nanoTime() - t0) / 1e9

        suspend fun stop(why: String) {
            synchronized(lock) { engine.finish(nowS(), why) }
            ended.set(true)
            job.cancelAndJoin()
        }

        private fun done() = ended.get() || engine.state == MeasureEngine.State.DONE

        suspend fun execute() {
            val taps = mutableListOf<AutoCloseable>()
            try {
                guard("measurement") { run(taps) }
            } finally {
                ended.set(true)
                taps.forEach { runCatching { it.close() } }
                synchronized(lock) { engine.finish(nowS(), "stopped") }
                if (tempAtStart != null) tempAtEnd = sensors?.batteryTemp()
                if (light != null) withContext(NonCancellable) { runCatching { camera?.switchLight(false) } }
            }
        }

        private suspend fun run(taps: MutableList<AutoCloseable>) {
                coroutineScope {
                    startSensors(taps)
                    if ("mic" in engine.clocks || "audio" in engine.clocks) launch(Dispatchers.IO) { guard("microphone") { micLoop() } }
                    if ("cam" in engine.clocks) launch { guard("camera") { camLoop() } }
                    if (light != null && "cam" !in engine.clocks) launch { guard("flashlight") { lightLoop(light) } }
                    // the time limits also when no input delivers
                    while (isActive && !done()) {
                        delay(50)
                        synchronized(lock) { engine.checkTime(nowS()) }
                    }
                    ended.set(true)
                    coroutineContext[Job]?.cancelChildren()
                }
        }

            /** An input that fails ends the measurement with its reason. */
        private suspend fun guard(what: String, block: suspend () -> Unit) {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "$what: ${e.message ?: e.javaClass.simpleName}"
                error = msg
                synchronized(lock) { engine.finish(nowS(), "error") }
                ended.set(true)
                Log.w(tag, "measurement $id: $msg")
            }
        }

        private fun startSensors(taps: MutableList<AutoCloseable>) {
            val s = sensors ?: return
            val wanted = engine.clocks.filter { it in SENSOR_CLOCKS }
            if (wanted.isEmpty()) return
            val rate = engine.sensorRate(s.maxRateHz)
            val aligners = HashMap<SensorKind, Aligner>()
            val grav = FloatArray(3)
            val acc = DoubleArray(6)
            taps += s.tap(rate) { kind, t, v ->
                if (done()) return@tap
                // on the sensors' own thread: a mistake ends the measurement, never the app
                try { onSensor(kind, t, v, aligners, grav, acc) } catch (e: Exception) {
                    error = "sensors: ${e.message ?: e.javaClass.simpleName}"
                    synchronized(lock) { engine.finish(nowS(), "error") }
                    ended.set(true)
                }
            }
        }

        private var gravT = 0L

        private fun onSensor(kind: SensorKind, t: Long, v: FloatArray, aligners: HashMap<SensorKind, Aligner>, grav: FloatArray, acc: DoubleArray) {
                val clock = when (kind) { SensorKind.ACCEL -> "acc"; SensorKind.GYRO -> "gyro"; SensorKind.MAGNETIC -> "mag"; SensorKind.LIGHT -> "light"; SensorKind.PRESSURE -> "pressure" }
                if (clock !in engine.clocks) return
                synchronized(lock) {
                    val ts = aligners.getOrPut(kind) { Aligner(t0) }.at(t)
                    when (kind) {
                        SensorKind.ACCEL -> {
                            // gravity: a low-pass with 0.2 s time constant; lin = the rest
                            val dt = if (gravT == 0L) 0.0 else (t - gravT) / 1e9
                            val k = if (gravT == 0L) 1.0 else (dt / (0.2 + dt)).coerceIn(0.0, 1.0)
                            gravT = t
                            for (i in 0..2) {
                                grav[i] = (grav[i] + k * (v[i] - grav[i])).toFloat()
                                acc[i] = v[i].toDouble(); acc[3 + i] = (v[i] - grav[i]).toDouble()
                            }
                            engine.feed("acc", ts, acc)
                        }
                        SensorKind.LIGHT, SensorKind.PRESSURE -> engine.feed(clock, ts, doubleArrayOf(v[0].toDouble()))
                        else -> engine.feed(clock, ts, doubleArrayOf(v[0].toDouble(), v[1].toDouble(), v[2].toDouble()))
                    }
                }
        }

        private suspend fun micLoop() {
            val src = mic ?: return
            val o = spec["mic"] as? JsonObject
            val rate = o?.num("sample_rate")?.toInt() ?: 16000
            if (rate !in MicrophoneDriver.RATES) throw ActionException("mic.sample_rate must be one of ${MicrophoneDriver.RATES}")
            val window = max(1, ((o?.num("window_ms") ?: 10.0).coerceIn(1.0, 200.0) * rate / 1000).toInt())
            val wantAudio = "audio" in engine.clocks
            val wantFreq = "mic" in engine.clocks
            val fftN = Integer.highestOneBit(max(256, rate * 64 / 1000)) // 43 to 64 ms
            val ring = ShortArray(fftN)
            var ringPos = 0
            var lastFreqAt = -1.0
            var freq = Double.NaN
            val floats = FloatArray(4096)
            var sumSq = 0.0; var peak = 0; var inWin = 0
            var total = 0L
            var aligner: Aligner? = null
            var startStamp = 0L
            // a short recording or a level reading is waited for; something long says so instead
            micLock.longUse?.let { throw ActionException("the microphone is busy ($it)") }
            val got = micLock.use("a measurement") {
                src.stream(rate, ::done) { buf, n ->
                    if (done()) return@stream
                    synchronized(lock) {
                        // the clock of the sound: its sample count, placed once where the first piece arrived
                        if (aligner == null) { aligner = Aligner(t0); startStamp = System.nanoTime() - n * 1_000_000_000L / rate }
                        val tFirst = aligner!!.at(startStamp + total * 1_000_000_000L / rate)
                        silence.add(tFirst, 1.0 / rate, buf, n)
                        if (src.silenced == true) silenced = true
                        if (wantAudio) {
                            var off = 0
                            while (off < n) {
                                val m = minOf(floats.size, n - off)
                                for (i in 0 until m) floats[i] = buf[off + i] / 32768f
                                engine.feedBlock("audio", tFirst + off.toDouble() / rate, 1.0 / rate, floats, m)
                                off += m
                            }
                        }
                        if (wantFreq) for (i in 0 until n) {
                            val x = buf[i].toInt()
                            sumSq += x.toDouble() * x; if (abs(x) > peak) peak = abs(x)
                            ring[ringPos] = buf[i]; ringPos = (ringPos + 1) % fftN
                            if (++inWin == window) {
                                val t = tFirst + (i + 1).toDouble() / rate
                                if (t - lastFreqAt >= 0.025 && total + i >= fftN) {
                                    lastFreqAt = t
                                    val ordered = ShortArray(fftN) { ring[(ringPos + it) % fftN] }
                                    freq = Spectrum.loudestFrequency(ordered, rate, 0, fftN) ?: Double.NaN
                                }
                                val rms = sqrt(sumSq / window) / 32768
                                engine.feed("mic", t, doubleArrayOf(if (rms <= 1e-6) -120.0 else 20 * log10(rms), peak / 32768.0, freq))
                                sumSq = 0.0; peak = 0; inWin = 0
                            }
                        }
                        total += n
                    }
                }
                true
            }
            if (got && total == 0L && !done()) throw ActionException("the microphone gave no sound")
        }

        private suspend fun camLoop() {
            val cam = camera ?: return
            val o = spec["camera"] as? JsonObject ?: JsonObject(emptyMap())
            val shot = try { cam.shotFor(o) } catch (e: ActionException) { throw ActionException("camera: ${e.message}") }
            var prev: FloatArray? = null
            var aligner: Aligner? = null
            var firstAt = 0L
            cam.frames(shot, light?.mode == "on", ::done) { f ->
                if (done()) return@frames
                // the first second the exposure still adjusts (then it is held): not measured
                if (firstAt == 0L) firstAt = f.tNanos
                if (f.tNanos - firstAt < CAMERA_SETTLE_NS) return@frames
                var sum = 0.0
                var moved = 0.0
                val p = prev
                for (i in f.grid.indices) { sum += f.grid[i]; if (p != null) moved += abs(f.grid[i] - p[i]) }
                prev = f.grid.copyOf()
                val y = sum / f.grid.size
                val r = (y + 1.402 * f.v).coerceIn(0.0, 1.0)
                val g = (y - 0.344 * f.u - 0.714 * f.v).coerceIn(0.0, 1.0)
                val b = (y + 1.772 * f.u).coerceIn(0.0, 1.0)
                synchronized(lock) {
                    val t = (aligner ?: Aligner(t0).also { aligner = it }).at(f.tNanos)
                    engine.feed("cam", t, doubleArrayOf(y, if (p == null) Double.NaN else moved / f.grid.size, r, g, b))
                }
            }
        }

        /** The flashlight on, or blinking on schedule; each switch is a sample of the input flash (1 on, 0 off). */
        private suspend fun lightLoop(l: Light) {
            val cam = camera ?: return
            // the value before each switch is repeated just before it: a step at the switching moment, not a ramp from the last one
            fun mark(on: Boolean) = synchronized(lock) {
                val t = nowS()
                engine.feed("flash", t - 1e-6, doubleArrayOf(if (on) 0.0 else 1.0))
                engine.feed("flash", t, doubleArrayOf(if (on) 1.0 else 0.0))
            }
            if (l.mode == "on") {
                cam.switchLight(true); mark(true)
                while (!done()) delay(50)
                return
            }
            var late = 0
            var cycles = 0
            var next = nowS()
            while (!done()) {
                val period = 1 / l.hzAt(next)
                cam.switchLight(true); mark(true)
                val offAt = next + period * l.duty
                delay(((offAt - nowS()) * 1000).toLong().coerceAtLeast(0))
                cam.switchLight(false); mark(false)
                next += period
                cycles++
                val wait = ((next - nowS()) * 1000).toLong()
                if (wait < 0) { late++; next = nowS() } else delay(wait)
            }
            if (late > cycles / 10 && cycles > 10) synchronized(lock) {
                notes += "the flashlight could not keep up in $late of $cycles flashes: the input flash has the real moments"
            }
        }
    }

    override suspend fun close() {
        current?.let { if (it.job.isActive) it.stop("the app stopped") }
        scope.cancel()
    }

    companion object {
        const val MAX_WAIT_S = 280.0
        const val MAX_RUN_S = 3600.0
        /** The camera's exposure is held after a second (PhoneCamera.frames); frames before are not measured. */
        const val CAMERA_SETTLE_NS = 1_100_000_000L
        val SENSOR_CLOCKS = setOf("acc", "gyro", "mag", "light", "pressure")
        /** The microphone's samples never leave the phone as such (MeasureEngine's privateClocks). */
        val PRIVATE_CLOCKS = setOf("audio")
        val CLOCK_INFO = mapOf(
            "acc" to "accelerometer, m/s², in the phone's axes (x right, y up the screen, z out of it): acc.* with gravity, lin.* without (gravity filtered out over 0.2 s); at least rate_hz (default 100, at most max_rate_hz, which \"max\" stands for; phones often deliver more)",
            "gyro" to "rotation rate about the phone's axes, rad/s",
            "mag" to "magnetic field, µT",
            "light" to "light sensor, lx (most phones deliver only on change, a few times a second)",
            "pressure" to "air pressure, hPa (height: height(pressure, p0) in m)",
            "mic" to "microphone per window (mic.window_ms, default 10 ms): mic.level dBFS (RMS), mic.peak 0..1, mic.freq Hz (the loudest, over the last 43 to 64 ms); numbers only, never the sound",
            "audio" to "the microphone's samples (-1..1) at mic.sample_rate (default 16000): for frequency and spectrum steps, or events to the sample",
            "cam" to "the default camera's area (camera.crop) per frame (~30 a second, exposure held; from about 1 s after the camera opens): cam.bright 0..1, cam.motion (change from the frame before), cam.r/g/b 0..1; numbers only, never a picture",
            "flash" to "the flashlight's switching (1 on, 0 off) when light blinks",
        )
        val CLOCK_NEEDS = mapOf(
            "acc" to "the motion sensors", "gyro" to "the gyroscope (motion sensors)", "mag" to "the compass", "light" to "the light sensor",
            "pressure" to "the air pressure sensor", "mic" to "the microphone", "audio" to "the microphone", "cam" to "the camera",
            "flash" to "the camera's light",
        )
    }
}

/**
 * A source's own timestamps on the clock of a measurement or session that began at [t0]: the smallest
 * delay between a sample and its arrival over its first samples is taken as none, then kept, so the
 * source's own spacing stays exact.
 */
internal class Aligner(val t0: Long) {
    private var off = Long.MAX_VALUE
    private var seen = 0
    fun at(stamp: Long): Double {
        if (seen < SETTLE_SAMPLES) {
            seen++
            val o = System.nanoTime() - stamp
            if (o < off) off = o
        }
        return (stamp + off - t0) / 1e9
    }

    companion object { const val SETTLE_SAMPLES = 8 }
}
