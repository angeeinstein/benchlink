package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Generic SCPI instrument on a raw TCP socket (driver `scpi_raw`, as in the Python agent). */
open class ScpiDriver(deviceId: String, config: DeviceConfig) : Driver(deviceId, config) {
    override val vendor: String = config.str("vendor")?.takeIf { it.isNotEmpty() } ?: "generic"
    override val model: String = config.str("model")?.takeIf { it.isNotEmpty() } ?: "SCPI instrument"
    override val kind: String = config.str("kind")?.takeIf { it.isNotEmpty() } ?: "generic"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() } ?: defaultDescription
    protected open val defaultDescription = "Generic SCPI instrument on a raw TCP socket."
    override val supportsScpi = true

    val host: String = config.str("host")?.takeIf { it.isNotEmpty() } ?: throw ConfigException("device '$deviceId': host is required")
    val port: Int = config.num("port")?.toInt() ?: 5555
    val timeoutS: Double = config.num("timeout_s") ?: 5.0
    val scpiClient = ScpiClient(host, port, timeoutS = timeoutS, log = { Log.w(tag, it) })
    val emergencyStopCommands: List<String> =
        (options["emergency_stop_commands"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()

    init {
        action(ActionSpec("scpi", "Send a raw SCPI command; queries return the answer.", SCPI_SCHEMA, mutating = true)) { a ->
            val timeout = a.num("timeout_ms")?.let { it / 1000.0 }
            val ans = try {
                scpiClient.execute(a.str("command"), timeout)
            } catch (e: IllegalArgumentException) {
                throw ActionException(e.message ?: "invalid command")
            } catch (e: ScpiException) {
                throw ActionException("SCPI error: ${e.message}")
            }
            answerToContent(ans)
        }
        action(ActionSpec("identify", "Return the instrument identity (*IDN?).")) {
            scpi { queryText("*IDN?") }
        }
        action(ActionSpec("emergency_stop", "Put the instrument into its safe state (configured command list). Bypasses the queue.", mutating = true)) {
            if (emergencyStopCommands.isEmpty()) "No emergency stop commands are configured for this device; nothing was sent."
            else runEmergencyCommands(emergencyStopCommands)
        }
    }

    /** Run [block] on the instrument; SCPI errors become action errors. */
    protected suspend fun <T> scpi(block: suspend ScpiSession.() -> T): T = try {
        scpiClient.locked(block)
    } catch (e: ScpiException) {
        throw ActionException("SCPI error: ${e.message}")
    }

    /** Separate connection: never waits behind a long transfer on the main connection. */
    protected suspend fun runEmergencyCommands(cmds: List<String>): JsonObject {
        try {
            ScpiClient.oneShot(host, port, cmds, timeoutS = minOf(timeoutS, 3.0))
        } catch (e: ScpiException) {
            throw ActionException("emergency stop failed: ${e.message} (commands: $cmds)")
        }
        return Protocol.jsonContent(buildJsonObject { put("sent", JsonArray(cmds.map { JsonPrimitive(it) })) })
    }

    override suspend fun close() = scpiClient.close()

    companion object {
        const val BLOCK_INLINE_LIMIT = 256 * 1024

        val SCPI_SCHEMA: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("command") { put("type", "string"); put("maxLength", 4096) }
                putJsonObject("timeout_ms") { put("type", "integer"); put("minimum", 100); put("maximum", 600000) }
            }
            put("required", JsonArray(listOf(JsonPrimitive("command"))))
            put("additionalProperties", false)
        }

        /** A SCPI answer as protocol content (docs/PROTOCOL.md section 4). */
        fun answerToContent(answer: Answer?): List<JsonObject> {
            return when (answer) {
                null -> listOf(Protocol.text("OK"))
                is Answer.Text -> listOf(Protocol.text(answer.text))
                is Answer.Block -> {
                    val data = answer.data
                    val mime = Protocol.sniffImageMime(data)
                    when {
                        mime == "image/png" || mime == "image/jpeg" -> listOf(Protocol.image(data, mime))
                        data.size > BLOCK_INLINE_LIMIT -> listOf(Protocol.jsonContent(buildJsonObject {
                            put("block_bytes", data.size); put("head_base64", b64encode(data.copyOf(64)))
                        }))
                        else -> listOf(Protocol.jsonContent(buildJsonObject {
                            put("block_bytes", data.size); put("base64", b64encode(data))
                        }))
                    }
                }
            }
        }
    }
}

/** Driver registry: add new drivers here. */
object Drivers {
    /** Drivers of the Python agent that the app does not have (yet). */
    private val PC_ONLY = setOf("sim_psu", "camera")

    val factories: Map<String, (String, DeviceConfig) -> Driver> = linkedMapOf(
        "scpi_raw" to ::ScpiDriver,
        "rigol_mho" to ::RigolDriver,
    )

    fun create(dev: DeviceConfig): Driver {
        val f = factories[dev.driver] ?: throw ConfigException(
            if (dev.driver in PC_ONLY) "device '${dev.id}': driver '${dev.driver}' is not in this app yet; use driver = \"scpi_raw\""
            else "unknown driver '${dev.driver}' (available: ${factories.keys.sorted().joinToString(", ")})",
        )
        return f(dev.id, dev)
    }
}
