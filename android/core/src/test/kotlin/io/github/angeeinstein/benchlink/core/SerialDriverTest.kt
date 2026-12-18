package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The serial driver against the simulated serial instrument, and its settings. */
class SerialDriverTest {
    private fun dev(vararg opts: Pair<String, Any>) = DeviceConfig("ser", "k", "serial", buildJsonObject {
        put("options", buildJsonObject {
            put("backend", "sim")
            for ((k, v) in opts) when (v) {
                is Boolean -> put(k, v); is Number -> put(k, v); is List<*> -> put(k, JsonArray(v.map { JsonPrimitive(it.toString()) })); else -> put(k, v.toString())
            }
        })
    })
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun text(out: List<kotlinx.serialization.json.JsonObject>) = out[0]["text"]!!.jsonPrimitive.content

    @Test fun scpiOverTheSerialPort() = runBlocking<Unit> {
        val d = Drivers.create(dev("emergency_stop_commands" to listOf("OUTP OFF")))
        assertTrue(d.supportsScpi)
        assertEquals("benchlink,Simulated serial instrument,0,1.0", text(d.handle("identify", args("{}"))))
        d.handle("scpi", args("""{"command": "VOLT 3.3"}"""))
        assertEquals("3.3", text(d.handle("scpi", args("""{"command": "VOLT?"}"""))))
        assertEquals("3.3", text(d.handle("query_line", args("""{"text": "VOLT?"}"""))))
        d.handle("emergency_stop", null)
        assertEquals("0.0", text(d.handle("query_line", args("""{"text": "VOLT?"}"""))))
        d.close()
    }

    @Test fun linesADeviceSendsByItself() = runBlocking<Unit> {
        val d = Drivers.create(dev("scpi" to false))
        assertTrue(!d.supportsScpi)
        assertTrue(d.manifest()["actions"]!!.jsonArray.none { it.jsonObject["name"]!!.jsonPrimitive.content == "scpi" })
        d.handle("send_line", args("""{"text": "STREAM ON"}"""))
        val r = d.handle("read_lines", args("""{"seconds": 0.6}"""))[0]["data"]!!.jsonObject
        val lines = r["lines"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(lines.size >= 3 && lines.all { it.startsWith("tick ") }, "lines: $lines")
        assertEquals(lines.size, r["count"]!!.jsonPrimitive.int)
        d.handle("send_line", args("""{"text": "STREAM OFF"}"""))
        d.close()
    }

    @Test fun emergencyStopDoesNotWaitForALongRead() = runBlocking<Unit> {
        val d = Drivers.create(dev("emergency_stop_commands" to listOf("OUTP OFF")))
        d.handle("scpi", args("""{"command": "VOLT 5"}"""))
        val reading = async { runCatching { d.handle("read_lines", args("""{"seconds": 20}""")) } }
        delay(300)
        val t0 = System.nanoTime()
        d.handle("emergency_stop", null)
        assertTrue(System.nanoTime() - t0 < 2_000_000_000L, "the stop waited for read_lines")
        val e = withTimeout(2000) { reading.await() }.exceptionOrNull()
        assertTrue(e is ActionException && "emergency stop" in e.message!!, "read_lines: $e")
        assertEquals("0.0", text(d.handle("query_line", args("""{"text": "VOLT?"}"""))))
        d.close()
    }

    @Test fun aDeviceThatPrintsWithoutPauseCanStillBeTold() = runBlocking<Unit> {
        val d = Drivers.create(dev("scpi" to false))
        d.handle("send_line", args("""{"text": "STREAM FAST"}"""))
        withTimeout(5000) { d.handle("send_line", args("""{"text": "STREAM OFF"}""")) }
        d.close()
    }

    @Test fun withoutScpiAHashIsJustText() = runBlocking<Unit> {
        val d = Drivers.create(dev("scpi" to false))
        assertEquals("#ERR", text(d.handle("query_line", args("""{"text": "#ERR?"}"""))))
        assertEquals("#12 ready", text(d.handle("query_line", args("""{"text": "#12 ready?"}"""))))
        d.close()
    }

    @Test fun settingsAreChecked() {
        val s = SerialDriver.settings(dev("baud" to 115200, "parity" to "even", "stop_bits" to 2, "usb" to "10c4:EA60"))
        assertEquals(SerialSettings(115200, 8, "even", 2, "10c4:EA60"), s)
        assertEquals(15, SerialDriver.settings(dev("stop_bits" to 1.5)).stopBits)
        assertFailsWith<ConfigException> { SerialDriver.settings(dev("parity" to "maybe")) }
        assertFailsWith<ConfigException> { SerialDriver.settings(dev("usb" to "cp2102")) }
        assertFailsWith<ConfigException> { SerialDriver.settings(dev("data_bits" to 9)) }
        val e = assertFailsWith<ConfigException> {
            Drivers.create(DeviceConfig("ser", "k", "serial", buildJsonObject { put("options", buildJsonObject {}) }))
        }
        assertTrue("no serial ports" in e.message!!, e.message)
    }
}
