package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** How a serial port is set up: 8N1 at 9600 baud unless the configuration says otherwise. */
data class SerialSettings(
    val baud: Int = 9600,
    val dataBits: Int = 8,
    /** "none", "even", "odd", "mark" or "space". */
    val parity: String = "none",
    /** 1 or 2 (1.5 where the adapter has it: 15). */
    val stopBits: Int = 1,
    /** Which adapter: "VID:PID" in hex (e.g. "10c4:ea60"), or empty for the first serial adapter. */
    val usb: String = "",
)

/**
 * An instrument on a serial port: on a phone, a USB serial adapter on the USB (OTG) port
 * (driver `serial`). Commands are lines; answers are lines or IEEE 488.2 blocks, as with SCPI.
 *
 *     [[device]]
 *     id = "bench-psu"
 *     driver = "serial"
 *     [device.options]
 *     baud = 115200          # data_bits = 8, parity = "none", stop_bits = 1
 *     usb = "10c4:ea60"      # which adapter (VID:PID); default: the first serial adapter found
 *     scpi = true            # the instrument speaks SCPI: offer the scpi action and identify
 *     emergency_stop_commands = ["OUTP OFF"]
 *     # backend = "sim"      # a simulated instrument (SimSerialTransport)
 *
 * Without `scpi`, a device that prints by itself (an Arduino, a GPS, a logger) is read with
 * read_lines, and lines are sent with send_line / query_line.
 */
class SerialDriver(deviceId: String, config: DeviceConfig, transport: ByteTransport) : Driver(deviceId, config) {
    override val vendor: String = config.str("vendor")?.takeIf { it.isNotEmpty() } ?: "generic"
    override val model: String = config.str("model")?.takeIf { it.isNotEmpty() } ?: "Serial instrument"
    override val kind: String = config.str("kind")?.takeIf { it.isNotEmpty() } ?: "generic"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() }
        ?: "An instrument on a serial port (USB serial adapter on the phone's USB port)."
    private val scpi = (options["scpi"] as? JsonPrimitive)?.booleanOrNull ?: true
    override val supportsScpi = scpi

    val timeoutS: Double = config.num("timeout_s") ?: options.num("timeout_s") ?: 2.0
    private val client = ScpiClient(transport, timeoutS = timeoutS, log = { Log.w(tag, it) }, blocks = scpi)
    private val portName = transport.name
    val emergencyStopCommands: List<String> =
        (options["emergency_stop_commands"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()

    init {
        if (scpi) {
            action(ActionSpec("scpi", "Send a raw SCPI command over the serial port; queries return the answer.", ScpiDriver.SCPI_SCHEMA, mutating = true)) { a ->
                val ans = try {
                    client.execute(a.str("command"), a.num("timeout_ms")?.let { it / 1000.0 })
                } catch (e: IllegalArgumentException) {
                    throw ActionException(e.message ?: "invalid command")
                } catch (e: ScpiException) {
                    throw ActionException("serial: ${e.message}")
                }
                ScpiDriver.answerToContent(ans)
            }
            action(ActionSpec("identify", "Return the instrument identity (*IDN?).")) {
                serial { client.queryText("*IDN?") }
            }
        }
        action(ActionSpec(
            "send_line",
            "Send one line (the line ending is added) and do not wait for an answer.",
            lineSchema(withTimeout = false), mutating = true, ui = buildJsonObject { put("group", "Serial") },
        )) { a -> serial { client.write(a.str("text")) }; "sent" }
        action(ActionSpec(
            "query_line",
            "Send one line and return the answer (a line, or a block).",
            lineSchema(withTimeout = true), mutating = true, ui = buildJsonObject { put("group", "Serial") },
        )) { a -> ScpiDriver.answerToContent(serial { client.query(a.str("text"), a.num("timeout_s")) }) }
        action(ActionSpec(
            "read_lines",
            "Lines the device sends by itself within some seconds (nothing is sent).",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("seconds") { put("type", "number"); put("minimum", 0.1); put("maximum", MAX_WAIT_S); put("description", "how long to listen (default 2 s)") }
                    putJsonObject("max_lines") { put("type", "integer"); put("minimum", 1); put("maximum", 1000) }
                }
                put("additionalProperties", false)
            },
            ui = buildJsonObject { put("group", "Serial") },
        )) { a ->
            val lines = serial { client.readLines(a.num("seconds") ?: 2.0, a.num("max_lines")?.toInt() ?: 200) }
            buildJsonObject { put("lines", JsonArray(lines.map { JsonPrimitive(it) })); put("count", lines.size) }
        }
        action(ActionSpec("get_info", "The serial port and its settings.", ui = buildJsonObject { put("group", "Serial") })) {
            buildJsonObject { put("port", portName); put("scpi", scpi); put("timeout_s", timeoutS) }
        }
        action(ActionSpec("emergency_stop", "Put the instrument into its safe state (configured command list).", mutating = true)) {
            if (emergencyStopCommands.isEmpty()) return@action "No emergency stop commands are configured for this device; nothing was sent."
            // the port is shared: whatever runs on it (a long read_lines, a slow query) gives up first
            try {
                withTimeout(STOP_TIMEOUT_MS) {
                    client.interrupting {
                        for (c in emergencyStopCommands) {
                            val cmd = ScpiText.validateCommand(c)
                            if (ScpiText.expectsAnswer(cmd)) query(cmd, minOf(timeoutS, 2.0)) else write(cmd)
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                throw ActionException("emergency stop failed: the serial port did not answer within ${STOP_TIMEOUT_MS / 1000} s (commands: $emergencyStopCommands)")
            } catch (e: IllegalArgumentException) {
                throw ActionException("emergency stop failed: ${e.message} (commands: $emergencyStopCommands)")
            } catch (e: ScpiException) {
                throw ActionException("emergency stop failed: ${e.message} (commands: $emergencyStopCommands)")
            }
            Protocol.jsonContent(buildJsonObject { put("sent", JsonArray(emergencyStopCommands.map { JsonPrimitive(it) })) })
        }
    }

    private suspend fun <T> serial(block: suspend () -> T): T = try {
        block()
    } catch (e: IllegalArgumentException) {
        throw ActionException(e.message ?: "invalid text")
    } catch (e: ScpiException) {
        throw ActionException("serial: ${e.message}")
    }

    override suspend fun close() = client.close()

    companion object {
        val PARITIES = listOf("none", "even", "odd", "mark", "space")
        /** Longest wait of read_lines / query_line: below the hub's default request timeout of 30 s. */
        const val MAX_WAIT_S = 25
        /** The emergency stop's whole budget: below the hub's 10 s for an emergency stop. */
        const val STOP_TIMEOUT_MS = 8000L

        private fun lineSchema(withTimeout: Boolean) = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("text") { put("type", "string"); put("maxLength", 4096); put("description", "the line, without line ending") }
                if (withTimeout) putJsonObject("timeout_s") { put("type", "number"); put("minimum", 0.1); put("maximum", MAX_WAIT_S) }
            }
            putJsonArray("required") { add(JsonPrimitive("text")) }
            put("additionalProperties", false)
        }

        /** The port settings from a device's options, checked. */
        fun settings(dev: DeviceConfig): SerialSettings {
            val o = dev.raw["options"] as? JsonObject ?: JsonObject(emptyMap())
            val s = SerialSettings(
                baud = o.num("baud")?.toInt() ?: 9600,
                dataBits = o.num("data_bits")?.toInt() ?: 8,
                parity = o.strOrNull("parity") ?: "none",
                stopBits = o.num("stop_bits")?.let { if (it == 1.5) 15 else it.toInt() } ?: 1,
                usb = o.strOrNull("usb") ?: "",
            )
            if (s.baud !in 50..4_000_000) throw ConfigException("device '${dev.id}': baud must be between 50 and 4000000")
            if (s.dataBits !in 5..8) throw ConfigException("device '${dev.id}': data_bits must be 5, 6, 7 or 8")
            if (s.parity !in PARITIES) throw ConfigException("device '${dev.id}': parity must be one of ${PARITIES.joinToString(", ")}")
            if (s.stopBits !in listOf(1, 2, 15)) throw ConfigException("device '${dev.id}': stop_bits must be 1, 1.5 or 2")
            if (s.usb.isNotEmpty() && !Regex("^[0-9a-fA-F]{4}:[0-9a-fA-F]{4}$").matches(s.usb)) throw ConfigException("device '${dev.id}': usb must be VID:PID in hex, e.g. \"10c4:ea60\"")
            return s
        }
    }
}

/**
 * A simulated serial instrument for tests and trying it out: answers *IDN?, keeps a voltage
 * (VOLT <v> / VOLT?; OUTP OFF sets it to 0), answers any other query with the query itself, and
 * prints "tick <n>" lines by itself every 0.1 s after STREAM ON (without pause after STREAM FAST).
 */
class SimSerialTransport : ByteTransport {
    override val name = "simulated serial port"
    override var isOpen = false
        private set
    private val pending = java.util.concurrent.LinkedBlockingQueue<Byte>()
    private val line = StringBuilder()
    private var volt = 0.0
    @Volatile private var streaming = false
    @Volatile private var fast = false
    private var ticks = 0
    private var lastTick = 0L

    override suspend fun open() { isOpen = true }

    override suspend fun read(buf: ByteArray, timeoutMs: Int): Int {
        if (!isOpen) return -1
        val end = System.nanoTime() + timeoutMs * 1_000_000L
        if (fast) answer("tick ${ticks++}")
        while (pending.isEmpty() && System.nanoTime() < end) {
            if (streaming && System.currentTimeMillis() - lastTick >= 100) { lastTick = System.currentTimeMillis(); answer("tick ${ticks++}") }
            delay(5)
        }
        var n = 0
        while (n < buf.size) {
            val b = pending.poll() ?: break
            buf[n++] = b
        }
        return n
    }

    override suspend fun write(data: ByteArray) {
        for (b in data) {
            if (b == '\n'.code.toByte()) { handle(line.toString().trim()); line.setLength(0) } else line.append(b.toInt().toChar())
        }
    }

    private fun answer(s: String) { for (b in (s + "\n").toByteArray()) pending.add(b) }

    private fun handle(cmd: String) {
        when {
            cmd.equals("*IDN?", true) -> answer("benchlink,Simulated serial instrument,0,1.0")
            cmd.uppercase().startsWith("VOLT ") -> volt = cmd.substring(5).trim().toDoubleOrNull() ?: volt
            cmd.equals("VOLT?", true) -> answer(volt.toString())
            cmd.equals("STREAM ON", true) -> streaming = true
            cmd.equals("STREAM FAST", true) -> fast = true
            cmd.equals("STREAM OFF", true) -> { streaming = false; fast = false }
            cmd.equals("OUTP OFF", true) -> volt = 0.0
            cmd.endsWith("?") -> answer(cmd.dropLast(1))
            else -> {}
        }
    }

    override fun close() { isOpen = false; pending.clear(); line.setLength(0) }
}
