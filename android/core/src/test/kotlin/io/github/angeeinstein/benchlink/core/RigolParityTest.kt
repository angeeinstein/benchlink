package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The Kotlin Rigol driver against the Python one (agent/benchlink_agent/drivers/rigol_mho.py): the
 * same action sequences, each against a fresh simulated scope from the Python agent (same seed, so
 * the same noise), must give the same results and send the same SCPI commands. Needs Python with
 * the agent's requirements (CI has them); skipped otherwise.
 */
class RigolParityTest {
    private val repo = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "agent/benchlink_agent").isDirectory }
    private val helper = File(repo, "android/core/src/test/python/parity_helper.py").path
    private val python = listOf("python3", "python").firstOrNull { works(it) }

    private fun works(py: String) = try {
        pb(py, "-c", "import websockets, benchlink_agent").start().waitFor(30, TimeUnit.SECONDS)
    } catch (_: Exception) {
        false
    }.let { done -> done && pbLast?.exitValue() == 0 }

    private var pbLast: Process? = null

    private fun pb(vararg cmd: String) = ProcessBuilder(*cmd).also {
        it.environment()["PYTHONPATH"] = File(repo, "agent").path
        it.redirectErrorStream(false)
    }.let { b -> object { fun start() = b.start().also { p -> pbLast = p } } }

    private fun pythonSide(steps: JsonArray, extra: JsonObject = JsonObject(emptyMap())): JsonObject {
        val p = pb(python!!, helper, "python", steps.toString(), extra.toString()).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(120, TimeUnit.SECONDS) || p.exitValue() != 0) fail("python side failed: " + p.errorStream.bufferedReader().readText())
        return Json.parseToJsonElement(out).jsonObject
    }

    private fun kotlinSide(steps: JsonArray, extra: JsonObject = JsonObject(emptyMap())): JsonObject {
        val p = pb(python!!, helper, "serve").start()
        val reader = p.inputStream.bufferedReader()
        val port = reader.readLine()?.trim()?.toIntOrNull() ?: fail("no port from the simulator: " + p.errorStream.bufferedReader().readText())
        val cfg = DeviceConfig("scope", "k", "rigol_mho", JsonObject(buildJsonObject { put("host", "127.0.0.1"); put("port", port) } + extra))
        val drv = Drivers.create(cfg)
        val results = runBlocking {
            try {
                steps.map { step ->
                    val (action, args) = step.jsonArray
                    try {
                        buildJsonObject { put("content", JsonArray(drv.handle((action as JsonPrimitive).content, args))) }
                    } catch (e: ActionException) {
                        buildJsonObject { put("error", e.message) }
                    }
                }
            } finally {
                drv.close()
            }
        }
        p.outputStream.write("dump\n".toByteArray()); p.outputStream.flush()
        val commands = Json.parseToJsonElement(reader.readLine()).jsonObject["commands"]!!
        p.waitFor(30, TimeUnit.SECONDS)
        return buildJsonObject { put("results", JsonArray(results)); put("commands", commands); put("manifest", drv.manifest()) }
    }

    /** Numbers compared by value (2e-06 and 2.0E-6 are the same); timings left out. */
    private fun norm(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.filterKeys { it != "read_time_s" }.mapValues { norm(it.value) })
        is JsonArray -> JsonArray(e.map { norm(it) })
        is JsonNull -> e
        is JsonPrimitive -> if (!e.isString && e.doubleOrNull != null && e.content != "true" && e.content != "false") JsonPrimitive(e.doubleOrNull) else e
    }

    private fun compare(name: String, stepsJson: String) {
        assumeTrue(python != null, "Python with the benchlink agent is not available")
        val steps = Json.parseToJsonElement(stepsJson).jsonArray
        val py = pythonSide(steps)
        val kt = kotlinSide(steps)
        assertEquals(py["commands"], kt["commands"], "$name: SCPI commands sent")
        val pr = py["results"]!!.jsonArray
        val kr = kt["results"]!!.jsonArray
        for (i in pr.indices) assertEquals(norm(pr[i]), norm(kr[i]), "$name: result of ${steps[i]}")
    }

    @Test fun manifestIsTheSame() {
        assumeTrue(python != null, "Python with the benchlink agent is not available")
        val steps = JsonArray(emptyList())
        assertEquals(norm(pythonSide(steps)["manifest"]!!), norm(kotlinSide(steps)["manifest"]!!))
    }

    @Test fun manifestWithArbUploadIsTheSame() {
        assumeTrue(python != null, "Python with the benchlink agent is not available")
        val steps = JsonArray(emptyList())
        val on = buildJsonObject { put("arb_upload", true); put("adb_serial", "192.0.2.10:5555") }
        val py = norm(pythonSide(steps, on)["manifest"]!!)
        assertEquals(py, norm(kotlinSide(steps, on)["manifest"]!!))
        kotlin.test.assertTrue("upload_arb" in py.toString())
    }

    @Test fun simpleActions() = compare("simple", """[["identify",{}],["screenshot",{}],["get_settings",{}],
        ["measure",{"item":"VPP"}],["measure",{"item":"frequency","source":"CHAN3"}],["measure",{"item":"RRDELAY","source":"CHAN1","source2":"CHAN3"}],
        ["measure",{"item":"NOPE"}],["scpi",{"command":"*IDN?"}],["scpi",{"command":":WAV:DATA?"}]]""")

    @Test fun fieldTestFixes() = compare("field test", """[["measure",{"item":"VMAX","source":"CHAN4"}],["measure",{"item":"VMAX","source":"D0"}],
        ["measure",{"item":"FREQUENCY","source":"CHAN2"}],["measure",{"item":"RRDELAY","source":"CHAN1"}],
        ["measure",{"item":"RRPHASE","source":"CHAN1","source2":"CHAN3"}],
        ["get_waveform",{"start":481,"points":40,"output":"decimated","max_points":1000}],["get_waveform",{"start":1001}],
        ["scpi",{"command":":BUS1:DATA?"}],["scpi",{"command":":SOURce1:OUTPut:IMPedance?","timeout_ms":300}],
        ["scpi",{"command":":SOUR1:VOLT:AMPL 20;:SOURce2:FREQuency 500e6"}],["get_settings",{}],["screenshot",{"delay_ms":100}],
        ["stop",{}],["get_waveform",{"mode":"RAW","start":2001,"points":3000,"output":"decimated"}]]""")

    @Test fun arbLoads() = compare("arb loads", """[["scpi",{"command":":SOUR1:LOAD:ARB \"C:/benchlink_x.csv\""}],
        ["scpi",{"command":":SOURce1:LOAD:ARBitrary C:/benchlink_x.txt"}],["scpi",{"command":":SOUR1:LOAD:ARB C:/a.csv;:SOUR2:LOAD:ARB C:/b.csv"}],
        ["scpi",{"command":":SOURce1:LOAD:ARBitrary C:/benchlink_x.csv"}],["scpi",{"command":":SOUR2:LOAD:ARB C:/benchlink_y.csv"}],
        ["scpi",{"command":":SOUR1:FUNC?;:SOUR2:FUNC?;:SOUR2:LOAD:ARB?"}]]""")

    @Test fun runStopSingle() = compare("trigger", """[["stop",{}],["run",{}],["single",{}],["stop",{}],["emergency_stop",{}]]""")

    @Test fun waveformsNorm() = compare("norm", """[["get_waveform",{}],["get_waveform",{"channel":"CHAN3","output":"decimated"}],
        ["get_waveform",{"channel":"CHAN1","output":"decimated","max_points":1000,"points":50}],
        ["get_waveform",{"channel":"CHAN2","output":"csv"}],["get_waveform",{"channel":"MATH1","mode":"RAW"}]]""")

    @Test fun spectrumAndFile() = compare("spectrum", """[["get_waveform",{"output":"spectrum"}],["get_waveform",{"channel":"CHAN2","output":"spectrum"}],["stop",{}],
        ["get_waveform",{"mode":"RAW","channel":"CHAN3","output":"spectrum","max_hz":50000,"peaks":3}],
        ["get_waveform",{"mode":"RAW","output":"spectrum","max_hz":20000,"min_hz":1500,"max_points":37}],
        ["get_waveform",{"mode":"RAW","start":10,"points":7001,"output":"spectrum","max_hz":100000,"peaks":30}],
        ["get_waveform",{"mode":"RAW","output":"spectrum","min_hz":3000,"max_hz":7000}],["get_waveform",{"mode":"RAW","output":"spectrum","min_hz":49999,"max_hz":50000}],
        ["get_waveform",{"mode":"RAW","output":"spectrum","max_hz":100}],["get_waveform",{"mode":"RAW","output":"spectrum","min_hz":9e9}],
        ["get_waveform",{"mode":"RAW","points":20,"output":"spectrum"}],
        ["get_waveform",{"mode":"RAW","channel":"CHAN3","output":"file"}],["get_waveform",{"mode":"RAW","output":"file","file_type":"npy","start":101}]]""")

    @Test fun waveformsRaw() = compare("raw", """[["get_waveform",{"mode":"RAW"}],["stop",{}],
        ["get_waveform",{"mode":"RAW"}],["get_waveform",{"mode":"RAW","channel":"CHAN3","start":5001,"points":3000,"output":"decimated"}],
        ["get_waveform",{"mode":"RAW","start":99999}],["get_waveform",{"mode":"RAW","output":"csv","points":20000}]]""")
}
