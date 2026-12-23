package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where the sound comes from: the phone's microphone in the app (Android's AudioRecord), or a
 * generated test sound. Mono, 16-bit.
 */
interface AudioSource {
    /** "android" or "sim" (get_info shows it). */
    val backend: String
    /** The device's own name for the model, e.g. the phone's; null: the driver's default. */
    val model: String? get() = null

    /** [seconds] of sound at [rate] Hz; ends early (with what it has) once [shouldStop] says so. */
    suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray

    /**
     * The same for measuring (a frequency response, the measurement engine): without the automatic gain
     * and noise suppression a phone applies to voice, where the phone can switch them off.
     */
    suspend fun recordRaw(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray = record(seconds, rate, shouldStop)

    /**
     * Whether Android gave this app silence in the latest recording (or now, in [stream]) because another
     * app has the microphone (a phone call, dictation); null: not known (before Android 10).
     */
    val silenced: Boolean? get() = null

    /** What the microphones can do (get_hardware), or null. */
    fun hardware(): JsonObject? = null

    /** The inputs that can be asked for two channels, by name ("mic", "camcorder", ...); empty: mono only. */
    val stereoInputs: List<String> get() = emptyList()

    /** [seconds] of sound with two channels from [input] (one of [stereoInputs]): left, right, left, ... */
    suspend fun recordStereo(input: String, seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray =
        throw UnsupportedOperationException("this microphone records mono only")

    /** Whether the microphone records at [rate] Hz (Android only promises 44100). */
    fun supportsRate(rate: Int): Boolean = true

    /**
     * Sound without end for the measurement engine (as [recordRaw]): hands [chunk] each piece as it
     * comes (the buffer and how many samples are in it; the buffer is reused) until [shouldStop]. This
     * fallback records pieces of 0.1 s one after the other, at the pace of real time.
     */
    suspend fun stream(rate: Int, shouldStop: () -> Boolean, chunk: (ShortArray, Int) -> Unit) {
        val t0 = System.nanoTime()
        var n = 0L
        while (!shouldStop()) {
            val s = recordRaw(0.1, rate, shouldStop)
            if (s.isEmpty()) break
            chunk(s, s.size)
            n += s.size
            val ahead = (n * 1000 / rate) - (System.nanoTime() - t0) / 1_000_000
            if (ahead > 0) kotlinx.coroutines.delay(ahead)
        }
    }
}

/**
 * One user of the microphone at a time: recordings, the level telemetry, a frequency response and
 * measurements share it (older phones allow a single recording at a time).
 */
class MicrophoneLock {
    private val mutex = Mutex()
    /** True while someone records. */
    @Volatile var busy = false
        private set

    /** What holds the microphone for long (a measurement, a frequency response), else null: others say it is busy instead of waiting. */
    @Volatile var longUse: String? = null
        private set

    suspend fun <T> use(long: String? = null, block: suspend () -> T): T = mutex.withLock {
        busy = true
        longUse = long
        try { block() } finally { busy = false; longUse = null }
    }

    /** [block] if nobody records now, else null (the telemetry skips a sample instead of waiting). */
    suspend fun <T> useIfFree(long: String? = null, block: suspend () -> T): T? {
        if (!mutex.tryLock()) return null
        return try {
            busy = true
            longUse = long
            block()
        } finally {
            busy = false
            longUse = null
            mutex.unlock()
        }
    }
}

/**
 * Finds digital silence: runs of samples that are exactly 0. A microphone always has some noise, so
 * these are stretches where Android gave the app no sound (another app has the microphone, e.g. in a
 * phone call; or it is switched off for all apps). Runs shorter than [MIN_S] do not count: some phones
 * begin a recording with a few zeros. Fed piece by piece, not thread-safe.
 */
class SilenceFinder {
    private val ranges = mutableListOf<Pair<Double, Double>>()
    private var more = 0
    private var from = Double.NaN
    private var until = 0.0

    /** [n] samples of [s], the first at [t] seconds, [dt] apart. */
    fun add(t: Double, dt: Double, s: ShortArray, n: Int = s.size) {
        for (i in 0 until n) {
            if (s[i].toInt() == 0) {
                if (from.isNaN()) from = t + i * dt
                until = t + (i + 1) * dt
            } else if (!from.isNaN()) {
                close()
            }
        }
    }

    private fun close() {
        if (until - from >= MIN_S) { if (ranges.size < MAX_RANGES) ranges += from to until else more++ }
        from = Double.NaN
    }

    /** The silent stretches so far (seconds), the one still going on included. */
    fun found(): List<Pair<Double, Double>> = if (!from.isNaN() && until - from >= MIN_S && ranges.size < MAX_RANGES) ranges + (from to until) else ranges.toList()

    /** For a result: nothing without silence, else silenced, silent_ranges_s and what it means. [told]: Android said so itself. */
    fun json(told: Boolean): JsonObject = buildJsonObject {
        val f = found()
        if (f.isEmpty() && !told) return@buildJsonObject
        put("silenced", true)
        put("silent_ranges_s", buildJsonArray { for ((a, b) in f) add(buildJsonArray { add(Protocol.num(r3(a))); add(Protocol.num(r3(b))) }) })
        if (more > 0) put("silent_ranges_more", more)
        put("silenced_note", if (told) TOLD else ZEROS)
    }

    private fun r3(v: Double) = Math.round(v * 1000) / 1000.0

    companion object {
        const val MIN_S = 0.3
        const val MAX_RANGES = 100
        const val TOLD = "Android gave benchlink silence instead of sound: another app has the microphone (a phone call, dictation), or it is switched off for all apps"
        const val ZEROS = "exact digital silence, which a microphone never gives by itself: probably another app had the microphone (a phone call, dictation)"
    }
}

/**
 * Microphone (trait audio/1, docs/traits/README.md): recordings Claude can fetch, with the same access
 * levels as a camera picture (explicit until the owner allows free mode), and optionally the sound
 * level as telemetry.
 *
 *     [[device]]
 *     id = "phone-mic"
 *     driver = "microphone"
 *     [device.options]
 *     sample_rate = 16000  # default for recordings (8000, 16000, 22050, 44100, 48000)
 *     level = false        # true: sound level, peak and loudest frequency as telemetry (listens 0.1 s per sample)
 *     # backend = "sim"    # a generated test sound instead of the microphone
 *
 * A recording comes back as a WAV file (for clients that play or decode audio), a summary with the
 * loudness and the loudest frequency over time (for a model that reads numbers: beeps, tones, a
 * motor's hum) and a spectrogram picture.
 */
class MicrophoneDriver(
    deviceId: String,
    config: DeviceConfig,
    private val source: AudioSource,
    /** Shared with the phone's other users of the microphone. */
    private val lock: MicrophoneLock = MicrophoneLock(),
) : Driver(deviceId, config) {
    override val vendor = "benchlink"
    override val model: String = config.str("model") ?: source.model ?: if (source.backend == "sim") "Simulated microphone" else "Microphone"
    override val kind = "microphone"
    override val category: String get() = "microphone"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() } ?: DESCRIPTION
    private val level = (options["level"] as? JsonPrimitive)?.booleanOrNull == true
    override val outputs: Boolean get() = false
    override val traits = if (level) listOf("audio/1", "telemetry/1") else listOf("audio/1")
    override val defaultTelemetryPeriodS = 1.0

    /** The rates this phone's microphone records at. */
    private val rates = RATES.filter { source.supportsRate(it) }.ifEmpty { listOf(44100) } // the one rate Android promises
    private val wantedRate = options.num("sample_rate")?.toInt() ?: 16000
    /** The default for recordings: the configured one, or the nearest this phone has. */
    val sampleRate: Int = rates.minBy { kotlin.math.abs(it - wantedRate) }
    // emergency_stop counts up; a recording (also one still waiting for the microphone) stops when the
    // count is not the one it started with
    private val stops = java.util.concurrent.atomic.AtomicInteger()
    private val active = java.util.concurrent.atomic.AtomicInteger() // recordings waiting or running
    @Volatile private var recording = false // this driver's own recording
    /** The inputs found to give two different channels so far (check_stereo, earlier recordings). */
    private val realStereo = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    override val telemetryChannels: List<JsonObject> = if (!level) emptyList() else listOf(
        channel("sound.level", "dBFS", "Sound level"),
        channel("sound.peak", "dBFS", "Sound peak"),
        channel("sound.freq", "Hz", "Loudest frequency"),
    )

    init {
        if (wantedRate !in RATES) throw ConfigException("device '$deviceId': sample_rate must be one of ${RATES.joinToString(", ")}")
        action(ActionSpec(
            "record_audio",
            "Record sound with the microphone. Returns the recording as a WAV file (if audio is true), a summary " +
                "(loudness, the loudest frequencies, and per time step the level in dBFS and the loudest frequency: " +
                "enough to read beeps, tones or a motor's hum) and a spectrogram picture (time left to right, " +
                "frequency bottom to top). For recordings longer than about 10 s, pass timeout_ms of at least " +
                "seconds × 1000 + 20000 in the call.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("seconds") { put("type", "number"); put("minimum", 0.1); put("maximum", MAX_SECONDS); put("description", "length (default 5 s)") }
                    putJsonObject("sample_rate") {
                        put("type", "integer"); put("enum", JsonArray(rates.map { JsonPrimitive(it) }))
                        put("description", "samples per second (default $sampleRate)")
                    }
                    putJsonObject("audio") { put("type", "boolean"); put("description", "include the WAV file (default true)") }
                    putJsonObject("spectrogram") { put("type", "boolean"); put("description", "include the spectrogram picture (default true)") }
                    if (source.stereoInputs.isNotEmpty()) {
                        putJsonObject("channels") {
                            put("type", "integer"); put("enum", JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))))
                            put("description", "2: two microphones as left and right, where the phone has them; stereo in the summary says whether they really differ, and by how much the sound reaches the right one later (delay_us). Default 1")
                        }
                        putJsonObject("input") {
                            put("type", "string"); put("enum", JsonArray(source.stereoInputs.map { JsonPrimitive(it) }))
                            put("description", "with channels 2: which of Android's inputs (default: the first that gives two different channels)")
                        }
                    }
                }
                put("additionalProperties", false)
            },
            access = "explicit",
            accessMin = "normal",
            ui = buildJsonObject { put("group", "Microphone") },
        )) { a -> recordAudio(a) }
        if (source.stereoInputs.isNotEmpty()) action(ActionSpec(
            "check_stereo",
            "Whether this phone's microphones give an app two different channels: records about 1 s with two channels " +
                "from each input Android offers and compares left with right (level, how alike, the delay between " +
                "them). Returns numbers only, no sound. Make a steady noise near one end of the phone meanwhile.",
            access = "explicit",
            accessMin = "normal",
            ui = buildJsonObject { put("group", "Microphone") },
        )) { checkStereo() }
        action(ActionSpec("get_info", "What this microphone can do.", ui = buildJsonObject { put("group", "Microphone") })) {
            buildJsonObject {
                put("backend", source.backend)
                put("sample_rates", JsonArray(rates.map { JsonPrimitive(it) }))
                put("default_sample_rate", sampleRate)
                put("max_seconds", MAX_SECONDS)
                put("level_telemetry", level)
                put("recording", recording)
            }
        }
        action(ActionSpec("emergency_stop", "Stops a recording that is running (nothing else to switch off).", mutating = true)) {
            if (active.get() == 0) return@action "nothing to stop: no recording is running"
            stoppedBy = "an emergency stop"
            stops.incrementAndGet()
            "recording stopped"
        }
    }

    /** Who ended a recording last, for the answer of the action that waited for it. */
    @Volatile private var stoppedBy = "an emergency stop"

    override suspend fun stopRecording(): String? {
        if (active.get() == 0) return null
        stoppedBy = "somebody at the phone"
        stops.incrementAndGet()
        return "the sound recording"
    }

    override suspend fun readTelemetry(): JsonObject? {
        if (!level || lock.busy) return null
        val s = lock.useIfFree { source.record(LEVEL_WINDOW_S, LEVEL_RATE) { false } } ?: return null
        if (s.isEmpty()) return null
        // another app has the microphone: the level is not known, not -120 dBFS
        if (source.silenced == true) return JsonObject(listOf("sound.level", "sound.peak", "sound.freq").associateWith { kotlinx.serialization.json.JsonNull })
        val freq = Spectrum.tone(s, LEVEL_RATE)?.first
        return buildJsonObject {
            put("sound.level", Protocol.num(round1(dbfs(rms(s, 0, s.size)))))
            put("sound.peak", Protocol.num(round1(dbfs(peak(s, 0, s.size)))))
            put("sound.freq", freq?.let { Protocol.num(it.roundToInt().toDouble()) } ?: kotlinx.serialization.json.JsonNull)
        }
    }

    override suspend fun hardware(): JsonObject? = source.hardware()

    /** Records with the microphone for this driver alone (after others), ending on an emergency stop. */
    private suspend fun <T> withMicrophone(block: suspend (shouldStop: () -> Boolean) -> T): T {
        // a measurement or frequency response may hold the microphone for long: no waiting (it would hold up the phone's other requests)
        lock.longUse?.let { throw ActionException("the microphone is busy ($it): measure_stop ends a measurement") }
        val stop = stops.get()
        active.incrementAndGet()
        try {
            return lock.use {
                if (stops.get() != stop) throw ActionException("the recording was stopped by $stoppedBy before it began")
                recording = true
                try {
                    block { stops.get() != stop }
                } catch (e: ActionException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) { // SecurityException, IllegalStateException, the audio API's errors
                    throw ActionException("microphone: ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    recording = false
                }
            }
        } finally {
            active.decrementAndGet()
        }
    }

    private suspend fun checkStereo(): JsonObject = withMicrophone { shouldStop ->
        buildJsonObject {
            put("sample_rate", STEREO_RATE)
            put("inputs", buildJsonObject {
                for (input in source.stereoInputs) {
                    if (shouldStop()) throw ActionException("stopped by $stoppedBy")
                    val result = try {
                        val r = compared(input, source.recordStereo(input, STEREO_CHECK_S, STEREO_RATE, shouldStop), STEREO_RATE)
                        if (source.silenced == true) JsonObject(r + ("silenced" to JsonPrimitive(true))) else r
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) { // an input this phone refuses must not hide the others
                        buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) }
                    }
                    put(input, result)
                }
            })
        }
    }

    /** [Stereo.compare], remembering which inputs have two microphones. */
    private suspend fun compared(input: String, s: ShortArray, rate: Int): JsonObject {
        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Stereo.compare(s, rate) }
        if ((r["verdict"] as? JsonPrimitive)?.content == Stereo.TWO) realStereo += input
        return r
    }

    /** The first input with two different channels: known already, or a moment of each is compared. None: the first that records at all. */
    private suspend fun stereoInput(shouldStop: () -> Boolean): String {
        source.stereoInputs.firstOrNull { it in realStereo }?.let { return it }
        var works: String? = null
        for (input in source.stereoInputs) {
            if (shouldStop()) throw ActionException("stopped by $stoppedBy")
            try {
                compared(input, source.recordStereo(input, STEREO_PROBE_S, STEREO_RATE, shouldStop), STEREO_RATE)
                if (input in realStereo) return input
                if (works == null) works = input
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // this phone refuses the input: the next one
            }
        }
        return works ?: source.stereoInputs.first()
    }

    private suspend fun recordAudio(a: JsonObject): List<JsonObject> {
        val seconds = (a.num("seconds") ?: 5.0).coerceIn(0.1, MAX_SECONDS)
        val rate = a.num("sample_rate")?.toInt() ?: sampleRate
        if (rate !in rates) throw ActionException("sample_rate must be one of ${rates.joinToString(", ")}")
        val withAudio = (a["audio"] as? JsonPrimitive)?.booleanOrNull != false
        val withPicture = (a["spectrogram"] as? JsonPrimitive)?.booleanOrNull != false
        val channels = a.num("channels")?.toInt() ?: 1
        val wanted = a.strOrNull("input")
        if (channels != 1 && (channels != 2 || source.stereoInputs.isEmpty())) throw ActionException("channels must be 1" + if (source.stereoInputs.isEmpty()) ": this microphone records mono only" else " or 2")
        if (wanted != null && channels != 2) throw ActionException("input goes with channels 2 only")
        if (wanted != null && wanted !in source.stereoInputs) throw ActionException("input must be one of ${source.stereoInputs.joinToString(", ")}")
        // the hub leaves larger recordings out for AI agents
        val longest = (MAX_WAV_BYTES - 44) / (rate * 2 * channels)
        if (withAudio && seconds > longest) throw ActionException("at most $longest s with $channels channels at $rate Hz: record shorter, at a lower sample_rate, or with audio false")
        var input = wanted
        val (all, told) = withMicrophone { shouldStop ->
            if (channels == 1) source.record(seconds, rate, shouldStop) to (source.silenced == true)
            else {
                val from = wanted ?: stereoInput(shouldStop)
                input = from
                source.recordStereo(from, seconds, rate, shouldStop) to (source.silenced == true)
            }
        }
        if (all.size < channels) throw ActionException("the microphone gave no sound")
        // two channels: the summary and the picture are of the louder one
        val samples = if (channels == 1) all else Stereo.louder(all)
        var summary = analyze(samples, rate, stopped = samples.size < (seconds * rate).toInt() - rate / 10, silenced = told)
        if (channels == 2) summary = JsonObject(summary + mapOf("channels" to JsonPrimitive(2), "input" to JsonPrimitive(input), "stereo" to compared(input!!, all, rate)))
        val out = mutableListOf<JsonObject>()
        if (withAudio) out += Protocol.audio(wav(all, rate, channels), "audio/wav")
        out += Protocol.jsonContent(summary)
        if (withPicture) out += Protocol.image(Spectrum.spectrogram(samples, rate), "image/png")
        return out
    }

    companion object {
        val RATES = listOf(8000, 16000, 22050, 44100, 48000)
        const val MAX_SECONDS = 30.0
        const val LEVEL_WINDOW_S = 0.1
        const val LEVEL_RATE = 16000
        const val MAX_FRAMES = 400
        const val STEREO_RATE = 48000
        const val STEREO_CHECK_S = 1.0
        const val STEREO_PROBE_S = 0.4
        const val MAX_WAV_BYTES = 5 * 1024 * 1024
        const val DESCRIPTION = "A microphone for short recordings, e.g. to hear a beeper, a relay or a motor while debugging."

        private fun channel(name: String, unit: String, label: String) = buildJsonObject { put("name", name); put("unit", unit); put("label", label) }
        private fun round1(v: Double) = (v * 10).roundToInt() / 10.0

        fun rms(s: ShortArray, from: Int, to: Int): Double {
            if (to <= from) return 0.0
            var sum = 0.0
            for (i in from until to) { val v = s[i] / 32768.0; sum += v * v }
            return sqrt(sum / (to - from))
        }

        fun peak(s: ShortArray, from: Int, to: Int): Double {
            var p = 0
            for (i in from until to) p = max(p, kotlin.math.abs(s[i].toInt()))
            return p / 32768.0
        }

        /** Level relative to full scale; silence is -120 dBFS. */
        fun dbfs(v: Double): Double = if (v <= 1e-6) -120.0 else 20 * log10(v)

        /** 16-bit PCM as a WAV file; two [channels]: left, right, left, ... */
        fun wav(s: ShortArray, rate: Int, channels: Int = 1): ByteArray {
            val out = ByteArrayOutputStream(44 + s.size * 2)
            val d = DataOutputStream(out)
            fun le32(v: Int) { d.write(v and 0xff); d.write((v shr 8) and 0xff); d.write((v shr 16) and 0xff); d.write((v ushr 24) and 0xff) }
            fun le16(v: Int) { d.write(v and 0xff); d.write((v shr 8) and 0xff) }
            d.writeBytes("RIFF"); le32(36 + s.size * 2); d.writeBytes("WAVE")
            d.writeBytes("fmt "); le32(16); le16(1); le16(channels); le32(rate); le32(rate * 2 * channels); le16(2 * channels); le16(16)
            d.writeBytes("data"); le32(s.size * 2)
            val b = ByteArray(s.size * 2)
            for (i in s.indices) { b[2 * i] = (s[i].toInt() and 0xff).toByte(); b[2 * i + 1] = ((s[i].toInt() shr 8) and 0xff).toByte() }
            d.write(b)
            return out.toByteArray()
        }

        /** What a model can read from a recording: loudness, the loudest frequencies, and both over time. */
        fun analyze(s: ShortArray, rate: Int, stopped: Boolean = false, silenced: Boolean = false): JsonObject {
            val duration = s.size.toDouble() / rate
            val frameS = max(0.02, duration / MAX_FRAMES)
            val hop = max(1, (frameS * rate).roundToInt())
            val levels = mutableListOf<Double>()
            val freqs = mutableListOf<Double?>()
            var i = 0
            while (i < s.size) {
                val end = min(s.size, i + hop)
                levels += round1(dbfs(rms(s, i, end)))
                freqs += Spectrum.tone(s, rate, i, Spectrum.fftSize(rate))?.let { it.first.roundToInt().toDouble() }
                i += hop
            }
            val overall = dbfs(rms(s, 0, s.size))
            var clipped = 0
            for (v in s) if (v >= 32767 || v <= -32767) clipped++
            return buildJsonObject {
                put("duration_s", Protocol.num((duration * 1000).roundToInt() / 1000.0))
                put("sample_rate", rate)
                put("rms_dbfs", Protocol.num(round1(overall)))
                put("peak_dbfs", Protocol.num(round1(dbfs(peak(s, 0, s.size)))))
                put("clipped_samples", clipped)
                if (stopped) put("stopped", true)
                if (peak(s, 0, s.size) == 0.0) put("warning", "only silence (every sample 0): on Android the app gets sound only while its service may use the microphone; open the app once and tap Allow microphone")
                for ((k, v) in SilenceFinder().apply { add(0.0, 1.0 / rate, s) }.json(silenced)) put(k, v)
                put("loudest", buildJsonArray {
                    for ((hz, db) in Spectrum.peaks(s, rate, 5)) add(buildJsonObject { put("hz", hz.roundToInt()); put("db", Protocol.num(round1(db))) })
                })
                put("frame_s", Protocol.num((hop.toDouble() / rate * 1000).roundToInt() / 1000.0))
                put("level_db", JsonArray(levels.map { Protocol.num(it) }))
                put("freq_hz", JsonArray(freqs.map { if (it == null) kotlinx.serialization.json.JsonNull else JsonPrimitive(it.toInt()) }))
                put("tones", buildJsonArray { for (t in tones(levels, freqs, hop.toDouble() / rate)) add(t) })
                put("spectrogram", "time left to right (0 to ${"%.2f".format(java.util.Locale.ROOT, duration)} s), frequency bottom to top (0 to ${rate / 2} Hz, a dotted line every ${Spectrum.gridHz(rate)} Hz), brighter is louder; freq_hz is null where there is no clear tone")
            }
        }

        /** Stretches of at least 3 steps where one clear tone holds its frequency: beeps, tones, a hum. */
        fun tones(levels: List<Double>, freqs: List<Double?>, frameS: Double): List<JsonObject> {
            val out = mutableListOf<JsonObject>()
            var start = -1
            var f0 = 0.0
            fun close(end: Int) {
                if (start >= 0 && end - start >= 3 && out.size < 100) {
                    val seg = (start until end)
                    out += buildJsonObject {
                        put("start_s", Protocol.num((start * frameS * 1000).roundToInt() / 1000.0))
                        put("end_s", Protocol.num((end * frameS * 1000).roundToInt() / 1000.0))
                        put("hz", seg.mapNotNull { freqs[it] }.sorted().let { it[it.size / 2] }.roundToInt())
                        put("db", Protocol.num(round1(seg.maxOf { levels[it] })))
                    }
                }
                start = -1
            }
            for (k in freqs.indices) {
                val f = freqs[k]
                if (f != null && start >= 0 && kotlin.math.abs(f - f0) <= max(20.0, f0 * 0.03)) continue
                close(k)
                if (f != null) { start = k; f0 = f }
            }
            close(freqs.size)
            return out
        }
    }
}

/** Compares the two channels of a stereo recording: two microphones, or the same sound twice? */
object Stereo {
    /** The delays tried: ±1 ms, more than sound needs from one end of a phone to the other (about 0.5 ms). */
    const val MAX_DELAY_S = 0.001
    /** Channels that differ by less than this share of their level count as the same sound. */
    const val SAME = 0.05
    /** The verdict for two microphones. */
    const val TWO = "two different channels"

    /** The louder channel of [s] (left, right, left, ...) by itself. */
    fun louder(s: ShortArray): ShortArray {
        val (l, r) = List(2) { c -> ShortArray(s.size / 2) { s[2 * it + c] } }
        return if (MicrophoneDriver.rms(r, 0, r.size) > MicrophoneDriver.rms(l, 0, l.size)) r else l
    }

    /** [s]: left, right, left, ... `delay_us`: how much later the right channel hears the sound. */
    fun compare(s: ShortArray, rate: Int): JsonObject {
        val n = s.size / 2
        if (n == 0) throw ActionException("the microphone gave no sound")
        val l = DoubleArray(n) { s[2 * it] / 32768.0 }
        val r = DoubleArray(n) { s[2 * it + 1] / 32768.0 }
        val ml = l.average(); val mr = r.average()
        for (i in 0 until n) { l[i] -= ml; r[i] -= mr }
        fun rms(v: DoubleArray) = sqrt(v.sumOf { it * it } / n)
        val el = rms(l); val er = rms(r)
        val diff = sqrt((0 until n).sumOf { (l[it] - r[it]) * (l[it] - r[it]) } / n)
        val identical = (0 until n).all { s[2 * it] == s[2 * it + 1] }
        var best = 0.0; var lag = 0
        if (el > 0 && er > 0) {
            val m = min(n - 1, (rate * MAX_DELAY_S).toInt())
            for (k in 0..m) for (d in if (k == 0) intArrayOf(0) else intArrayOf(k, -k)) {
                var sum = 0.0
                for (i in max(0, -d) until min(n, n - d)) sum += l[i] * r[i + d]
                val c = sum / (n * el * er)
                if (c > best) { best = c; lag = d }
            }
        }
        val verdict = when {
            el == 0.0 && er == 0.0 -> "silence"
            el == 0.0 || er == 0.0 -> "one channel is silent"
            identical -> "the same sound on both channels"
            diff < SAME * max(el, er) -> "almost the same sound on both channels"
            else -> TWO
        }
        fun db(v: Double) = Protocol.num((MicrophoneDriver.dbfs(v) * 10).roundToInt() / 10.0)
        return buildJsonObject {
            put("verdict", verdict)
            put("left_dbfs", db(el)); put("right_dbfs", db(er)); put("difference_dbfs", db(diff))
            put("alike", Protocol.num((best * 1000).roundToInt() / 1000.0))
            put("delay_us", (lag * 1e6 / rate).roundToInt())
        }
    }
}

/** FFTs for the microphone: the loudest frequency, spectral peaks, a spectrogram picture. */
object Spectrum {
    /** About 32 ms per FFT, a power of two. */
    fun fftSize(rate: Int): Int {
        var n = 256
        while (n < rate * 0.032) n *= 2
        return n
    }

    /** In-place radix-2 FFT; re.size must be a power of two. */
    fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k; val b = a + len / 2
                    val xr = re[b] * cr - im[b] * ci
                    val xi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - xr; im[b] = im[a] - xi
                    re[a] += xr; im[a] += xi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr; cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** Power per bin (dB re full scale) of [n] samples from [from], Hann window, zero-padded at the end. */
    fun powerDb(s: ShortArray, from: Int, n: Int): DoubleArray {
        val re = DoubleArray(n); val im = DoubleArray(n)
        for (k in 0 until n) {
            val i = from + k
            if (i >= s.size) break
            re[k] = s[i] / 32768.0 * (0.5 - 0.5 * cos(2 * PI * k / (n - 1)))
        }
        fft(re, im)
        val out = DoubleArray(n / 2)
        for (k in 0 until n / 2) {
            val mag = sqrt(re[k] * re[k] + im[k] * im[k]) * 4.0 / n // Hann: a full-scale sine reads about 0 dB
            out[k] = if (mag <= 1e-7) -140.0 else 20 * log10(mag)
        }
        return out
    }

    /** The loudest frequency (Hz) of one FFT window, or null in near silence; DC is left out. */
    fun loudestFrequency(s: ShortArray, rate: Int, from: Int = 0, n: Int = fftSize(rate)): Double? {
        val p = powerDb(s, from, n)
        var best = 2
        for (k in 2 until p.size - 1) if (p[k] > p[best]) best = k
        if (p[best] < -80) return null
        // parabolic interpolation between the neighbouring bins
        val a = p[best - 1]; val b = p[best]; val c = p[min(p.size - 1, best + 1)]
        val d = a - 2 * b + c
        val shift = if (d != 0.0) (0.5 * (a - c) / d).coerceIn(-0.5, 0.5) else 0.0
        return (best + shift) * rate / n
    }

    /**
     * The tone of one FFT window: its frequency (Hz) and how much of the energy is in that one peak
     * (0..1), or null where there is no clear tone (silence, noise, a click). DC is left out.
     */
    fun tone(s: ShortArray, rate: Int, from: Int = 0, n: Int = fftSize(rate), minShare: Double = 0.4): Pair<Double, Double>? {
        val p = powerDb(s, from, n)
        val lin = DoubleArray(p.size) { if (it < 2) 0.0 else Math.pow(10.0, p[it] / 10) }
        var best = 2
        for (k in 2 until p.size - 1) if (p[k] > p[best]) best = k
        if (p[best] < -70) return null
        val total = lin.sum()
        var peak = 0.0
        for (k in max(2, best - 3)..min(p.size - 1, best + 3)) peak += lin[k]
        val share = if (total > 0) peak / total else 0.0
        if (share < minShare) return null
        val a = p[best - 1]; val b = p[best]; val c = p[min(p.size - 1, best + 1)]
        val d = a - 2 * b + c
        val shift = if (d != 0.0) (0.5 * (a - c) / d).coerceIn(-0.5, 0.5) else 0.0
        return (best + shift) * rate / n to share
    }

    /** The [count] strongest peaks (Hz, dB) of the averaged spectrum, strongest first, at least 3 bins apart. */
    fun peaks(s: ShortArray, rate: Int, count: Int): List<Pair<Double, Double>> {
        val n = fftSize(rate)
        val sum = DoubleArray(n / 2)
        var frames = 0
        var i = 0
        while (i < s.size && frames < 2000) {
            val p = powerDb(s, i, n)
            for (k in p.indices) sum[k] += Math.pow(10.0, p[k] / 10)
            frames++
            i += n / 2
        }
        if (frames == 0) return emptyList()
        val avg = DoubleArray(sum.size) { 10 * log10(max(1e-14, sum[it] / frames)) }
        val cand = (2 until avg.size - 1).filter { avg[it] >= avg[it - 1] && avg[it] >= avg[it + 1] && avg[it] > -90 }.sortedByDescending { avg[it] }
        val picked = mutableListOf<Int>()
        for (k in cand) {
            if (picked.none { kotlin.math.abs(it - k) < 3 }) picked += k
            if (picked.size >= count) break
        }
        return picked.map { k -> k.toDouble() * rate / n to avg[k] }
    }

    /** Spacing of the picture's frequency lines. */
    fun gridHz(rate: Int): Int = when {
        rate / 2 <= 4000 -> 500
        rate / 2 <= 11025 -> 1000
        else -> 2000
    }

    /** A spectrogram: time left to right, 0 Hz at the bottom, -100 dB black to 0 dB white. */
    fun spectrogram(s: ShortArray, rate: Int, height: Int = 200): ByteArray {
        val n = fftSize(rate)
        val columns = max(1, min(MicrophoneDriver.MAX_FRAMES, s.size / (n / 4).coerceAtLeast(1)))
        val step = s.size.toDouble() / columns
        val colW = max(1, 400 / columns) // short recordings are stretched to a readable width
        val w = columns * colW
        val px = ByteArray(w * height * 3)
        val bins = n / 2
        val grid = gridHz(rate)
        for (c in 0 until columns) {
            val p = powerDb(s, (c * step).toInt(), n)
            for (y in 0 until height) {
                val f0 = (height - 1 - y).toDouble() / height * bins
                val f1 = (height - y).toDouble() / height * bins
                var db = -140.0
                for (k in f0.toInt()..min(bins - 1, max(f0.toInt(), f1.toInt() - 1))) db = max(db, p[k])
                val rgb = color(((db + 100) / 100).coerceIn(0.0, 1.0))
                val hz0 = f0 * rate / n; val hz1 = f1 * rate / n
                val line = (hz0 / grid).toInt() != (hz1 / grid).toInt() && hz0 > 0
                for (x in c * colW until (c + 1) * colW) {
                    val o = (y * w + x) * 3
                    if (line && x % 4 < 2) { // a dotted grey line, lighter than quiet parts, darker than loud ones
                        for (ch in 0..2) px[o + ch] = ((rgb[ch] + 170) / 2).toByte()
                    } else { px[o] = rgb[0].toByte(); px[o + 1] = rgb[1].toByte(); px[o + 2] = rgb[2].toByte() }
                }
            }
        }
        return Png.rgb(w, height, px)
    }

    /** Black, blue, magenta, orange, yellow, white. */
    private fun color(v: Double): IntArray {
        val stops = arrayOf(intArrayOf(0, 0, 0), intArrayOf(20, 20, 120), intArrayOf(140, 30, 140), intArrayOf(230, 100, 30), intArrayOf(250, 220, 60), intArrayOf(255, 255, 255))
        val x = v * (stops.size - 1)
        val i = min(stops.size - 2, x.toInt())
        val t = x - i
        return IntArray(3) { (stops[i][it] + (stops[i + 1][it] - stops[i][it]) * t).roundToInt() }
    }
}

/** A generated test sound: 0.2 s beeps of [toneHz] every 0.5 s over quiet noise (tests, and a microphone without hardware). */
class SimAudioSource(private val toneHz: Double = 1000.0) : AudioSource {
    override val backend = "sim"
    private val rnd = java.util.Random(1)

    override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray {
        val n = (seconds * rate).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) {
            if (i % (rate / 10) == 0 && shouldStop()) return out.copyOf(i)
            val t = i.toDouble() / rate
            val beep = (t % 0.5) < 0.2
            val v = (if (beep) 0.5 * sin(2 * PI * toneHz * t) else 0.0) + 0.003 * rnd.nextGaussian()
            out[i] = (v * 32767).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    /** Without end and in real time: the same beeps, continuing from piece to piece. */
    override suspend fun stream(rate: Int, shouldStop: () -> Boolean, chunk: (ShortArray, Int) -> Unit) {
        val t0 = System.nanoTime()
        val buf = ShortArray(rate / 50) // 20 ms
        var n = 0L
        while (!shouldStop()) {
            for (i in buf.indices) {
                val t = (n + i).toDouble() / rate
                val beep = (t % 0.5) < 0.2
                val v = (if (beep) 0.5 * sin(2 * PI * toneHz * t) else 0.0) + 0.003 * rnd.nextGaussian()
                buf[i] = (v * 32767).roundToInt().coerceIn(-32767, 32767).toShort()
            }
            n += buf.size
            val ahead = n * 1000 / rate - (System.nanoTime() - t0) / 1_000_000
            if (ahead > 0) kotlinx.coroutines.delay(ahead)
            chunk(buf, buf.size)
        }
    }
}
