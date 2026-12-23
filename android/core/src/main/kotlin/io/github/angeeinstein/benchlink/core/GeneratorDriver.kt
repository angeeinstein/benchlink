package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Where the signal goes: the phone's headset jack or speaker in the app (Android's AudioTrack), or nowhere (tests). Stereo, 16-bit. */
interface AudioSink {
    /** "android" or "sim". */
    val backend: String
    val model: String? get() = null

    /**
     * Plays [seconds] at [rate] Hz: [fill] puts the next frames into a buffer (left, right, left, ...)
     * and returns how many frames it filled (fewer: the end). Ends early once [shouldStop] says so.
     * [output]: "default" (where the phone sends media) or "speaker" (the phone's own, where it can).
     * [onRoute] is told where the sound really goes, once it plays and whenever that changes.
     */
    suspend fun play(rate: Int, seconds: Double, output: String, onRoute: (String) -> Unit, fill: (ShortArray) -> Int, shouldStop: () -> Boolean)

    /** Where a sound would go now ("headset", "usb", "bluetooth", "speaker", ...), where known. */
    fun route(): String? = null

    /** The phone's media volume in %, which scales every level (the owner sets it). */
    fun volumePercent(): Int? = null
}

/**
 * The waveforms a generator plays: [wave] at a frequency that may change over time ([freqAt]),
 * [level] of full scale (0..1), on the left, right or both channels. Fills interleaved stereo frames.
 */
class Tone(
    private val wave: String,
    private val level: Double,
    private val channel: String,
    private val rate: Int,
    private val seconds: Double,
    private val freqAt: (Double) -> Double,
    /** Silence at the start (seconds), e.g. before a measurement. */
    private val lead: Double = 0.0,
    private val seed: Long = 1,
    /** Gain over time after [lead] (0..1): pauses within the signal, with their own fades. */
    private val gainAt: (Double) -> Double = { 1.0 },
) {
    private var n = 0L
    private var phase = 0.0
    private val total = (seconds * rate).toLong()
    private val random = java.util.Random(seed)

    fun fill(buf: ShortArray): Int {
        val frames = buf.size / 2
        var i = 0
        while (i < frames && n < total) {
            val t = n.toDouble() / rate
            val v = if (t < lead) 0.0 else gainAt(t - lead) * run {
                val f = freqAt(t - lead)
                phase += 2 * PI * f / rate
                if (phase > 2 * PI) phase -= 2 * PI * kotlin.math.floor(phase / (2 * PI))
                when (wave) {
                    "square" -> if (sin(phase) >= 0) 1.0 else -1.0
                    "triangle" -> 2 / PI * asin(sin(phase))
                    "noise" -> random.nextDouble() * 2 - 1
                    else -> sin(phase)
                }
            }
            // a short fade in and out: no click at the ends
            val edge = minOf(1.0, (t - lead).coerceAtLeast(0.0) / 0.005, (total - n).toDouble() / rate / 0.005)
            val s = (v * level * edge * 32767).toInt().coerceIn(-32768, 32767).toShort()
            buf[2 * i] = if (channel != "right") s else 0
            buf[2 * i + 1] = if (channel != "left") s else 0
            n++
            i++
        }
        return i
    }

    companion object {
        val WAVES = listOf("sine", "square", "triangle", "noise")
        val CHANNELS = listOf("both", "left", "right")

        /** A sweep from [f1] to [f2] over [seconds]: logarithmic (each octave as long) or linear. */
        fun sweep(f1: Double, f2: Double, seconds: Double, log: Boolean): (Double) -> Double =
            if (log) { t -> f1 * (f2 / f1).pow((t / seconds).coerceIn(0.0, 1.0)) }
            else { t -> f1 + (f2 - f1) * (t / seconds).coerceIn(0.0, 1.0) }

        /** 1 within [from]..[to] (seconds) with 5 ms fades at both ends, 0 outside. */
        fun burst(t: Double, from: Double, to: Double): Double =
            if (t < from || t >= to) 0.0 else minOf(1.0, (t - from) / 0.005, (to - t) / 0.005)

        /** Steps through [freqs], [dwell] seconds each. */
        fun steps(freqs: List<Double>, dwell: Double): (Double) -> Double = { t -> freqs[(t / dwell).toInt().coerceIn(0, freqs.size - 1)] }

        /** [n] frequencies from [f1] to [f2], equally spaced on a log scale. */
        fun logSpaced(f1: Double, f2: Double, n: Int): List<Double> =
            if (n < 2) listOf(f1) else List(n) { i -> f1 * (f2 / f1).pow(i.toDouble() / (n - 1)) }

        /**
         * The amplitude (0..1 of full scale) of [f] in [x] from [from] for [len] samples (Goertzel,
         * with a Hann window so neighbouring tones and the window's edges do not leak in).
         */
        fun amplitude(x: ShortArray, from: Int, len: Int, f: Double, rate: Int): Double {
            val start = from.coerceIn(0, x.size)
            val n = minOf(len, x.size - start)
            if (n < 16) return 0.0
            val w = 2 * PI * f / rate
            val c = 2 * cos(w)
            var s1 = 0.0
            var s2 = 0.0
            var wsum = 0.0
            for (i in 0 until n) {
                val win = 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
                wsum += win
                val s0 = x[start + i] / 32768.0 * win + c * s1 - s2
                s2 = s1
                s1 = s0
            }
            val power = s1 * s1 + s2 * s2 - c * s1 * s2
            return 2 * sqrt(max(0.0, power)) / wsum
        }

        fun db(a: Double) = if (a <= 1e-9) -180.0 else 20 * log10(a)
    }
}

/**
 * Signal output (the phone's headset jack, or its speaker): tones, sweeps and noise, e.g. into an
 * audio circuit, a filter or a speaker under test. With the microphone shared too, also the frequency
 * response: a tone at each frequency out, the microphone input (the headset jack's, when a headset
 * cable is in) measured at that frequency.
 *
 * The level is a share of full scale; what that is in volts depends on the phone and its media volume
 * (a headset output gives about 0.5 to 1 V peak at full volume). The output is AC: no DC.
 */
class GeneratorDriver(
    deviceId: String,
    config: DeviceConfig,
    private val sink: AudioSink,
    /** The microphone, when the phone shares it too: for frequency_response. */
    private val input: AudioSource? = null,
    /** Shared with the phone's microphone driver: one recording at a time. */
    private val micLock: MicrophoneLock = MicrophoneLock(),
) : Driver(deviceId, config) {
    override val vendor = "benchlink"
    override val model: String = config.str("model") ?: sink.model ?: if (sink.backend == "sim") "Simulated signal output" else "Signal output"
    override val kind = "generator"
    override val category: String get() = "generator"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() } ?: DESCRIPTION
    override val traits = listOf("audio_out/1")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** Guards [job], [stopFlag] and [playing] while they change (a new tone against a stop). */
    private val control = Mutex()
    private var job: Job? = null
    @Volatile private var stopFlag = AtomicBoolean(false)
    @Volatile private var playing: JsonObject? = null
    /** Where the sound that plays goes (or went, the last one). */
    @Volatile private var routed: String? = null

    init {
        val levelP = buildJsonObject { put("type", "number"); put("minimum", 0); put("maximum", 1); put("description", "share of full scale (default 0.5); the phone's media volume scales it too") }
        val channelP = buildJsonObject { put("type", "string"); put("enum", JsonArray(Tone.CHANNELS.map { JsonPrimitive(it) })); put("description", "default both") }
        val outputP = buildJsonObject {
            put("type", "string"); put("enum", JsonArray(OUTPUTS.map { JsonPrimitive(it) }))
            put("description", "default: where the phone sends media now (headset jack, USB, Bluetooth, the car, else its speaker); speaker: the phone's own speaker (Android 6 or newer)")
        }
        val secondsP = buildJsonObject { put("type", "number"); put("minimum", 0.1); put("maximum", MAX_S); put("description", "how long (default 10); plays on in the background, stop ends it") }
        action(ActionSpec(
            "play",
            "Play a tone (sine, square, triangle) or noise from the phone's headset jack (or speaker) in the background " +
                "for seconds, e.g. into an audio circuit; a new play or sweep replaces it, stop ends it. AC only. route in the " +
                "answer says where the sound really goes (Bluetooth or a car take it over), and a warning if the volume is 0.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("waveform") { put("type", "string"); put("enum", JsonArray(Tone.WAVES.map { JsonPrimitive(it) })); put("description", "default sine") }
                    putJsonObject("frequency_hz") { put("type", "number"); put("minimum", 10); put("maximum", 22000); put("description", "default 1000 (not for noise)") }
                    put("level", levelP); put("channel", channelP); put("seconds", secondsP); put("output", outputP)
                }
                put("additionalProperties", false)
            },
            mutating = true,
            category = "generator",
            ui = group(),
        )) { a ->
            val wave = a.strOrNull("waveform") ?: "sine"
            if (wave !in Tone.WAVES) throw ActionException("waveform must be one of ${Tone.WAVES}")
            val f = (a.num("frequency_hz") ?: 1000.0).coerceIn(10.0, 22000.0)
            val (level, channel, seconds) = common(a)
            start(Tone(wave, level, channel, RATE, seconds, { f }), seconds, output(a), buildJsonObject {
                put("waveform", wave); if (wave != "noise") put("frequency_hz", f); put("level", level); put("channel", channel)
            })
        }
        action(ActionSpec(
            "sweep",
            "Play a sine that glides from from_hz to to_hz over seconds (logarithmic by default: each octave as long), in the background.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("from_hz") { put("type", "number"); put("minimum", 10); put("maximum", 22000); put("description", "default 20") }
                    putJsonObject("to_hz") { put("type", "number"); put("minimum", 10); put("maximum", 22000); put("description", "default 20000") }
                    putJsonObject("log") { put("type", "boolean"); put("description", "logarithmic (default true) or linear") }
                    put("level", levelP); put("channel", channelP); put("seconds", secondsP); put("output", outputP)
                }
                put("additionalProperties", false)
            },
            mutating = true,
            category = "generator",
            ui = group(),
        )) { a ->
            val f1 = (a.num("from_hz") ?: 20.0).coerceIn(10.0, 22000.0)
            val f2 = (a.num("to_hz") ?: 20000.0).coerceIn(10.0, 22000.0)
            val log = (a["log"] as? JsonPrimitive)?.content != "false"
            val (level, channel, seconds) = common(a)
            start(Tone("sine", level, channel, RATE, seconds, Tone.sweep(f1, f2, seconds, log)), seconds, output(a), buildJsonObject {
                put("sweep", true); put("from_hz", f1); put("to_hz", f2); put("log", log); put("level", level); put("channel", channel)
            })
        }
        action(ActionSpec("stop", "Stop the signal output.", mutating = true, category = "generator", ui = group())) {
            buildJsonObject { put("stopped", stopNow()) }
        }
        if (input != null) action(ActionSpec(
            "frequency_response",
            "Measure an audio circuit's frequency response: plays a short marker tone and then a tone at each of points " +
                "frequencies (log spaced) out of the headset jack while the microphone input (the headset jack's, with a " +
                "headset cable) records; returns the level at each frequency in dBFS and relative to the loudest, and the " +
                "latency. Takes about points × 0.3 s + 1.5 s. It records (the microphone's access applies) and plays (a " +
                "read-only device refuses it). Without cables it measures speaker and microphone in the room.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("from_hz") { put("type", "number"); put("minimum", 20); put("maximum", 20000); put("description", "default 50") }
                    putJsonObject("to_hz") { put("type", "number"); put("minimum", 20); put("maximum", 20000); put("description", "default 15000") }
                    putJsonObject("points") { put("type", "integer"); put("minimum", 3); put("maximum", 60); put("description", "default 24") }
                    put("level", levelP); put("channel", channelP); put("output", outputP)
                }
                put("additionalProperties", false)
            },
            mutating = true,
            history = true,
            access = "explicit",
            accessMin = "normal",
            category = "microphone",
            ui = group(),
        )) { a -> frequencyResponse(a) }
        action(ActionSpec("get_info", "What the signal output plays now, where the sound goes (headset, speaker) and the phone's media volume.", ui = group())) {
            buildJsonObject {
                put("backend", sink.backend)
                put("sample_rate", RATE)
                put("playing", if (job?.isActive == true) playing ?: JsonNull else JsonNull)
                put("route", (if (job?.isActive == true) routed else null) ?: sink.route())
                put("media_volume_percent", sink.volumePercent())
                put("frequency_response", input != null)
            }
        }
        action(ActionSpec("emergency_stop", "Stops the signal output (and a frequency response being measured).", mutating = true)) {
            if (stopNow()) "the signal output was stopped" else "nothing was playing"
        }
    }

    // a frequency response listens; a tone alone is no recording
    override suspend fun stopRecording(): String? = if (listening && stopNow()) "the frequency response" else null

    /** Stops what plays; true if something did. */
    private suspend fun stopNow(): Boolean {
        val flag = stopFlag
        val was = playing != null && !flag.get()
        flag.set(true)
        control.withLock { stopLocked() }
        return was
    }

    private fun group() = buildJsonObject { put("group", "Signal output") }

    private fun common(a: JsonObject): Triple<Double, String, Double> {
        val level = (a.num("level") ?: 0.5).coerceIn(0.0, 1.0)
        val channel = a.strOrNull("channel") ?: "both"
        if (channel !in Tone.CHANNELS) throw ActionException("channel must be one of ${Tone.CHANNELS}")
        val seconds = (a.num("seconds") ?: 10.0).coerceIn(0.1, MAX_S)
        return Triple(level, channel, seconds)
    }

    private fun output(a: JsonObject): String {
        val o = a.strOrNull("output") ?: "default"
        if (o !in OUTPUTS) throw ActionException("output must be one of $OUTPUTS")
        return o
    }

    /** Why nobody (and no microphone) may hear what plays: the volume at 0, or another output than asked for; null: nothing known. */
    private fun outputWarning(output: String, route: String?, volume: Int?): String? = listOfNotNull(
        if (volume == 0) "the phone's media volume is 0: nothing can be heard (the owner sets it on the phone)" else null,
        if (output == "speaker" && route != null && route != "speaker") "the sound goes to '$route', not to the phone's speaker: Android did not follow the request" else null,
        if (route?.startsWith("remote") == true) "another app takes the phone's sound (Android Auto in a car, screen casting or recording): it may not be heard here" else null,
    ).joinToString("; ").ifEmpty { null }

    private suspend fun start(tone: Tone, seconds: Double, output: String, desc: JsonObject): JsonObject = control.withLock {
        stopLocked()
        val flag = AtomicBoolean(false)
        stopFlag = flag
        playing = desc
        routed = null
        // the answer waits for the sound to begin: where it goes, or why it does not play
        val began = CompletableDeferred<String?>()
        job = scope.launch {
            try {
                sink.play(RATE, seconds, output, { r -> if (stopFlag === flag) routed = r; began.complete(r) }, tone::fill) { flag.get() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                began.completeExceptionally(e)
                Log.w("benchlink.$deviceId", "signal output: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                if (stopFlag === flag) playing = null
                began.complete(null)
            }
        }
        val route = try {
            withTimeoutOrNull(ROUTE_WAIT_MS) { began.await() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ActionException("signal output: ${e.message ?: e.javaClass.simpleName}")
        }
        val volume = sink.volumePercent()
        val warning = outputWarning(output, route, volume)
        JsonObject(desc + buildJsonObject {
            put("playing", true); put("seconds", seconds)
            put("route", route); put("media_volume_percent", volume)
            if (warning != null) put("warning", warning)
        })
    }

    private suspend fun stopOutput() {
        stopFlag.set(true) // at once, also while a new tone is being set up: a measurement waits for nothing
        control.withLock { stopLocked() }
    }

    private suspend fun stopLocked() {
        stopFlag.set(true)
        job?.cancelAndJoin()
        job = null
        playing = null
    }

    /** A frequency response is being measured (with the microphone). */
    @Volatile private var listening = false

    private suspend fun frequencyResponse(a: JsonObject): JsonObject = try { listening = true; response(a) } finally { listening = false }

    private suspend fun response(a: JsonObject): JsonObject {
        val mic = input ?: throw ActionException("frequency_response needs the microphone shared too")
        val output = output(a)
        var silenced = false
        var route: String? = null
        val f1 = (a.num("from_hz") ?: 50.0).coerceIn(20.0, 20000.0)
        val f2 = (a.num("to_hz") ?: 15000.0).coerceIn(20.0, 20000.0)
        val points = (a.num("points")?.toInt() ?: 24).coerceIn(3, 60)
        val level = (a.num("level") ?: 0.5).coerceIn(0.0, 1.0)
        val channel = a.strOrNull("channel") ?: "both"
        if (channel !in Tone.CHANNELS) throw ActionException("channel must be one of ${Tone.CHANNELS}")
        val recRate = if (mic.supportsRate(RATE)) RATE else 44100
        val freqs = Tone.logSpaced(f1, f2, points)
        // a marker in the middle of the range (where the circuit passes) shows where the tones begin
        val marker = sqrt(f1 * f2)
        val total = LEAD + STEPS_AT + points * DWELL + TAIL
        val steps = Tone.steps(freqs, DWELL)
        val tone = Tone(
            "sine", level, channel, RATE, total - TAIL,
            { t -> if (t < STEPS_AT) marker else steps(t - STEPS_AT) },
            lead = LEAD,
            gainAt = { t -> if (t < STEPS_AT) Tone.burst(t, 0.0, MARK) else 1.0 },
        )
        // the measurement is what plays now: stop and emergency_stop end it (tones and recording)
        val flag = AtomicBoolean(false)
        control.withLock {
            stopLocked()
            stopFlag = flag
            playing = buildJsonObject { put("frequency_response", true); put("from_hz", f1); put("to_hz", f2); put("points", points) }
        }
        // out and in at once: the recording starts first and runs a little longer
        val rec = try {
            micLock.use("a frequency response") {
                if (flag.get()) throw ActionException("the frequency response was stopped (an emergency stop, stop, or somebody at the phone)")
                coroutineScope {
                    val r = async(Dispatchers.Default) { mic.recordRaw(total, recRate) { flag.get() }.also { silenced = mic.silenced == true } }
                    delay(50)
                    launch(Dispatchers.Default) { sink.play(RATE, total - TAIL, output, { route = it }, tone::fill) { flag.get() } }
                    r.await()
                }
            }
        } finally {
            // under the lock: a play that started meanwhile keeps its state
            withContext(NonCancellable) { control.withLock { if (stopFlag === flag) playing = null } }
        }
        if (flag.get()) throw ActionException("the frequency response was stopped (an emergency stop, stop, or somebody at the phone)")
        if (rec.size < (recRate * (LEAD + STEPS_AT + DWELL)).toInt()) throw ActionException("the microphone gave too little sound (${rec.size} samples)")
        val latency = latency(rec, recRate, marker)
        val shift = latency ?: 0.0
        val len = ((DWELL - 0.12) * recRate).toInt()
        val out = mutableListOf<Pair<Double, Double>>()
        val floor = mutableListOf<Double>()
        for ((i, f) in freqs.withIndex()) {
            // the middle of each step: the tone has settled, the next has not begun
            val from = ((LEAD + STEPS_AT + i * DWELL + 0.08 + shift) * recRate).toInt()
            out += f to Tone.amplitude(rec, from, len, f, recRate)
            // the input without the tone, over a window as long (the same noise bandwidth)
            floor += Tone.amplitude(rec, (0.02 * recRate).toInt(), len, f, recRate)
        }
        val top = out.maxOf { it.second }.coerceAtLeast(1e-9)
        return buildJsonObject {
            putJsonArray("points") {
                for ((i, p) in out.withIndex()) add(buildJsonObject {
                    put("f_hz", Math.round(p.first * 10) / 10.0)
                    put("level_dbfs", round1(Tone.db(p.second)))
                    put("relative_db", round1(Tone.db(p.second / top)))
                    put("noise_dbfs", round1(Tone.db(floor[i])))
                })
            }
            if (latency != null) put("latency_ms", Math.round(latency * 1000.0)) else put("latency_ms", JsonNull)
            put("level", level)
            put("channel", channel)
            put("sample_rate", RATE)
            if (recRate != RATE) put("input_sample_rate", recRate)
            put("route", route)
            val volume = sink.volumePercent()
            put("media_volume_percent", volume)
            for ((k, v) in SilenceFinder().apply { add(0.0, 1.0 / recRate, rec) }.json(silenced)) put(k, v)
            outputWarning(output, route, volume)?.let { put("output_warning", it) }
            if (latency == null) put("warning", "the marker tone (${marker.roundToInt()} Hz) was not found in the input: is the cable in, the media volume up and the circuit passing it? The levels assume no latency and may be wrong.")
            put("note", "relative_db: against the loudest frequency. The phone's own output and input are part of what is measured: use a headset cable for a circuit; noise_dbfs is the input without the tone.")
        }
    }

    private fun round1(v: Double) = Math.round(v * 10) / 10.0

    /**
     * When the marker tone starts in the recording, in seconds after [LEAD] (the latency of output and
     * input; below 0 when the recording began late); null where it is not clearly above the noise.
     */
    private fun latency(x: ShortArray, rate: Int, marker: Double): Double? {
        val win = (maxOf(0.01, 3 / marker).coerceAtMost(0.04) * rate).toInt()
        val hop = rate / 1000
        // the noise in windows as long as the search's, at their loudest, before the marker can be there
        var noise = 0.0
        var q = (0.02 * rate).toInt()
        while (q + win <= ((LEAD - 0.18) * rate).toInt()) { noise = max(noise, Tone.amplitude(x, q, win, marker, rate)); q += win / 2 }
        val from = ((LEAD - 0.15) * rate).toInt() - win / 2
        val to = ((LEAD + MAX_LATENCY) * rate).toInt()
        val amps = ArrayList<Pair<Int, Double>>()
        var p = from
        while (p <= to && p + win <= x.size) {
            amps += p to Tone.amplitude(x, p, win, marker, rate)
            p += hop
        }
        val peak = amps.maxOfOrNull { it.second } ?: return null
        if (peak < 3e-4 || peak < 4 * noise) return null
        // half the peak, and clearly above any noise window: noise ahead of the marker does not count
        val threshold = max(peak / 2, 2 * noise)
        val first = amps.first { it.second >= threshold }.first
        return (first + win / 2.0) / rate - LEAD
    }

    override suspend fun close() {
        stopOutput()
        scope.cancel()
    }

    companion object {
        const val RATE = 48000
        const val MAX_S = 600.0
        val OUTPUTS = listOf("default", "speaker")
        /** How long play waits to hear where the sound goes. */
        private const val ROUTE_WAIT_MS = 1500L
        private const val LEAD = 0.4
        /** The marker tone after LEAD, then silence until the steps begin (longer than any latency searched). */
        private const val MARK = 0.05
        private const val STEPS_AT = 0.35
        private const val MAX_LATENCY = 0.28
        private const val DWELL = 0.3
        private const val TAIL = 0.6
        const val DESCRIPTION = "A signal output (the phone's headset jack): tones, sweeps and noise for audio circuits; with the microphone, their frequency response."
    }
}

/** Plays nowhere, as fast as a real output (tests and the dashboard without a phone); keeps what it played. */
class SimAudioSink : AudioSink {
    override val backend = "sim"
    @Volatile var played: ShortArray = ShortArray(0)
    /** What the simulated phone is connected to, and its media volume. */
    @Volatile var connected = "headset"
    @Volatile var volume = 100
    override fun route() = connected
    override fun volumePercent() = volume

    override suspend fun play(rate: Int, seconds: Double, output: String, onRoute: (String) -> Unit, fill: (ShortArray) -> Int, shouldStop: () -> Boolean) {
        val out = java.io.ByteArrayOutputStream()
        val buf = ShortArray(2 * 1024)
        var frames = 0L
        val total = (seconds * rate).toLong()
        onRoute(if (output == "speaker") "speaker" else connected)
        try {
            while (frames < total && !shouldStop()) {
                val n = fill(buf)
                if (n == 0) break
                for (i in 0 until 2 * n) { out.write(buf[i].toInt() and 0xff); out.write(buf[i].toInt() shr 8 and 0xff) }
                frames += n
                delay((n * 1000L / rate).coerceAtLeast(1))
            }
        } finally {
            // also when stopped: what was played up to then
            val b = out.toByteArray()
            played = ShortArray(b.size / 2) { ((b[2 * it].toInt() and 0xff) or (b[2 * it + 1].toInt() shl 8)).toShort() }
        }
    }
}
