package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.max
import kotlin.math.min

/**
 * Session recordings (trait session/1, docs/SESSIONS.md): the phone records its sound, its sensors
 * and its position for up to an hour, all on one clock, into files on the phone. It goes on without a
 * connection and with the screen off. A person downloads the files in the dashboard (`session_read`,
 * piece by piece); AI agents get overviews and time ranges.
 *
 * What a session takes along are this phone's shared features only. The choice for AI agents of the
 * microphone and the position also counts here: for a start with them (`uses` in the manifest, checked
 * by the hub), and for reading them back (session_audio, session_location have their categories).
 */
class SessionDriver(
    deviceId: String,
    config: DeviceConfig,
    private val store: SessionStore,
    private val sensors: SensorsDriver?,
    private val mic: AudioSource?,
    private val micLock: MicrophoneLock,
    private val radio: BluetoothDriver? = null,
) : Driver(deviceId, config) {
    override val vendor = "benchlink"
    override val model = "Session recordings"
    override val kind = "sessions"
    override val category: String get() = "sessions"
    override val description = "Recordings of up to an hour on the phone: sound, sensors and position on one clock."
    override val outputs: Boolean get() = false
    override val traits = listOf("session/1")

    private val kinds: Set<SensorKind> = sensors?.sharedKinds ?: emptySet()
    private val rates: List<Int> = if (mic == null) emptyList() else MicrophoneDriver.RATES.filter { mic.supportsRate(it) }.ifEmpty { listOf(44100) }
    private val defaultRate: Int = rates.firstOrNull { it >= 16000 } ?: rates.lastOrNull() ?: 0
    private val canLocate = sensors?.canLocate == true
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var current: Recording? = null
    private val startLock = Any()

    init {
        action(ActionSpec(
            "session_start",
            "Start recording a session on the phone, up to $MAX_MINUTES min: its sensors, and its sound, position and a device's signal strength where asked, " +
                "on one clock into files on the phone. It goes on by itself, also with the screen off and without a " +
                "connection, until session_stop or max_minutes. session_mark notes a moment meanwhile.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("name") { put("type", "string"); put("maxLength", MAX_NAME); put("description", "what it is about, e.g. \"engine at idle\"") }
                    if (kinds.isNotEmpty()) {
                        putJsonObject("sensors") { put("type", "boolean"); put("default", true); put("description", "record ${kinds.joinToString(", ") { SENSORS.getValue(it).name }} (default true)") }
                        putJsonObject("rate_hz") { put("type", "number"); put("minimum", 1); put("maximum", sensors!!.maxRateHz); put("description", "readings per second of the motion sensors, at most (default ${DEFAULT_RATE_HZ.toInt()}; $maxRateText is every reading at this phone's fastest)") }
                    }
                    if (mic != null) {
                        putJsonObject("audio") { put("type", "boolean"); put("default", false); put("description", "record sound with the microphone, without voice processing (default false)") }
                        putJsonObject("sample_rate") { put("type", "integer"); put("enum", JsonArray(rates.map { JsonPrimitive(it) })); put("description", "of the sound (default $defaultRate; an hour at 16000 is about 115 MB)") }
                    }
                    if (canLocate) putJsonObject("location") { put("type", "boolean"); put("default", false); put("description", "record the position about once a second (default false)") }
                    if (radio != null) putJsonObject("signal") { put("type", "string"); put("maxLength", 17); put("description", "record the signal strength of ${radio.signalText}; with location it shows where the signal is how strong") }
                    putJsonObject("max_minutes") { put("type", "number"); put("minimum", 0.05); put("maximum", MAX_MINUTES); put("description", "stop by itself after (default $MAX_MINUTES)") }
                }
                put("additionalProperties", false)
            },
            mutating = true,
            uses = buildMap {
                if (kinds.isNotEmpty()) put("sensors", "sensors")
                if (mic != null) put("audio", "microphone")
                if (canLocate) put("location", "location")
                if (radio != null) put("signal", "bluetooth")
            },
            ui = group(),
        )) { a -> startSession(a) }
        action(ActionSpec(
            "session_mark",
            "Note this moment in the running session, e.g. \"throttle open\"; it is in the session's marks.",
            schema { putJsonObject("text") { put("type", "string"); put("maxLength", MAX_NAME) } },
            mutating = true,
            ui = group(),
        )) { a -> (current ?: throw ActionException("no session is being recorded: session_start first")).mark(a.strOrNull("text")?.trim().orEmpty(), kotlin.coroutines.coroutineContext[ActivityLog.Caller]?.by) }
        action(ActionSpec("session_stop", "End the running session: its files are then complete.", mutating = true, ui = group())) {
            val r = current ?: throw ActionException("no session is being recorded")
            r.finish("stopped")
            describe(r.id)
        }
        action(ActionSpec("session_list", "The sessions on the phone, newest first: name, start, length, size, what they recorded; and the space they take.", ui = group())) {
            buildJsonObject {
                put("recording", current?.id?.let { JsonPrimitive(it) } ?: JsonNull)
                putJsonArray("sessions") { for (id in store.ids().asReversed()) runCatching { short(id) }.getOrNull()?.let { add(it) } }
                put("bytes", store.total())
                put("bytes_limit", store.limit())
            }
        }
        action(ActionSpec(
            "session_info",
            "Everything about one session but its data: its files, sensors with their rates, marks, stretches without sound, problems.",
            schema { session() },
            ui = group(),
        )) { a -> describe(id(a)) }
        if (kinds.isNotEmpty()) action(ActionSpec(
            "session_sensors",
            "One sensor of a session over a time range. Where the range has more readings than max_points, each point " +
                "is a stretch of it with its mean, smallest and largest value. Look at the whole session first, then at the part you need.",
            schema(required = listOf("sensor")) {
                session()
                putJsonObject("sensor") { put("type", "string"); put("enum", JsonArray(kinds.map { JsonPrimitive(SENSORS.getValue(it).name) })) }
                range()
                putJsonObject("max_points") { put("type", "integer"); put("minimum", 10); put("maximum", MAX_POINTS); put("description", "default $DEFAULT_POINTS") }
            },
            ui = group(),
            category = "sensors",
        )) { a -> a.str("sensor").let { name -> readColumns(a, "sensor", name, name, SENSORS.values.first { it.name == name }.columns) } }
        if (radio != null) action(ActionSpec(
            "session_signal",
            "The signal strength a session recorded, in dBm over a time range; reduced like session_sensors.",
            schema {
                session(); range()
                putJsonObject("max_points") { put("type", "integer"); put("minimum", 10); put("maximum", MAX_POINTS); put("description", "default $DEFAULT_POINTS") }
            },
            ui = group(),
            category = "bluetooth",
        )) { a -> readColumns(a, "of", "signal strength", "signal", listOf("dbm")) }
        if (mic != null) action(ActionSpec(
            "session_audio",
            "The sound of a session: of a range up to ${MicrophoneDriver.MAX_SECONDS.toInt()} s what record_audio gives (WAV, level and loudest " +
                "frequency over time, spectrogram); of a longer one only its level over time, to find the part you need. " +
                "Times count from the session's start, as the sensors'.",
            schema {
                session(); range()
                putJsonObject("audio") { put("type", "boolean"); put("description", "include the WAV file (default true)") }
                putJsonObject("spectrogram") { put("type", "boolean"); put("description", "include the spectrogram picture (default true)") }
            },
            access = "explicit",
            accessMin = "normal",
            ui = group(),
            category = "microphone",
        )) { a -> readAudio(a) }
        if (canLocate) action(ActionSpec(
            "session_location",
            "The positions of a session over a time range: latitude, longitude, accuracy, altitude and speed where known.",
            schema {
                session(); range()
                putJsonObject("max_points") { put("type", "integer"); put("minimum", 2); put("maximum", MAX_POINTS); put("description", "default $DEFAULT_POINTS") }
            },
            access = "explicit",
            accessMin = "normal",
            ui = group(),
            category = "location",
        )) { a -> readLocation(a) }
        action(ActionSpec(
            "session_keep",
            "Keep a session: it is not deleted to make room for new ones (keep: false lets it go again).",
            schema(required = listOf("session")) { session(); putJsonObject("keep") { put("type", "boolean"); put("description", "default true") } },
            mutating = true,
            ui = group(),
        )) { a ->
            val id = id(a)
            val keep = (a["keep"] as? JsonPrimitive)?.booleanOrNull != false
            val r = current?.takeIf { it.id == id }
            if (r != null) r.setKept(keep) else store.update(id, "kept" to JsonPrimitive(keep))
            short(id)
        }
        action(ActionSpec(
            "session_delete", "Delete a session with all its files from the phone.",
            schema(required = listOf("session")) { session() },
            mutating = true, access = "dashboard", confirm = true, ui = group(),
        )) { a ->
            val id = id(a)
            store.delete(id)
            buildJsonObject { put("deleted", id) }
        }
        action(ActionSpec(
            "session_read",
            "A piece of one of a session's files, for the download in the dashboard.",
            schema(required = listOf("session", "file")) {
                session()
                putJsonObject("file") { put("type", "string"); put("maxLength", 64) }
                putJsonObject("offset") { put("type", "integer"); put("minimum", 0) }
                putJsonObject("length") { put("type", "integer"); put("minimum", 1); put("maximum", MAX_PIECE) }
            },
            access = "dashboard", ui = group(),
        )) { a -> readFile(a) }
        action(ActionSpec("get_info", "What a session on this phone can record, and the limits.", ui = group())) {
            buildJsonObject {
                putJsonArray("sensors") { kinds.forEach { add(SENSORS.getValue(it).name) } }
                put("audio", mic != null)
                put("location", canLocate)
                put("signal", radio != null)
                put("max_minutes", MAX_MINUTES)
                put("recording", current?.id?.let { JsonPrimitive(it) } ?: JsonNull)
                put("bytes", store.total())
                put("bytes_limit", store.limit())
                put("docs", "docs/SESSIONS.md in the benchlink repository")
            }
        }
        action(ActionSpec("emergency_stop", "Nothing to switch off: a session only records, and goes on.", mutating = true)) {
            if (current == null) "nothing to switch off" else "nothing to switch off: the session recording goes on (session_stop ends it)"
        }
    }

    /** The running session, for the app's own card. */
    data class Now(val id: String, val name: String, val seconds: Double, val marks: Int, val inputs: List<String>)

    fun running(): Now? = current?.state()

    private val maxRateText: String get() = Protocol.num(sensors!!.maxRateHz).toString()

    override suspend fun stopRecording(): String? = current?.let { it.finish(ON_PHONE); "the session recording" }

    override suspend fun close() {
        current?.finish("the app's agent stopped")
        scope.cancel()
    }

    // -- schemas and small helpers ---------------------------------------------------------------
    private fun group() = buildJsonObject { put("group", "Sessions") }

    private fun schema(required: List<String> = emptyList(), props: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", "object")
        putJsonObject("properties", props)
        if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(it) } }
        put("additionalProperties", false)
    }

    private fun JsonObjectBuilder.session() = putJsonObject("session") { put("type", "string"); put("maxLength", 32); put("description", "from session_list (default: the newest)") }
    private fun JsonObjectBuilder.range() {
        putJsonObject("from_s") { put("type", "number"); put("minimum", 0); put("description", "default 0") }
        putJsonObject("to_s") { put("type", "number"); put("minimum", 0); put("description", "default: the end") }
    }

    private fun id(a: JsonObject): String = a.strOrNull("session")?.takeIf { it.isNotEmpty() }?.also { store.folder(it) }
        ?: store.ids().lastOrNull() ?: throw ActionException("no sessions on this phone yet (session_start records one)")

    private fun meta(id: String): JsonObject = current?.takeIf { it.id == id }?.meta() ?: store.meta(id)

    private fun short(id: String): JsonObject {
        val m = meta(id)
        return buildJsonObject {
            put("session", id)
            for (k in listOf("name", "started", "state", "duration_s", "ended_by", "inputs", "kept")) m[k]?.let { put(k, it) }
            put("marks", (m["marks"] as? JsonArray)?.size ?: 0)
            put("bytes", store.bytes(id))
        }
    }

    private fun describe(id: String): JsonObject {
        val m = meta(id)
        val files = store.files(id)
        return buildJsonObject {
            put("session", id)
            for ((k, v) in m) if (k != "audio_sync") put(k, v)
            putJsonArray("files") { for (f in files) add(buildJsonObject { put("name", f.name); put("bytes", f.length()) }) }
            put("bytes", files.sumOf { it.length() })
        }
    }

    // -- starting --------------------------------------------------------------------------------
    private suspend fun startSession(a: JsonObject): JsonObject {
        fun on(k: String, default: Boolean) = (a[k] as? JsonPrimitive)?.booleanOrNull ?: default
        val withSensors = kinds.isNotEmpty() && on("sensors", true)
        val withAudio = mic != null && on("audio", false)
        val withLocation = canLocate && on("location", false)
        val signal = a.strOrNull("signal")?.takeIf { radio != null && it.isNotBlank() }?.let { radio!!.signalTarget(it) }
        if (!withSensors && !withAudio && !withLocation && signal == null) throw ActionException("nothing to record: set sensors, audio or location to true, or signal")
        val sampleRate = a.num("sample_rate")?.toInt() ?: defaultRate
        if (withAudio) micLock.longUse?.let { throw ActionException("the microphone is busy ($it): record without audio, or measure_stop first") }
        if (!store.makeRoom()) throw ActionException("the kept sessions already take all the space sessions may have (${mb(store.limit())}): download and delete some, or let some go (session_keep keep: false)")
        if (store.free() < MIN_FREE) throw ActionException("the phone has less than ${mb(MIN_FREE)} of free storage")
        val caller = kotlin.coroutines.coroutineContext[ActivityLog.Caller]
        val r = synchronized(startLock) {
            current?.let { throw ActionException("session ${it.id} is being recorded already: session_stop first") }
            Recording(
                id = store.create(),
                name = a.strOrNull("name")?.trim().orEmpty(),
                by = caller?.by,
                sensorRate = if (withSensors) min(a.num("rate_hz") ?: DEFAULT_RATE_HZ, sensors!!.maxRateHz) else null,
                sampleRate = if (withAudio) sampleRate else null,
                location = withLocation,
                signal = signal,
                maxS = (a.num("max_minutes") ?: MAX_MINUTES.toDouble()).coerceIn(0.05, MAX_MINUTES.toDouble()) * 60,
            ).also { store.begun(it.id); current = it }
        }
        try {
            r.start(caller)
        } catch (e: Exception) {
            withContext(kotlinx.coroutines.NonCancellable) { r.finish(null) }
            runCatching { store.delete(r.id) } // nothing was recorded
            throw if (e is kotlinx.coroutines.CancellationException || e is ActionException) e else ActionException("the session did not start: ${e.message ?: e.javaClass.simpleName}")
        }
        return short(r.id)
    }

    /** One sensor's file: its times come from the sensor itself. */
    private class SensorFile(val kind: SensorKind, val out: BufferedWriter, val period: Double?, t0: Long) {
        val aligner = Aligner(t0)
        var next = Double.NEGATIVE_INFINITY
        var n = 0L
        var first = 0.0
        var last = 0.0
        val sb = StringBuilder(80)
    }

    private inner class Recording(
        val id: String,
        val name: String,
        val by: ActivityLog.By?,
        val sensorRate: Double?,
        val sampleRate: Int?,
        val location: Boolean,
        val signal: String?,
        val maxS: Double,
    ) {
        private val folder = store.folder(id)
        private val t0 = System.nanoTime()
        private val started = Protocol.isoNow()
        private val lock = Any()
        private val stopping = AtomicBoolean(false)
        private val done = Job()
        @Volatile private var endedBy: String? = null
        private var duration = 0.0
        private var kept = false
        private var files: Map<SensorKind, SensorFile> = emptyMap()
        private var tap: AutoCloseable? = null
        private var track: AutoCloseable? = null
        private var fixes = 0
        private var locationOut: BufferedWriter? = null
        private var radioTrack: AutoCloseable? = null
        private var signalOut: BufferedWriter? = null
        private var readings = 0L
        private var audioOut: BufferedOutputStream? = null
        private var samples = 0L
        private val sync = ArrayList<Pair<Long, Double>>()
        private var offset = Double.POSITIVE_INFINITY
        private var syncAt = 0L
        private val silence = SilenceFinder()
        private var silenced = false
        private val marks = ArrayList<JsonObject>()
        private val problems = LinkedHashSet<String>()
        private val jobs = ArrayList<Job>()

        fun state() = synchronized(lock) {
            Now(id, name, nowS(), marks.size, listOfNotNull("sensors".takeIf { sensorRate != null }, "audio".takeIf { sampleRate != null }, "location".takeIf { location }, "signal".takeIf { signal != null }))
        }

        private fun nowS() = (System.nanoTime() - t0) / 1e9

        /** One at a time, each with what is true then: an older state never overwrites the final one. */
        private fun save() = synchronized(jobs) { store.writeMeta(id, meta()) }

        fun start(caller: ActivityLog.Caller?) {
            save()
            val ctx = caller ?: EmptyCoroutineContext
            if (sensorRate != null) {
                val fastest = sensorRate >= sensors!!.maxRateHz
                synchronized(lock) {
                    files = kinds.associateWith { k ->
                        val s = SENSORS.getValue(k)
                        val slow = k == SensorKind.LIGHT || k == SensorKind.PRESSURE
                        SensorFile(k, File(folder, s.name + ".csv").bufferedWriter().apply { write("t_s," + s.columns.joinToString(",") + "\n") }, if (slow) 1 / (if (k == SensorKind.PRESSURE) SensorsDriver.PRESSURE_HZ else SLOW_HZ) else if (fastest) null else 1 / sensorRate, t0)
                    }
                }
                tap = sensors.tap(sensorRate) { kind, t, v -> onSensor(kind, t, v) }
            }
            if (location) {
                synchronized(lock) { locationOut = File(folder, "location.csv").bufferedWriter().apply { write("t_s," + LOCATION_COLUMNS.joinToString(",") + "\n") } }
                track = sensors!!.trackLocation { age, fix -> onFix(age, fix) }
                jobs += scope.launch(ctx) { ActivityLog.shared.track("location") { awaitCancellation() } }
            }
            if (signal != null) {
                synchronized(lock) { signalOut = File(folder, "signal.csv").bufferedWriter().apply { write("t_s,dbm\n") } }
                radioTrack = radio!!.trackSignal(signal, { failed("signal", java.io.IOException(it)) }) { onSignal(it) }
            }
            if (sampleRate != null) jobs += scope.launch(ctx) { audio(sampleRate) }
            scope.launch(ctx) { watch() }
        }

        private fun onSensor(kind: SensorKind, stamp: Long, v: FloatArray) {
            synchronized(lock) {
                val f = files[kind] ?: return
                if (stopping.get()) return
                val t = f.aligner.at(stamp)
                if (t < 0) return
                // as many as asked for: phones deliver more; one up to a tenth of a period early counts
                if (f.period != null) {
                    if (t < f.next - f.period / 10) return
                    f.next = if (t - f.next > f.period) t + f.period else f.next + f.period
                }
                try {
                    f.sb.setLength(0)
                    time(f.sb, t)
                    for (i in 0 until SENSORS.getValue(kind).columns.size) f.sb.append(',').append(v[i])
                    f.out.append(f.sb).append('\n')
                    if (f.n == 0L) f.first = t
                    f.last = t
                    f.n++
                } catch (e: Exception) {
                    failed("sensors", e)
                }
            }
        }

        private fun onSignal(dbm: Int) {
            synchronized(lock) {
                val out = signalOut ?: return
                if (stopping.get()) return
                try {
                    val sb = StringBuilder()
                    time(sb, nowS())
                    out.append(sb.append(',').append(dbm).append('\n'))
                    readings++
                } catch (e: Exception) {
                    failed("signal", e)
                }
            }
        }

        private fun onFix(ageNanos: Long, fix: JsonObject) {
            synchronized(lock) {
                val out = locationOut ?: return
                if (stopping.get()) return
                val t = nowS() - ageNanos / 1e9
                if (t < 0) return // a fix from before the start
                try {
                    val sb = StringBuilder()
                    time(sb, t)
                    for (c in LOCATION_COLUMNS) sb.append(',').append((fix[c] as? JsonPrimitive)?.content ?: "")
                    out.append(sb).append('\n')
                    fixes++
                } catch (e: Exception) {
                    failed("location", e)
                }
            }
        }

        private suspend fun audio(rate: Int) {
            try {
                micLock.use("a session recording") {
                    if (stopping.get()) return@use
                    synchronized(lock) {
                        audioOut = BufferedOutputStream(FileOutputStream(File(folder, SessionStore.AUDIO)), 1 shl 16).apply { write(SessionStore.wavHeader(0, rate)) }
                    }
                    var bytes = ByteArray(0)
                    mic!!.stream(rate, { stopping.get() }) { s, n ->
                        val now = nowS()
                        if (bytes.size < n * 2) bytes = ByteArray(n * 2)
                        for (i in 0 until n) { val x = s[i].toInt(); bytes[2 * i] = x.toByte(); bytes[2 * i + 1] = (x shr 8).toByte() }
                        synchronized(lock) {
                            val out = audioOut ?: return@synchronized
                            out.write(bytes, 0, n * 2)
                            samples += n
                            // when the sound was recorded: its samples count the time, the smallest delay of their
                            // arrival within SYNC_S places them (the microphone's clock is not exactly the phone's)
                            offset = min(offset, now - samples.toDouble() / rate)
                            silence.add(offset + (samples - n).toDouble() / rate, 1.0 / rate, s, n)
                            if (samples - syncAt >= SYNC_S * rate || syncAt == 0L && samples >= rate) sync(rate)
                        }
                        if (mic.silenced == true) silenced = true
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failed("microphone", e)
                // nothing else to record: the session ends with its reason
                if (sensorRate == null && !location && signal == null) scope.launch { finish("error: microphone: ${e.message ?: e.javaClass.simpleName}") }
            }
        }

        private fun sync(rate: Int) {
            if (offset.isFinite()) sync += samples to samples.toDouble() / rate + offset
            syncAt = samples
            offset = Double.POSITIVE_INFINITY
        }

        private fun failed(what: String, e: Exception) {
            if (synchronized(lock) { problems.size < 20 && problems.add("$what: ${e.message ?: e.javaClass.simpleName}") }) Log.w(tag, "session $id: $what: $e")
        }

        /** Ends the session in time, and before it fills the storage; saves what it is meanwhile. */
        private suspend fun watch() {
            var beat = 0
            while (scope.isActive && !stopping.get()) {
                val left = maxS - nowS()
                if (left <= 0) { finish("max_minutes"); return }
                delay(min(1000L, max(1L, (left * 1000).toLong())))
                if (++beat % 10 == 0) try {
                    flush()
                    save()
                    if (!store.makeRoom()) { finish("the space for sessions is used up"); return }
                    if (store.free() < MIN_FREE) { finish("the phone's storage is almost full"); return }
                } catch (e: Exception) {
                    failed("storage", e)
                }
            }
        }

        /** What was recorded so far is in the files (for reading a running session). */
        fun flush() = synchronized(lock) {
            files.values.forEach { it.out.flush() }
            locationOut?.flush()
            signalOut?.flush()
            audioOut?.flush()
        }

        fun mark(text: String, by: ActivityLog.By?): JsonObject {
            val m = synchronized(lock) {
                if (stopping.get()) throw ActionException("the session has just ended")
                if (marks.size >= MAX_MARKS) throw ActionException("a session has at most $MAX_MARKS marks")
                buildJsonObject {
                    put("t_s", r3(nowS())); put("text", text)
                    by?.let { put("by", it.text()) }
                }.also { marks += it }
            }
            save()
            return JsonObject(m + ("session" to JsonPrimitive(id)))
        }

        fun setKept(k: Boolean) { synchronized(lock) { kept = k }; save() }

        /** Ends it once; every caller waits until the files are complete. null: it did not start. */
        suspend fun finish(reason: String?) = withContext(kotlinx.coroutines.NonCancellable) {
            if (!stopping.compareAndSet(false, true)) { done.join(); return@withContext }
            try {
                val end = nowS()
                tap?.close()
                track?.close()
                radioTrack?.close()
                val audioJob = jobs.toList()
                // the sound ends by itself (stopping); the position's job only waits
                withTimeoutOrNull(3000) { while (audioJob.any { it.isActive } && micLock.longUse == "a session recording") delay(20) }
                audioJob.forEach { it.cancel() }
                withTimeoutOrNull(2000) { audioJob.joinAll() }
                synchronized(lock) {
                    duration = end
                    endedBy = reason ?: "error"
                    // a short rest says less about the clock than the points before it
                    if (sampleRate != null && samples > syncAt && (sync.isEmpty() || samples - syncAt >= SYNC_S * sampleRate / 2)) sync(sampleRate)
                    for (w in files.values.map { it.out } + listOfNotNull(locationOut, signalOut, audioOut)) try { w.close() } catch (e: Exception) { failed("storage", e) }
                    audioOut = null; locationOut = null; signalOut = null
                    if (sampleRate != null) File(folder, SessionStore.AUDIO).takeIf { it.isFile }?.let { SessionStore.finishWav(it, sampleRate) }
                }
                save()
            } catch (e: Exception) {
                Log.w(tag, "session $id: could not be completed: $e")
            } finally {
                current = null
                store.ended(id)
                done.complete()
            }
            if (reason != null && reason != "stopped") emitEvent("session_ended", buildJsonObject { put("session", id); put("reason", reason) }, if (reason == "max_minutes") "info" else "warning")
        }

        /** session.json: `audio_sync` places the sound on the session's clock ([sample number, t_s]). */
        fun meta(): JsonObject = synchronized(lock) {
            val end = endedBy
            buildJsonObject {
                put("name", name)
                put("device", deviceId)
                put("started", started)
                by?.let { put("started_by", it.text()) }
                put("state", if (end == null) "recording" else "done")
                put("duration_s", r3(if (end == null) nowS() else duration))
                end?.let { put("ended_by", it) }
                putJsonArray("inputs") {
                    if (sensorRate != null) add("sensors")
                    if (sampleRate != null) add("audio")
                    if (location) add("location")
                    if (signal != null) add("signal")
                }
                put("kept", kept)
                sensorRate?.let { put("rate_hz", it) }
                if (files.isNotEmpty()) putJsonObject("sensors") {
                    for (f in files.values) putJsonObject(SENSORS.getValue(f.kind).name) {
                        put("samples", f.n)
                        if (f.n > 1 && f.last > f.first) put("rate_hz", Math.round((f.n - 1) / (f.last - f.first) * 10) / 10.0)
                    }
                }
                if (location) put("positions", fixes)
                signal?.let { putJsonObject("signal") { put("device", it); put("readings", readings) } }
                sampleRate?.let { rate ->
                    put("sample_rate", rate)
                    put("audio_s", r3(samples.toDouble() / rate))
                    for ((k, v) in silence.json(silenced)) put(k, v)
                    put("audio_sync", buildJsonArray { for ((n, t) in sync) add(buildJsonArray { add(JsonPrimitive(n)); add(r4(t)) }) })
                }
                put("marks", JsonArray(marks.toList()))
                if (problems.isNotEmpty()) putJsonArray("problems") { problems.forEach { add(it) } }
            }
        }
    }

    // -- reading ---------------------------------------------------------------------------------
    private fun window(a: JsonObject, end: Double): Pair<Double, Double> {
        val from = a.num("from_s") ?: 0.0
        val to = min(a.num("to_s") ?: end, end)
        if (from >= to) throw ActionException("the range is empty: from_s must be before to_s, and the session has ${r3(end)} s")
        return from to to
    }

    /** The lines of a CSV file with t in from..to, each as its cells after the time. */
    private fun rows(f: File, from: Double, to: Double, row: (Double, List<String>) -> Unit) {
        f.bufferedReader().useLines { lines ->
            for (l in lines.drop(1)) {
                val c = l.indexOf(',')
                val t = (if (c > 0) l.substring(0, c) else l).toDoubleOrNull() ?: continue
                if (t < from) continue
                if (t > to) break
                row(t, l.substring(c + 1).split(','))
            }
        }
    }

    /** A file with [columns] of numbers over a time range; [key]: [name] says in the answer what it is. */
    private suspend fun readColumns(a: JsonObject, key: String, name: String, file: String, columns: List<String>): JsonObject = withContext(Dispatchers.IO) {
        val id = id(a)
        current?.takeIf { it.id == id }?.flush()
        val f = store.files(id).firstOrNull { it.name == "$file.csv" } ?: throw ActionException("session $id has no $name")
        val (from, to) = window(a, meta(id).num("duration_s") ?: 0.0)
        val points = (a.num("max_points")?.toInt() ?: DEFAULT_POINTS).coerceIn(10, MAX_POINTS)
        val cols = columns.size
        // the readings themselves while there are at most max_points; beyond that, stretches of equal length
        val raw = ArrayList<DoubleArray>()
        val binS = (to - from) / points
        val sum = Array(cols) { DoubleArray(points) }
        val lo = Array(cols) { DoubleArray(points) { Double.POSITIVE_INFINITY } }
        val hi = Array(cols) { DoubleArray(points) { Double.NEGATIVE_INFINITY } }
        val n = IntArray(points)
        var count = 0L
        rows(f, from, to) { t, cells ->
            if (cells.size < cols) return@rows
            val v = DoubleArray(cols) { cells[it].toDoubleOrNull() ?: return@rows }
            count++
            if (raw.size <= points) raw += doubleArrayOf(t) + v
            val b = ((t - from) / binS).toInt().coerceIn(0, points - 1)
            n[b]++
            for (c in 0 until cols) { sum[c][b] += v[c]; lo[c][b] = min(lo[c][b], v[c]); hi[c][b] = max(hi[c][b], v[c]) }
        }
        buildJsonObject {
            put("session", id); put(key, name); put("from_s", r3(from)); put("to_s", r3(to)); put("samples", count)
            putJsonObject("channels") {
                if (raw.size <= points) {
                    for (c in 0 until cols) put(columns[c], JsonArray(raw.map { sig(it[c + 1]) }))
                } else {
                    val used = n.indices.filter { n[it] > 0 }
                    for (c in 0 until cols) putJsonObject(columns[c]) {
                        put("mean", JsonArray(used.map { sig(sum[c][it] / n[it]) }))
                        put("min", JsonArray(used.map { sig(lo[c][it]) }))
                        put("max", JsonArray(used.map { sig(hi[c][it]) }))
                    }
                }
            }
            if (raw.size <= points) put("t_s", JsonArray(raw.map { r4(it[0]) }))
            else {
                put("point_s", r4(binS)) // each point: from t_s on, this long
                put("t_s", JsonArray(n.indices.filter { n[it] > 0 }.map { r4(from + it * binS) }))
            }
        }
    }

    private suspend fun readLocation(a: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val id = id(a)
        current?.takeIf { it.id == id }?.flush()
        val f = store.files(id).firstOrNull { it.name == "location.csv" } ?: throw ActionException("session $id has no positions")
        val (from, to) = window(a, meta(id).num("duration_s") ?: 0.0)
        val points = (a.num("max_points")?.toInt() ?: DEFAULT_POINTS).coerceIn(2, MAX_POINTS)
        val all = ArrayList<JsonObject>()
        rows(f, from, to) { t, cells ->
            all += buildJsonObject {
                put("t_s", r3(t))
                LOCATION_COLUMNS.zip(cells).forEach { (c, v) -> if (v.isNotEmpty()) put(c, v.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(v)) }
            }
        }
        val step = max(1, (all.size + points - 1) / points)
        buildJsonObject {
            put("session", id); put("from_s", r3(from)); put("to_s", r3(to)); put("positions", all.size)
            if (step > 1) put("every", step)
            put("track", JsonArray(all.filterIndexed { i, _ -> i % step == 0 }))
        }
    }

    private suspend fun readAudio(a: JsonObject): List<JsonObject> = withContext(Dispatchers.IO) {
        val id = id(a)
        current?.takeIf { it.id == id }?.flush()
        val m = meta(id)
        val f = store.files(id).firstOrNull { it.name == SessionStore.AUDIO } ?: throw ActionException("session $id has no sound")
        val rate = m.num("sample_rate")!!.toInt()
        val total = max(0, f.length() - SessionStore.WAV_HEADER) / 2
        val clock = AudioClock.of(m, rate)
        val (from, to) = window(a, m.num("duration_s") ?: 0.0)
        val n0 = clock.sample(from).coerceIn(0, total); val n1 = clock.sample(to).coerceIn(n0, total)
        if (n1 == n0) throw ActionException("there is no sound in this range")
        RandomAccessFile(f, "r").use { r ->
            r.seek(SessionStore.WAV_HEADER + n0 * 2)
            if (n1 - n0 <= MicrophoneDriver.MAX_SECONDS * rate + rate / 100) {
                val b = ByteArray(((n1 - n0) * 2).toInt())
                r.readFully(b)
                val s = ShortArray(b.size / 2) { (((b[2 * it + 1].toInt()) shl 8) or (b[2 * it].toInt() and 0xff)).toShort() }
                val out = mutableListOf<JsonObject>()
                if ((a["audio"] as? JsonPrimitive)?.booleanOrNull != false) out += Protocol.audio(MicrophoneDriver.wav(s, rate), "audio/wav")
                out += Protocol.jsonContent(JsonObject(mapOf<String, JsonElement>("session" to JsonPrimitive(id), "from_s" to r3(clock.time(n0))) + MicrophoneDriver.analyze(s, rate)))
                if ((a["spectrogram"] as? JsonPrimitive)?.booleanOrNull != false) out += Protocol.image(Spectrum.spectrogram(s, rate), "image/png")
                return@withContext out
            }
            // a long range: how loud it was over time
            val step = (n1 - n0 + DEFAULT_POINTS * 2 - 1) / (DEFAULT_POINTS * 2)
            val rms = ArrayList<JsonElement>(); val peak = ArrayList<JsonElement>()
            val buf = ByteArray(1 shl 16)
            var left = n1 - n0; var inStep = 0L; var sum = 0.0; var top = 0
            fun close() {
                if (inStep == 0L) return
                rms += db(Math.sqrt(sum / inStep) / 32768); peak += db(top / 32768.0)
                inStep = 0; sum = 0.0; top = 0
            }
            while (left > 0) {
                val want = min(buf.size.toLong(), left * 2).toInt()
                r.readFully(buf, 0, want)
                for (i in 0 until want step 2) {
                    val v = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toInt()
                    sum += v.toDouble() * v; top = max(top, kotlin.math.abs(v))
                    if (++inStep == step) close()
                }
                left -= want / 2
            }
            close()
            listOf(Protocol.jsonContent(buildJsonObject {
                put("session", id); put("from_s", r3(clock.time(n0))); put("to_s", r3(clock.time(n1))); put("sample_rate", rate)
                put("step_s", r4(step.toDouble() / rate))
                put("level_db", JsonArray(rms)); put("peak_db", JsonArray(peak))
                put("note", "only the level over time: ask for at most ${MicrophoneDriver.MAX_SECONDS.toInt()} s to get the sound itself, its frequencies and a spectrogram")
            }))
        }
    }

    private suspend fun readFile(a: JsonObject): List<JsonObject> = withContext(Dispatchers.IO) {
        val id = id(a)
        if (current?.id == id) throw ActionException("session $id is still being recorded: session_stop first, then its files are complete")
        val f = store.file(id, a.str("file"))
        val (b, meta) = piece(f, a)
        listOf(Protocol.data(b), Protocol.jsonContent(JsonObject(mapOf("session" to JsonPrimitive(id)) + meta)))
    }

    /**
     * Sample numbers and times of a session's sound: evenly between two neighbouring points of
     * `audio_sync`, at the nominal rate before the first and after the last one. Both ways only go forward.
     */
    class AudioClock(points: List<Pair<Long, Double>>, private val rate: Int) {
        private val sync = ArrayList<Pair<Long, Double>>().apply {
            for (p in points) if (isEmpty() || p.first > last().first && p.second > last().second) add(p)
            if (isEmpty()) add(0L to 0.0)
        }

        fun time(n: Long): Double {
            val i = sync.indexOfFirst { it.first >= n }
            if (i <= 0) return (if (i == 0) sync.first() else sync.last()).let { (sn, st) -> max(0.0, st + (n - sn).toDouble() / rate) }
            val (n0, t0) = sync[i - 1]; val (n1, t1) = sync[i]
            return t0 + (n - n0) * (t1 - t0) / (n1 - n0)
        }

        fun sample(t: Double): Long {
            val i = sync.indexOfFirst { it.second >= t }
            if (i <= 0) return (if (i == 0) sync.first() else sync.last()).let { (sn, st) -> max(0L, sn + Math.round((t - st) * rate)) }
            val (n0, t0) = sync[i - 1]; val (n1, t1) = sync[i]
            return n0 + Math.round((t - t0) * (n1 - n0) / (t1 - t0))
        }

        companion object {
            /** From a session's `audio_sync`. */
            fun of(meta: JsonObject, rate: Int) = AudioClock((meta["audio_sync"] as? JsonArray)?.map { p ->
                p.jsonArray.let { (it[0] as JsonPrimitive).content.toLong() to (it[1] as JsonPrimitive).content.toDouble() }
            }.orEmpty(), rate)
        }
    }

    class SensorInfo(val name: String, val columns: List<String>)

    companion object {
        const val MAX_MINUTES = 60
        const val DEFAULT_RATE_HZ = 100.0
        const val MAX_NAME = 200
        const val MAX_MARKS = 1000
        const val DEFAULT_POINTS = 200
        const val MAX_POINTS = 2000
        /** One piece of a download: a second or two over a phone's connection, so others get their turn. */
        const val MAX_PIECE = 1 shl 20
        const val MIN_FREE = 300L shl 20
        /** Light and air pressure change slowly: at most this many readings a second, however many come. */
        const val SLOW_HZ = 10.0
        /** Why a recording ended that somebody stopped at the phone itself. */
        const val ON_PHONE = "stopped on the phone"
        /** How often the sound is placed on the session's clock. */
        const val SYNC_S = 10

        /** Each sensor's file and columns; the units are in the columns' names. */
        val SENSORS = mapOf(
            SensorKind.ACCEL to SensorInfo("acceleration", listOf("x_m_s2", "y_m_s2", "z_m_s2")),
            SensorKind.GYRO to SensorInfo("rotation", listOf("x_rad_s", "y_rad_s", "z_rad_s")),
            SensorKind.MAGNETIC to SensorInfo("magnetic", listOf("x_ut", "y_ut", "z_ut")),
            SensorKind.LIGHT to SensorInfo("light", listOf("lx")),
            SensorKind.PRESSURE to SensorInfo("pressure", listOf("hpa")),
        )
        val LOCATION_COLUMNS = listOf("lat", "lon", "accuracy_m", "altitude_m", "speed_m_s", "provider")

        /** The piece of [f] that [a] asks for (offset, length), and what it is. */
        fun piece(f: File, a: JsonObject): Pair<ByteArray, JsonObject> {
            val size = f.length()
            val offset = a.num("offset")?.toLong() ?: 0
            if (offset > size) throw ActionException("offset $offset is beyond the file's end ($size bytes)")
            val b = ByteArray(min((a.num("length")?.toLong() ?: MAX_PIECE.toLong()), size - offset).toInt())
            RandomAccessFile(f, "r").use { it.seek(offset); it.readFully(b) }
            return b to buildJsonObject { put("file", f.name); put("offset", offset); put("bytes", b.size); put("size", size) }
        }

        private fun mb(b: Long) = if (b >= 10L shl 30) "${b shr 30} GB" else "${b shr 20} MB"
        private fun r3(v: Double): JsonElement = Protocol.num(Math.round(v * 1e3) / 1e3)
        private fun r4(v: Double): JsonElement = Protocol.num(Math.round(v * 1e4) / 1e4)
        /** Five digits that count: enough for any phone sensor, short in an answer. */
        private fun sig(v: Double): JsonElement = Protocol.num(if (v == 0.0 || !v.isFinite()) v else java.math.BigDecimal(v).round(java.math.MathContext(5)).toDouble())
        private fun db(v: Double): JsonElement = Protocol.num(Math.round(MicrophoneDriver.dbfs(v) * 10) / 10.0)

        /** [t] seconds with microseconds, without the slow String.format. */
        private fun time(sb: StringBuilder, t: Double) {
            val us = Math.round(t * 1e6)
            sb.append(us / 1_000_000).append('.')
            val f = (us % 1_000_000).toString()
            for (i in f.length until 6) sb.append('0')
            sb.append(f)
        }
    }
}
