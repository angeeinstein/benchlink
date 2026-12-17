package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Rigol MHO900 series oscilloscope (driver `rigol_mho`): the same actions, arguments and results as
 * the Python driver (agent/benchlink_agent/drivers/rigol_mho.py), so Claude sees the same device
 * whichever agent runs it. Only the SCPI port is used.
 */
class RigolDriver(deviceId: String, config: DeviceConfig) : ScpiDriver(deviceId, config) {
    override val vendor: String = config.str("vendor")?.takeIf { it.isNotEmpty() } ?: "RIGOL"
    override val model: String = config.str("model")?.takeIf { it.isNotEmpty() } ?: "MHO900 series"
    override val kind: String = config.str("kind")?.takeIf { it.isNotEmpty() } ?: "oscilloscope"
    override val defaultDescription = "Rigol MHO900 series oscilloscope (12-bit, 4 channels)."
    // its web control serves the screen as H.264 at /ws/display and takes taps at /ws/control
    override val remoteScreenSize: Pair<Int, Int> = 1024 to 600

    private val channels = options.num("channels")?.toInt() ?: 4
    private val littleEndian = (options.strOrNull("word_byteorder") ?: "little") == "little"
    private val rawMaxPoints = options.num("raw_max_points")?.toInt() ?: 1_000_000
    private val rawWindowPoints = options.num("raw_window_points")?.toInt() ?: 250_000
    private val csvMaxBytes = options.num("csv_max_bytes")?.toInt() ?: 100_000
    private val screenshotTimeoutS = options.num("screenshot_timeout_s") ?: 10.0
    private val estop: List<String> = if ("emergency_stop_commands" in options) emergencyStopCommands else DEFAULT_ESTOP

    init {
        // replaces the generic one: the MHO900's generator outputs off unless configured otherwise
        action(ActionSpec("emergency_stop", "Put the instrument into its safe state (configured command list). Bypasses the queue.", mutating = true)) {
            if (estop.isEmpty()) "No emergency stop commands are configured for this device; nothing was sent."
            else runEmergencyCommands(estop)
        }
        action(ActionSpec("screenshot", "Capture the current screen as a PNG image.")) {
            val data = try {
                scpiClient.queryBlock(":DISPlay:DATA? PNG", screenshotTimeoutS)
            } catch (e: ScpiException) {
                throw ActionException("screenshot failed: ${e.message}")
            }
            if (Protocol.sniffImageMime(data) != "image/png") throw ActionException("instrument returned ${data.size} bytes that are not a PNG")
            listOf(Protocol.image(data, "image/png"))
        }
        action(ActionSpec("run", "Start acquisition (:RUN).", mutating = true)) { simple(":RUN") }
        action(ActionSpec("stop", "Stop acquisition (:STOP). Needed before RAW waveform reads.", mutating = true)) { simple(":STOP") }
        action(ActionSpec("single", "Arm a single acquisition (:SINGle).", mutating = true)) { simple(":SINGle") }
        action(ActionSpec(
            "measure",
            "Read one of the scope's built-in measurements (:MEASure:ITEM?). Returns null if the " +
                "measurement is invalid (e.g. no edges). Delay/phase items need source2.",
            schema(
                "item" to enumOf(MEASURE_ITEMS),
                "source" to enumOf(MEASURE_SOURCES, default = "CHAN1"),
                "source2" to enumOf(MEASURE_SOURCES),
                required = listOf("item"),
            ),
        )) { a ->
            val item = a.str("item")
            val source = a.str("source")
            val source2 = a.strOrNull("source2")
            var cmd = ":MEASure:ITEM? $item,${SCPI_SOURCE[source] ?: source}"
            if (source2 != null) cmd += ",${SCPI_SOURCE[source2] ?: source2}"
            val ans = scpi { queryText(cmd) }
            Protocol.jsonContent(buildJsonObject {
                put("item", item); put("source", source); put("source2", source2?.let { JsonPrimitive(it) } ?: JsonNull)
                put("value", num(ans)); put("raw", ans)
            })
        }
        action(ActionSpec("get_settings", "Compact JSON with timebase, acquisition, trigger and per-channel settings.")) { getSettings() }
        action(ActionSpec(
            "get_waveform",
            "Read a channel's waveform, converted to volts/seconds. Only changes the waveform export " +
                "settings (:WAV:SOUR/MODE/FORM/POIN/STAR/STOP), not the acquisition. mode NORM reads the " +
                "screen (<= 1000 points); RAW reads the acquisition memory and needs the scope stopped. " +
                "output: summary (default; min/max/mean/RMS/Vpp/frequency), decimated (at most max_points " +
                "voltages, default 100: time axis as t0_s plus dt_s, or with more points a min/max " +
                "envelope per bucket of bucket_s) or csv (size-capped).",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("channel", enumOf(CHANNELS, default = "CHAN1"))
                    put("mode", enumOf(listOf("NORM", "RAW"), default = "NORM"))
                    putJsonObject("points") { put("type", "integer"); put("minimum", 1) }
                    putJsonObject("start") { put("type", "integer"); put("minimum", 1); put("default", 1) }
                    put("output", enumOf(listOf("summary", "decimated", "csv"), default = "summary"))
                    putJsonObject("max_points") { put("type", "integer"); put("minimum", 10); put("maximum", 1000); put("default", 100) }
                }
                put("additionalProperties", false)
            },
        )) { a -> getWaveform(a) }
    }

    private suspend fun simple(cmd: String): JsonObject {
        // The MHO934 reports the new trigger status a few hundred ms after the command, so poll
        // briefly until it matches (STOP after :STOP, not STOP after :RUN, changed after :SINGle).
        var status: String
        try {
            val before = scpiClient.queryText(":TRIGger:STATus?").uppercase()
            scpiClient.write(cmd)
            val deadline = System.nanoTime() + 2_000_000_000L
            while (true) {
                status = scpiClient.queryText(":TRIGger:STATus?").uppercase()
                val settled = when (cmd) {
                    ":RUN" -> status != "STOP"
                    ":STOP" -> status == "STOP"
                    else -> status != before
                }
                if (settled || System.nanoTime() >= deadline) break
                delay(100)
            }
        } catch (e: ScpiException) {
            throw ActionException("SCPI error: ${e.message}")
        }
        return Protocol.jsonContent(buildJsonObject { put("sent", cmd); put("trigger_status", status) })
    }

    private suspend fun getSettings(): JsonObject {
        val q = linkedMapOf(
            "timebase_scale_s" to ":TIMebase:MAIN:SCALe?",
            "timebase_offset_s" to ":TIMebase:MAIN:OFFSet?",
            "sample_rate_sa_s" to ":ACQuire:SRATe?",
            "memory_depth" to ":ACQuire:MDEPth?",
            "acquire_type" to ":ACQuire:TYPE?",
        )
        val trig = linkedMapOf(
            "status" to ":TRIGger:STATus?",
            "sweep" to ":TRIGger:SWEep?",
            "mode" to ":TRIGger:MODE?",
            "source" to ":TRIGger:EDGE:SOURce?",
            "level_v" to ":TRIGger:EDGE:LEVel?",
        )
        val errors = mutableListOf<String>()
        val out = scpiClient.locked {
            suspend fun get(cmd: String): JsonElement = try {
                num(queryText(cmd, 2.0))
            } catch (e: ScpiException) {
                errors += "$cmd: ${e.message}"
                JsonNull
            }
            buildMap<String, JsonElement> {
                for ((k, cmd) in q) put(k, get(cmd))
                put("trigger", JsonObject(trig.mapValues { get(it.value) }.let { m -> LinkedHashMap(m) }))
                val chans = LinkedHashMap<String, JsonElement>()
                for (n in 1..channels) {
                    val d = get(":CHANnel$n:DISPlay?")
                    val on = d == JsonPrimitive(1) || (d is JsonPrimitive && d.isString && (d.content == "1" || d.content == "ON"))
                    val ch = LinkedHashMap<String, JsonElement>()
                    ch["display"] = JsonPrimitive(on)
                    if (on) {
                        for ((k, sub) in listOf("scale_v_div" to "SCALe", "offset_v" to "OFFSet", "coupling" to "COUPling", "probe" to "PROBe")) {
                            ch[k] = get(":CHANnel$n:$sub?")
                        }
                    }
                    chans["CHAN$n"] = JsonObject(ch)
                }
                put("channels", JsonObject(chans))
            }
        }
        val result = LinkedHashMap(out)
        if (errors.isNotEmpty()) result["errors"] = JsonArray(errors.map { JsonPrimitive(it) })
        return Protocol.jsonContent(JsonObject(result))
    }

    private suspend fun getWaveform(a: JsonObject): Any {
        val channel = a.str("channel")
        val mode = a.str("mode")
        val points = a.num("points")?.toInt()
        val start = a.num("start")?.toInt() ?: 1
        val output = a.str("output")
        val maxPoints = a.num("max_points")?.toInt() ?: 100
        if (mode == "RAW" && channel.startsWith("MATH")) throw ActionException("MATH channels can only be read in NORM mode")
        val t0 = System.nanoTime()
        lateinit var pre: Waveform.Preamble
        lateinit var raw: IntArray
        var startIndex = 0
        try {
            scpiClient.locked {
                if (mode == "RAW") {
                    val status = queryText(":TRIGger:STATus?").uppercase()
                    if (status != "STOP") {
                        throw ActionException(
                            "RAW mode reads the acquisition memory and needs the scope stopped " +
                                "(trigger status is $status). Call the 'stop' action first.",
                        )
                    }
                }
                write(":WAVeform:SOURce $channel")
                write(":WAVeform:MODE $mode")
                write(":WAVeform:FORMat WORD")
                if (mode == "NORM") {
                    write(":WAVeform:POINts ${minOf(points ?: 1000, 1000)}")
                    pre = parsePre(queryText(":WAVeform:PREamble?"))
                    raw = Waveform.decodeWords(queryBlock(":WAVeform:DATA?", 10.0), littleEndian)
                } else {
                    pre = parsePre(queryText(":WAVeform:PREamble?"))
                    // Points in memory: :ACQuire:MDEPth? when numeric, else the preamble.
                    val depth = (num(queryText(":ACQuire:MDEPth?")) as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()
                    val available = if (depth != null && depth > 0) depth.toInt() else pre.points
                    val first = maxOf(1, start)
                    if (first > available) throw ActionException("start $first is beyond the $available points in memory")
                    val n = minOf(points ?: available, available - first + 1, rawMaxPoints)
                    raw = readRawWindows(this, first, n)
                    startIndex = first - 1
                }
            }
        } catch (e: ScpiException) {
            throw ActionException("SCPI error: ${e.message}")
        }
        if (pre.format != 1) throw ActionException("instrument reports format ${pre.formatName}, expected WORD")
        val volts = Waveform.rawToVolts(raw, pre)
        val meta = LinkedHashMap<String, JsonElement>()
        meta["channel"] = JsonPrimitive(channel)
        meta["mode"] = JsonPrimitive(mode)
        meta["preamble"] = pre.toJson()
        meta["read_time_s"] = JsonPrimitive(Math.round((System.nanoTime() - t0) / 1e6) / 1000.0)
        if (mode == "RAW" && points == null && pre.points > rawMaxPoints) {
            meta["note"] = JsonPrimitive("memory holds ${pre.points} points; read the first ${volts.size} (raw_max_points)")
        }
        return when (output) {
            "summary" -> Protocol.jsonContent(JsonObject(meta + ("summary" to Waveform.summarize(volts, pre, startIndex))))
            "decimated" -> Protocol.jsonContent(JsonObject(meta + ("decimated" to Waveform.decimateMinMax(volts, pre, maxPoints, startIndex))))
            else -> {
                val csv = Waveform.toCsv(volts, pre, csvMaxBytes, startIndex)
                meta.remove("preamble")
                listOf(Protocol.jsonContent(JsonObject(meta)), Protocol.text(csv))
            }
        }
    }

    private fun parsePre(text: String) = try {
        Waveform.parsePreamble(text)
    } catch (e: IllegalArgumentException) {
        throw ActionException(e.message ?: "bad preamble")
    }

    private suspend fun readRawWindows(s: ScpiSession, first: Int, n: Int): IntArray {
        val out = IntArray(n)
        var filled = 0
        var pos = first
        val last = first + n - 1
        while (pos <= last) {
            val end = minOf(last, pos + rawWindowPoints - 1)
            s.write(":WAVeform:STARt $pos")
            s.write(":WAVeform:STOP $end")
            val chunk = Waveform.decodeWords(s.queryBlock(":WAVeform:DATA?", 30.0), littleEndian)
            if (chunk.isEmpty()) throw ActionException("instrument returned no data for points $pos..$end")
            val take = minOf(chunk.size, n - filled)
            System.arraycopy(chunk, 0, out, filled, take)
            filled += take
            pos += chunk.size
        }
        return if (filled == n) out else out.copyOf(filled)
    }

    companion object {
        val CHANNELS = listOf("CHAN1", "CHAN2", "CHAN3", "CHAN4", "MATH1", "MATH2", "MATH3", "MATH4")
        val MEASURE_ITEMS = listOf(
            "VMAX", "VMIN", "VPP", "VTOP", "VBASE", "VAMP", "VAVG", "VRMS", "OVERSHOOT", "PRESHOOT",
            "MAREA", "MPAREA", "PERIOD", "FREQUENCY", "RTIME", "FTIME", "PWIDTH", "NWIDTH", "PDUTY",
            "NDUTY", "TVMAX", "TVMIN", "PSLEWRATE", "NSLEWRATE", "VUPPER", "VMID", "VLOWER", "PVRMS",
            "PPULSES", "NPULSES", "PEDGES", "NEDGES", "RRDELAY", "RFDELAY", "FRDELAY", "FFDELAY",
            "RRPHASE", "RFPHASE", "FRPHASE", "FFPHASE", "ACRMS",
        )
        val MEASURE_SOURCES = CHANNELS + (0 until 16).map { "D$it" }
        val SCPI_SOURCE = (1..4).associate { "CHAN$it" to "CHANnel$it" }
        val DEFAULT_ESTOP = listOf(":SOURce1:OUTPut:STATe OFF", ":SOURce2:OUTPut:STATe OFF")

        /** A SCPI number as JSON like the Python driver: integers as integers, invalid (9.9E37) as null. */
        fun num(text: String): JsonElement {
            val t = text.trim().lowercase()
            if (t in setOf("inf", "+inf", "-inf", "infinity", "+infinity", "-infinity", "nan", "+nan", "-nan")) return JsonNull
            val v = t.toDoubleOrNull()?.takeIf { t.none { it.isLetter() && it != 'e' } } ?: return JsonPrimitive(text)
            if (abs(v) >= Waveform.INVALID_THRESHOLD) return JsonNull
            return if (v == Math.floor(v) && abs(v) < 1e15) JsonPrimitive(v.toLong()) else JsonPrimitive(v)
        }

        private fun abs(v: Double) = kotlin.math.abs(v)

        fun enumOf(values: List<String>, default: String? = null) = buildJsonObject {
            put("type", "string")
            putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } }
            if (default != null) put("default", default)
        }

        fun schema(vararg props: Pair<String, JsonObject>, required: List<String> = emptyList()) = buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(props.toMap()))
            put("required", JsonArray(required.map { JsonPrimitive(it) }))
            put("additionalProperties", false)
        }
    }
}
