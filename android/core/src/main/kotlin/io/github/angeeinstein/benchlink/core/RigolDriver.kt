package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    // the MHO934's web control: 80 from the LAN; on the scope itself it listens on 8080 (80 does not
    // answer on 127.0.0.1 there). Other models or firmware may differ: both are tried.
    override val webControlPorts = listOf(80, 8080)
    override val localWebControlPorts = listOf(8080, 80)

    private val channels = options.num("channels")?.toInt() ?: 4
    private val littleEndian = (options.strOrNull("word_byteorder") ?: "little") == "little"
    private val rawMaxPoints = options.num("raw_max_points")?.toInt() ?: 1_000_000
    private val rawWindowPoints = options.num("raw_window_points")?.toInt() ?: 250_000
    private val csvMaxBytes = options.num("csv_max_bytes")?.toInt() ?: 100_000
    private val screenshotTimeoutS = options.num("screenshot_timeout_s") ?: 10.0
    private val estop: List<String> = if ("emergency_stop_commands" in options) emergencyStopCommands else DEFAULT_ESTOP
    private val generatorChannels = options.num("generator_channels")?.toInt() ?: 2 // built-in AFG outputs
    // optional generator limits, checked on raw SCPI before anything is sent (options)
    // ARB loads: the scope drops one sent within 1.5 s of the one before
    private val arbLoadLock = Mutex()
    @Volatile private var arbLastLoad = System.nanoTime() - ARB_LOAD_GAP_MS * 1_000_000

    private fun octal(mode: Int) = Integer.toOctalString(mode).padStart(4, '0')

    private val genLimits: Map<String, Double?> = mapOf(
        "ampl" to options.num("generator_max_vpp"),
        "freq" to options.num("generator_max_frequency_hz"),
        "offs" to options.num("generator_max_abs_v"),
        "high" to options.num("generator_max_abs_v"),
        "low" to options.num("generator_max_abs_v"),
    )

    init {
        // replaces the generic one: the MHO900's generator outputs off unless configured otherwise
        action(ActionSpec("emergency_stop", "Put the instrument into its safe state (configured command list). Bypasses the queue.", mutating = true)) {
            if (estop.isEmpty()) "No emergency stop commands are configured for this device; nothing was sent."
            else runEmergencyCommands(estop)
        }
        // raw SCPI with generator limits and read-back
        action(ActionSpec("scpi", "Send a raw SCPI command; queries return the answer.", SCPI_SCHEMA, mutating = true)) { a ->
            scpiWithLimits(a.str("command"), a.num("timeout_ms")?.let { it / 1000.0 })
        }
        action(ActionSpec(
            "screenshot",
            "Capture the current screen as a PNG image. delay_ms waits first, e.g. after a change at a " +
                "slow timebase, in roll mode or XY, where the screen needs a few seconds to show it.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("delay_ms") { put("type", "integer"); put("minimum", 0); put("maximum", 30000); put("default", 0) }
                }
                put("additionalProperties", false)
            },
        )) { a ->
            val delayMs = a.num("delay_ms")?.toLong() ?: 0L
            if (delayMs > 0) delay(delayMs)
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
                "measurement is invalid (e.g. no edges); value with its unit (phase in degrees). Delay and " +
                "phase items need source2. On the scope this adds the item to the measurement panel and " +
                "switches the source on; a source that was off is switched off again afterwards.",
            schema(
                "item" to enumOf(MEASURE_ITEMS),
                "source" to enumOf(MEASURE_SOURCES, default = "CHAN1"),
                "source2" to enumOf(MEASURE_SOURCES),
                required = listOf("item"),
            ),
            mutating = true, // adds the item to the panel and switches its sources on (restored if they were off)
            history = true, // still a measurement: kept in the dashboard's measurement history
        )) { a -> measure(a) }
        action(ActionSpec("get_settings", "Compact JSON with timebase, acquisition, trigger and per-channel settings.")) { getSettings() }
        action(ActionSpec(
            "get_waveform",
            "Read a channel's waveform, converted to volts/seconds. Only changes the waveform export " +
                "settings (:WAV:SOUR/MODE/FORM/POIN/STAR/STOP), not the acquisition. mode NORM reads the " +
                "screen (1000 points); RAW reads the acquisition memory and needs the scope stopped (at most " +
                "raw_max_points per call, default 1,000,000: truncated=true says more is in memory, read it " +
                "with start/points). start (1-based) and points select a window in both modes; " +
                "record_points is the length of the screen or memory record. " +
                "output: summary (default; min/max/mean/RMS/Vpp/frequency), decimated (at most max_points " +
                "voltages, default 100: time axis as t0_s plus dt_s, or with more points a min/max " +
                "envelope per bucket of bucket_s), csv (size-capped), spectrum (the strongest frequencies of the " +
                "whole record, with their voltages, and a curve of max_points steps) or file (the whole record " +
                "to download in the dashboard, up to 4 MB). For the ripple of a supply: stop, then RAW and " +
                "spectrum with max_hz (e.g. 1000000); the record has to last some periods of the lowest " +
                "frequency you look for, so choose the timebase for it, not the sample rate.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("channel", enumOf(CHANNELS, default = "CHAN1"))
                    put("mode", enumOf(listOf("NORM", "RAW"), default = "NORM"))
                    putJsonObject("points") { put("type", "integer"); put("minimum", 1) }
                    putJsonObject("start") { put("type", "integer"); put("minimum", 1); put("default", 1) }
                    put("output", enumOf(listOf("summary", "decimated", "csv", "spectrum", "file"), default = "summary"))
                    putJsonObject("max_points") { put("type", "integer"); put("minimum", 10); put("maximum", 1000); put("default", 100) }
                    putJsonObject("min_hz") { put("type", "number"); put("minimum", 0); put("description", "spectrum: from this frequency") }
                    putJsonObject("max_hz") { put("type", "number"); put("minimum", 1); put("description", "spectrum: up to this frequency (default half the sample rate); a lower one gives finer steps") }
                    putJsonObject("peaks") { put("type", "integer"); put("minimum", 1); put("maximum", 30); put("default", 10); put("description", "spectrum: at most so many frequencies") }
                    put("file_type", JsonObject(enumOf(listOf("csv", "npy"), default = "csv") + ("description" to JsonPrimitive("file: csv (time and volts), or npy (volts as float32; time from t0_s and dt_s)"))))
                }
                put("additionalProperties", false)
            },
        )) { a -> getWaveform(a) }
        // ARB upload: off unless switched on in the device's config (arb_upload = true). This driver
        // writes the file itself, so only for the instrument it runs on (the app on the scope).
        if (config.raw.bool("arb_upload") == true) {
            if (host !in LOCAL_HOSTS) {
                throw ConfigException(
                    "device '$deviceId': arb_upload writes the file on this machine, so the instrument must be this one " +
                        "(host = \"127.0.0.1\", the app on the scope); for a scope elsewhere use the PC agent (adb_serial)",
                )
            }
            action(ActionSpec(
                "upload_arb",
                "Write an arbitrary waveform for the built-in generator as a new file on the scope: values is " +
                    "a list of 2 to 16384 numbers, one period. The file always has 16384 points (resampled, scaled to " +
                    "-1..1; the scope scales min..max to the amplitude and offset set, so set those before loading). " +
                    "Only a new file is written (benchlink_<name>.csv in /data/UserData, never overwritten). Load it " +
                    "with the scpi tool using load_with from the result; loads less than 1.5 s apart are dropped by " +
                    "the scope (the scpi tool waits). The load always answers OK: check it with a screenshot " +
                    "(delay_ms 800 shows the toast 'Operation Success!' or 'Operation Failed!') or the waveform.",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("name") { put("type", "string"); put("maxLength", 40) }
                        putJsonObject("values") { put("type", "array") }
                    }
                    put("required", JsonArray(listOf(JsonPrimitive("name"), JsonPrimitive("values"))))
                    put("additionalProperties", false)
                },
                mutating = true,
            )) { a -> uploadArb(a) }
        }
    }

    /** The app runs on the scope: it writes the file itself (if Android lets it write there). */
    private fun uploadArb(a: JsonObject): JsonObject {
        val name = a.str("name")
        if (!ARB_NAME_RE.matches(name)) throw ActionException("name: 1 to 40 lowercase letters, digits, '-' or '_', starting with a letter or digit")
        val text = arbText(a["values"])
        val file = "benchlink_$name.csv"
        val f = java.io.File(arbDir, file)
        val created = try {
            f.createNewFile()
        } catch (e: Exception) { // IOException, SecurityException (Android's file permissions)
            throw ActionException("the app cannot write to $arbDir on this instrument (${e.message}); upload with the PC agent instead")
        }
        if (!created) throw ActionException("${f.path} exists already; files are never overwritten: choose another name")
        val mode = try {
            f.writeText(text, Charsets.US_ASCII)
            // the app's files are private (0600); the scope's own app, another user, must read it
            if (!f.setReadable(true, false)) throw java.io.IOException("cannot make it readable for other apps")
            val m = fileMode(f)
            if (m != null && m and 0b000_000_100 == 0) throw java.io.IOException("mode ${octal(m)}, not readable for the scope's app")
            m ?: 0b110_100_100
        } catch (e: Exception) {
            f.delete() // only the file this call has just created, unusable as it is
            throw ActionException("the app could not write ${f.path} (${e.message}); upload with the PC agent instead")
        }
        return Protocol.jsonContent(buildJsonObject {
            put("file", "$ARB_DIR/$file")
            put("original_points", (a["values"] as JsonArray).size)
            put("written_points", ARB_POINTS)
            put("mode", octal(mode))
            put("load_with", ":SOURce<n>:LOAD:ARBitrary C:/$file")
            put("note", ARB_NOTE)
        })
    }

    private suspend fun measure(a: JsonObject): JsonObject {
        val item = a.str("item")
        val source = a.str("source")
        val source2 = a.strOrNull("source2")
        if ((item.endsWith("DELAY") || item.endsWith("PHASE")) && source2 == null) {
            throw ActionException("$item compares two sources: give source2 (else the scope picks one itself)")
        }
        var cmd = ":MEASure:ITEM? $item,${SCPI_SOURCE[source] ?: source}"
        if (source2 != null) cmd += ",${SCPI_SOURCE[source2] ?: source2}"
        val restored = mutableListOf<String>()
        fun isOff(v: JsonElement) = v is JsonPrimitive && v !is JsonNull && (v.content == "0" || v.content == "OFF")
        val ans = scpi {
            // what the measurement switches on (a channel's display, the logic analyser)
            val off = mutableListOf<String>()
            for (x in listOfNotNull(source, source2).distinct()) {
                if (x.startsWith("CHAN")) {
                    if (isOff(num(queryText(":CHANnel${x.substring(4)}:DISPlay?")))) off += ":CHANnel${x.substring(4)}:DISPlay OFF"
                } else if (x.startsWith("D") && ":LA:ENABle OFF" !in off) {
                    if (isOff(num(queryText(":LA:ENABle?")))) off += ":LA:ENABle OFF"
                }
            }
            var ans = queryText(cmd)
            if (num(ans) is JsonNull) {
                delay(MEASURE_RETRY_MS)
                ans = queryText(cmd)
            }
            for (c in off) {
                write(c)
                queryText(c.substringBefore(' ') + "?") // confirms it (and keeps the order)
                restored += c
            }
            ans
        }
        return Protocol.jsonContent(buildJsonObject {
            put("item", item); put("source", source); put("source2", source2?.let { JsonPrimitive(it) } ?: JsonNull)
            put("value", num(ans)); put("unit", measureUnit(item)?.let { JsonPrimitive(it) } ?: JsonNull); put("raw", ans)
            if (restored.isNotEmpty()) put("restored", JsonArray(restored.map { JsonPrimitive(it) }))
        })
    }

    private suspend fun scpiWithLimits(command: String, timeoutS: Double?): List<JsonObject> {
        val parts = resolveHeaders(command)
        val sets = parts.mapNotNull { (h, a) -> generatorSetpoint(h, a) }
        if (genLimits.values.any { it != null }) {
            // with limits set, other ways of setting levels or the frequency (APPLy, modulation, ...)
            // are refused rather than passed unchecked
            for ((h, a) in parts) {
                if (!h.endsWith("?") && generatorSetpoint(h, a) == null && GEN_RISKY_RE.containsMatchIn(h)) {
                    throw ActionException(
                        "refused: '$h' may change the generator's level or frequency, and limits are set in the agent " +
                            "config; use :SOURce<n>:VOLTage[:AMPLitude], :VOLTage:OFFSet, :VOLTage:HIGH/LOW or :FREQuency",
                    )
                }
            }
        }
        for ((n, kind, arg) in sets) {
            if ((kind == "high" || kind == "low") && genLimits["ampl"] != null) {
                // high and low together set the amplitude as well: with an amplitude limit only the
                // direct setters, each checked against its own limit, are allowed
                throw ActionException(
                    "refused: :VOLTage:HIGH/LOW change the amplitude too, and generator_max_vpp is set in the agent " +
                        "config; use :VOLTage:AMPLitude and :VOLTage:OFFSet",
                )
            }
            val limit = genLimits[kind] ?: continue
            val v = parseScpiNumber(arg, freq = kind == "freq")
            val name = mapOf("ampl" to "amplitude", "freq" to "frequency", "offs" to "offset", "high" to "high level", "low" to "low level")[kind]
            if (v == null) throw ActionException("refused: generator $name '$arg' is not a number, and a limit is set for it (options in the agent config)")
            if (kotlin.math.abs(v) > limit) {
                val unit = mapOf("ampl" to "Vpp", "freq" to "Hz")[kind] ?: "V"
                throw ActionException("refused: generator $name $arg on SOURce$n exceeds the limit ${fmtLimit(limit)} $unit set in the agent config; nothing was sent")
            }
        }
        val content = if (arbLoadCheck(parts)) {
            arbLoadLock.withLock {
                val wait = arbLastLoad + ARB_LOAD_GAP_MS * 1_000_000 - System.nanoTime()
                if (wait > 0) delay((wait + 999_999) / 1_000_000)
                try {
                    rawScpi(command, timeoutS)
                } finally {
                    arbLastLoad = System.nanoTime()
                }
            }
        } else {
            rawScpi(command, timeoutS)
        }
        if (sets.isEmpty()) return content
        // the MHO900 clamps out-of-range values silently: say what it actually took
        val readback = LinkedHashMap<String, JsonElement>()
        try {
            for ((n, kind, arg) in sets.distinct()) {
                readback["SOUR$n:$kind"] = buildJsonObject {
                    put("sent", arg); put("now", num(scpiClient.queryText(GEN_QUERY.getValue(kind).replace("{n}", n.toString()), 2.0)))
                }
            }
        } catch (e: ScpiException) {
            readback["error"] = JsonPrimitive("read-back failed: ${e.message}")
        }
        return content + Protocol.jsonContent(buildJsonObject {
            put("generator_readback", JsonObject(readback))
            put("note", "the instrument clamps values it cannot set without an error: compare sent and now")
        })
    }

    private fun fmtLimit(d: Double) = if (d == Math.floor(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString()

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
            "slope" to ":TRIGger:EDGE:SLOPe?",
            "coupling" to ":TRIGger:COUPling?",
            "noise_reject" to ":TRIGger:NREJect?",
        )
        val gen = linkedMapOf(
            "output" to ":SOURce{n}:OUTPut:STATe?",
            "function" to ":SOURce{n}:FUNCtion?",
            "frequency_hz" to ":SOURce{n}:FREQuency?",
            "amplitude_vpp" to ":SOURce{n}:VOLTage:AMPLitude?",
            "offset_v" to ":SOURce{n}:VOLTage:OFFSet?",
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
                if (generatorChannels > 0) {
                    val g = LinkedHashMap<String, JsonElement>()
                    for (n in 1..generatorChannels) {
                        val one = LinkedHashMap<String, JsonElement>()
                        for ((k, cmd) in gen) one[k] = get(cmd.replace("{n}", n.toString()))
                        g["SOUR$n"] = JsonObject(one)
                    }
                    put("generator", JsonObject(g))
                }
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
        var available = 0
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
                    // the whole screen, then the window here: the same whatever the scope does with
                    // STARt/STOP in NORM (and no leftovers from an earlier RAW read)
                    write(":WAVeform:POINts $NORM_POINTS")
                    write(":WAVeform:STARt 1")
                    write(":WAVeform:STOP $NORM_POINTS")
                    pre = parsePre(queryText(":WAVeform:PREamble?"))
                    val screen = Waveform.decodeWords(queryBlock(":WAVeform:DATA?", 10.0), littleEndian)
                    available = screen.size
                    val first = maxOf(1, start)
                    if (first > available) throw ActionException("start $first is beyond the $available points on the screen")
                    val n = minOf(points ?: available, available - first + 1)
                    raw = screen.copyOfRange(first - 1, first - 1 + n)
                    startIndex = first - 1
                } else {
                    pre = parsePre(queryText(":WAVeform:PREamble?"))
                    // Points in memory: :ACQuire:MDEPth? when numeric, else the preamble.
                    val depth = (num(queryText(":ACQuire:MDEPth?")) as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()
                    available = if (depth != null && depth > 0) depth.toInt() else pre.points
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
        var preamble = pre.toJson()
        if (mode == "RAW" && pre.points != available) {
            // the scope's preamble reflects the last STARt/STOP window, not the record
            preamble = JsonObject(preamble + ("points" to JsonPrimitive(available)) + ("points_reported" to JsonPrimitive(pre.points)))
        }
        val wanted = minOf(points ?: available, available - startIndex)
        meta["preamble"] = preamble
        meta["record_points"] = JsonPrimitive(available)
        meta["start"] = JsonPrimitive(startIndex + 1)
        meta["points_read"] = JsonPrimitive(volts.size)
        meta["truncated"] = JsonPrimitive(volts.size < wanted)
        meta["read_time_s"] = JsonPrimitive(Math.round((System.nanoTime() - t0) / 1e6) / 1000.0)
        if (volts.size < wanted) {
            meta["note"] = JsonPrimitive(
                "read ${volts.size} of $wanted points from point ${startIndex + 1} (limit raw_max_points = " +
                    "$rawMaxPoints); read the rest with start = ${startIndex + 1 + volts.size}",
            )
        }
        return when (output) {
            "summary" -> Protocol.jsonContent(JsonObject(meta + ("summary" to Waveform.summarize(volts, pre, startIndex))))
            "decimated" -> Protocol.jsonContent(JsonObject(meta + ("decimated" to Waveform.decimateMinMax(volts, pre, maxPoints, startIndex))))
            "spectrum" -> {
                val found = withContext(Dispatchers.Default) {
                    WaveSpectrum.analyze(volts, pre.xincrement, a.num("min_hz"), a.num("max_hz"), a.num("peaks")?.toInt() ?: 10, maxPoints)
                }
                Protocol.jsonContent(JsonObject(meta + ("spectrum" to found)))
            }
            "file" -> withContext(Dispatchers.Default) {
                val type = a.str("file_type")
                meta.remove("preamble")
                meta["t0_s"] = JsonPrimitive(Waveform.timeOf(0, pre, startIndex))
                meta["dt_s"] = JsonPrimitive(pre.xincrement)
                val (bytes, n) = if (type == "npy") {
                    val n = minOf(volts.size, FILE_MAX_BYTES / 4 - 64)
                    Waveform.toNpy(volts, n) to n
                } else {
                    Waveform.csvPoints(volts, pre, FILE_MAX_BYTES, startIndex)
                }
                meta["points_in_file"] = JsonPrimitive(n)
                if (n < wanted) {
                    meta["truncated"] = JsonPrimitive(true)
                    meta["note"] = JsonPrimitive(
                        "the file has $n of $wanted points from point ${startIndex + 1}; the rest: start = ${startIndex + 1 + n}" +
                            if (type == "csv") ", or file_type npy, which holds about 1,000,000" else "",
                    )
                }
                listOf(Protocol.jsonContent(JsonObject(meta)), Protocol.file("${channel}_$mode.$type", bytes, if (type == "npy") "application/octet-stream" else "text/csv"))
            }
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
        const val NORM_POINTS = 1000 // NORM reads the screen: 1000 points
        /** Of a waveform file: 1,000,000 points as npy; little enough for the memory of an app on a scope. */
        private const val FILE_MAX_BYTES = 4 * 1024 * 1024

        // ARB upload: a plain list of numbers, written as a new file into the instrument's user folder,
        // which :SOURce<n>:LOAD:ARBitrary reads as C:/. Field test on the MHO934 (docs/RIGOL_MHO900.md):
        // only .csv files load (a .txt is silently ignored), only with exactly 16384 points ("Operation
        // Failed!" otherwise), only with an unquoted path, and a load sent within ~1.5 s of the one before
        // is dropped. None of this shows over SCPI.
        const val ARB_DIR = "/data/UserData"
        private val LOCAL_HOSTS = setOf("127.0.0.1", "localhost", "::1")
        @Volatile var arbDir = ARB_DIR // tests only
        /** Permission bits of a file, read by the app (android.system.Os); null where unknown. */
        @Volatile var fileMode: (java.io.File) -> Int? = { null }
        private val ARB_NAME_RE = Regex("^[a-z0-9][a-z0-9_-]{0,39}$")
        const val ARB_POINTS = 16384
        const val ARB_MIN_POINTS = 2
        private const val ARB_MAX_ABS = 1e15
        private val ARB_LOAD_RE = Regex("^:?SOUR(?:CE)?[12]?:LOAD:ARB(?:ITRARY)?$", RegexOption.IGNORE_CASE)
        const val ARB_LOAD_GAP_MS = 1500L
        const val ARB_NOTE = "Set amplitude and offset before loading. The scope gives no success signal over SCPI (the load " +
            "always answers OK, the error queue stays empty, :LOAD:ARBitrary? names the file even if it was not " +
            "loaded): check with a screenshot (delay_ms 800 shows the toast 'Operation Success!' or 'Operation " +
            "Failed!') or by reading the waveform. A load within 1.5 s of another is dropped; the scpi tool waits " +
            "for that. Changing :VOLTage:HIGH/LOW after loading de-synchronises two channels (docs/RIGOL_MHO900.md)."

        /** values (2..16384 finite numbers, one period) resampled to exactly ARB_POINTS points of one period
         *  (linear interpolation, wrapping to the first value, so no duplicated end point) and scaled to -1..1.
         *  The same arithmetic as the PC agent, so both write the same file. */
        fun arbPoints(values: JsonElement?): DoubleArray {
            val list = values as? JsonArray
            if (list == null || list.size !in ARB_MIN_POINTS..ARB_POINTS) throw ActionException("values: a list of $ARB_MIN_POINTS to $ARB_POINTS numbers")
            val vals = DoubleArray(list.size) { i ->
                val p = list[i] as? JsonPrimitive
                val d = p?.takeIf { !it.isString && it !is JsonNull && it.content != "true" && it.content != "false" }?.content?.toDoubleOrNull()
                if (d == null || !d.isFinite() || kotlin.math.abs(d) > ARB_MAX_ABS) throw ActionException("values: only finite numbers, up to 1e15 in size")
                d
            }
            if (vals.min() == vals.max()) throw ActionException("values: all the same; a waveform needs at least two different values")
            val n = vals.size
            val out = DoubleArray(ARB_POINTS) { j ->
                val pos = j.toLong() * n
                val i = (pos / ARB_POINTS).toInt()
                val r = (pos % ARB_POINTS).toInt()
                val a = vals[i]
                if (r == 0) a else a + (vals[(i + 1) % n] - a) * (r / ARB_POINTS.toDouble())
            }
            val lo = out.min()
            val hi = out.max()
            return DoubleArray(ARB_POINTS) { (out[it] - lo) / (hi - lo) * 2 - 1 }
        }

        /** -1..1 with 6 decimals, rounded half up exactly as the PC agent does. */
        fun arbNumber(z: Double): String {
            val k = Math.floor(z * 1e6 + 0.5).toLong()
            val m = kotlin.math.abs(k)
            return (if (k < 0) "-" else "") + (m / 1_000_000) + "." + (m % 1_000_000).toString().padStart(6, '0')
        }

        /** The file: one number per line (LF). Only numbers the driver formatted itself go into it. */
        fun arbText(values: JsonElement?): String {
            val sb = StringBuilder(ARB_POINTS * 10)
            for (z in arbPoints(values)) sb.append(arbNumber(z)).append('\n')
            return sb.toString()
        }

        /** Refuses ARB loads the scope would ignore without any error; true if the command loads one. */
        fun arbLoadCheck(parts: List<Pair<String, String>>): Boolean {
            val loads = parts.filter { (h, _) -> ARB_LOAD_RE.matches(h) }
            if (loads.size > 1) throw ActionException("refused: one :LOAD:ARBitrary per scpi call; the scope drops a load sent within 1.5 s of another")
            for ((h, a) in loads) {
                if (a.startsWith("\"") || a.startsWith("'")) throw ActionException("refused: the scope ignores a quoted path; send $h C:/<file>.csv without quotes")
                if (!a.lowercase().endsWith(".csv")) {
                    throw ActionException("refused: the scope loads only .csv files for :LOAD:ARBitrary (other files are ignored without an error)")
                }
            }
            return loads.isNotEmpty()
        }
        const val MEASURE_RETRY_MS = 300L // the first value after a setting change is often invalid: one retry

        /** Unit of a :MEASure:ITEM? result (phase in degrees). */
        fun measureUnit(item: String): String? = when {
            item.endsWith("PHASE") -> "deg"
            item.endsWith("DELAY") || item in setOf("PERIOD", "RTIME", "FTIME", "PWIDTH", "NWIDTH", "TVMAX", "TVMIN") -> "s"
            item == "FREQUENCY" -> "Hz"
            item in setOf("PDUTY", "NDUTY", "OVERSHOOT", "PRESHOOT") -> "%"
            item in setOf("MAREA", "MPAREA") -> "V*s"
            item in setOf("PSLEWRATE", "NSLEWRATE") -> "V/s"
            item in setOf("PPULSES", "NPULSES", "PEDGES", "NEDGES") -> null // counts
            else -> "V"
        }

        // Generator setpoints in raw SCPI (short or long form, any case): what limits and read-back cover.
        // Numbered groups only: named-group access needs Matcher.start(String), which Android 7 (the
        // MHO900) does not have (CI checks this). Groups: 1 channel, then one per kind (GEN_KINDS).
        private val GEN_SET_RE = Regex(
            "^:?SOUR(?:CE)?([12])?:(?:" +
                "(FREQ(?:UENCY)?(?::FIX(?:ED)?)?)" +
                "|VOLT(?:AGE)?(?::LEV(?:EL)?)?(?::IMM(?:EDIATE)?)?(?:(:AMPL(?:ITUDE)?)|(:OFFS(?:ET)?)|(:HIGH)|(:LOW))?" +
                ")$",
            RegexOption.IGNORE_CASE,
        )
        private val GEN_KINDS = listOf("freq", "ampl", "offs", "high", "low") // regex groups 2..6

        val GEN_QUERY = mapOf(
            "freq" to ":SOURce{n}:FREQuency?", "ampl" to ":SOURce{n}:VOLTage:AMPLitude?", "offs" to ":SOURce{n}:VOLTage:OFFSet?",
            "high" to ":SOURce{n}:VOLTage:HIGH?", "low" to ":SOURce{n}:VOLTage:LOW?",
        )
        private val SI = mapOf("G" to 1e9, "MA" to 1e6, "K" to 1e3, "M" to 1e-3, "U" to 1e-6, "N" to 1e-9)

        /** A SCPI number with optional SI prefix and unit (5, 5V, 500mV, 1kHz, 1MHz, 1E3); null if it is
         *  not one (MAX, MIN, ...). As in SCPI, M is milli, except MHZ (mega). */
        fun parseScpiNumber(text: String, freq: Boolean = false): Double? {
            val m = Regex("""\s*([+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)\s*([A-Za-z]*)\s*""").matchEntire(text) ?: return null
            val v = m.groupValues[1].toDouble()
            var unit = m.groupValues[2].uppercase()
            for (u in listOf("VPP", "HZ", "V")) {
                if (unit.endsWith(u)) {
                    if (u == "HZ" && unit == "MHZ") return v * 1e6
                    unit = unit.dropLast(u.length)
                    break
                }
            }
            if (unit.isEmpty()) return v
            if (freq && unit == "M") return v * 1e-3 // bare "M" on a frequency: milli, as SCPI says
            return SI[unit]?.let { v * it }
        }

        private val GEN_RISKY_RE = Regex("^:?SOUR(?:CE)?[12]?:.*(APPL|VOLT|FREQ|AMPL|OFFS|HIGH|LOW|LEV)", RegexOption.IGNORE_CASE)

        /**
         * (absolute header, argument) for each ';' part, with SCPI's relative paths resolved: a header
         * without a leading ':' continues the path of the one before (':SOUR1:FUNC SIN;VOLT 10' sets
         * :SOUR1:VOLT). Any whitespace separates header and argument; common commands (*RST) keep the path.
         */
        fun resolveHeaders(command: String): List<Pair<String, String>> {
            val out = mutableListOf<Pair<String, String>>()
            var path = ":"
            for (part in ScpiText.splitCommands(command)) {
                val bits = part.trim().split(Regex("\\s+"), limit = 2)
                if (bits[0].isEmpty()) continue
                val header = bits[0]
                val arg = bits.getOrNull(1)?.trim() ?: ""
                if (header.startsWith("*")) {
                    out += header to arg
                    continue
                }
                val full = if (header.startsWith(":")) header else path + header
                path = full.substring(0, full.lastIndexOf(':') + 1)
                out += full to arg
            }
            return out
        }

        /** (channel, kind, value text) if an absolute header with its argument sets a generator value. */
        fun generatorSetpoint(header: String, arg: String): Triple<Int, String, String>? {
            val m = GEN_SET_RE.matchEntire(header) ?: return null
            if (header.endsWith("?") || arg.isEmpty()) return null
            val kind = GEN_KINDS.indices.firstOrNull { m.groups[it + 2] != null }?.let { GEN_KINDS[it] } ?: "ampl"
            return Triple(m.groupValues[1].toIntOrNull() ?: 1, kind, arg)
        }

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
