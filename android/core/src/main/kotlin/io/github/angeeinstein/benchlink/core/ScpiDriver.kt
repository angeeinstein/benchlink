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
            rawScpi(a.str("command"), a.num("timeout_ms")?.let { it / 1000.0 })
        }
        action(ActionSpec("identify", "Return the instrument identity (*IDN?).")) {
            scpi { queryText("*IDN?") }
        }
        action(ActionSpec("emergency_stop", "Put the instrument into its safe state (configured command list). Bypasses the queue.", mutating = true)) {
            if (emergencyStopCommands.isEmpty()) "No emergency stop commands are configured for this device; nothing was sent."
            else runEmergencyCommands(emergencyStopCommands)
        }
    }

    /** One raw SCPI command; a timeout is explained by the instrument's error queue if it can. */
    protected suspend fun rawScpi(command: String, timeoutS: Double?): List<JsonObject> {
        val ans = try {
            scpiClient.execute(command, timeoutS)
        } catch (e: IllegalArgumentException) {
            throw ActionException(e.message ?: "invalid command")
        } catch (e: ScpiTimeoutException) {
            // Instruments often do not answer an unknown query at all; their error queue says why.
            throw ActionException("SCPI error: ${e.message}${errorQueueNote()}")
        } catch (e: ScpiException) {
            throw ActionException("SCPI error: ${e.message}")
        }
        return answerToContent(ans)
    }

    private suspend fun errorQueueNote(): String {
        val err = try {
            scpiClient.queryText(":SYSTem:ERRor?", 2.0).trim()
        } catch (e: ScpiException) {
            return ""
        }
        if (err.isEmpty() || err.startsWith("0,") || err.startsWith("+0,")) return ""
        return "; the instrument reports: $err"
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

        /** The block as text if it is text (UTF-8, printable characters and line breaks), else null. */
        fun printableText(data: ByteArray): String? {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            val text = try {
                dec.decode(java.nio.ByteBuffer.wrap(data)).toString()
            } catch (_: java.nio.charset.CharacterCodingException) {
                return null
            }
            return text.takeIf { t -> t.all { it == '\r' || it == '\n' || it == '\t' || (!Character.isISOControl(it) && Character.getType(it) != Character.UNASSIGNED.toInt()) } }
        }

        /** A SCPI answer as protocol content (docs/PROTOCOL.md section 4). */
        fun answerToContent(answer: Answer?): List<JsonObject> {
            return when (answer) {
                null -> listOf(Protocol.text("OK"))
                is Answer.Text -> listOf(Protocol.text(answer.text))
                is Answer.Block -> {
                    val data = answer.data
                    val mime = Protocol.sniffImageMime(data)
                    val text = if (data.size <= BLOCK_INLINE_LIMIT) printableText(data) else null
                    when {
                        mime == "image/png" || mime == "image/jpeg" -> listOf(Protocol.image(data, mime))
                        text != null -> listOf(Protocol.text(text)) // e.g. a decoded bus table
                        data.size > BLOCK_INLINE_LIMIT -> listOf(Protocol.jsonContent(buildJsonObject {
                            put("block_bytes", data.size); put("head_base64", b64encode(data.copyOf(64)))
                            put("note", "binary block larger than ${BLOCK_INLINE_LIMIT / 1024} KiB: only its first 64 bytes are shown. " +
                                "For waveform data use the get_waveform action, which converts and summarises it.")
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
    private val PC_ONLY = setOf("sim_psu", "sim_sensors", "sim_microphone", "sim_phone")

    /** The phone's cameras, set by the app (Android's camera API); null where there is none (the JVM). */
    @Volatile var cameraSource: ((DeviceConfig) -> CameraSource)? = null

    /** The phone's sensors, set by the app (Android's sensor API); null where there are none (the JVM). */
    @Volatile var sensorSource: ((DeviceConfig) -> SensorSource)? = null

    /** Serial ports, set by the app (USB serial adapters on the phone's USB port); null where there are none (the JVM). */
    @Volatile var serialPort: ((DeviceConfig, SerialSettings) -> ByteTransport)? = null

    /** The phone's microphone, set by the app (Android's AudioRecord); null where there is none (the JVM). */
    @Volatile var audioSource: ((DeviceConfig) -> AudioSource)? = null

    /** The phone's audio output (headset jack, speaker), set by the app (Android's AudioTrack); null where there is none (the JVM). */
    @Volatile var audioSink: ((DeviceConfig) -> AudioSink)? = null

    /** USBTMC instruments at the phone's USB port, set by the app; null where there is none (the JVM). */
    @Volatile var usbtmc: ((DeviceConfig) -> UsbBulk)? = null

    /** The phone's Bluetooth, set by the app (Android's Bluetooth API); null where there is none (the JVM). */
    @Volatile var bluetooth: ((DeviceConfig) -> BluetoothSource)? = null

    /** Classic Bluetooth serial (SPP) to one address, set by the app: a serial instrument behind the phone (options.bluetooth). */
    @Volatile var btSerial: ((DeviceConfig, String) -> ByteTransport)? = null

    /** Where session recordings are kept, set by the app; null where there is no such place (the JVM). */
    @Volatile var sessionStore: (() -> SessionStore)? = null
    /** Where picture series are kept (the app); null: none are offered. */
    @Volatile var seriesStore: (() -> SessionStore)? = null

    val factories: Map<String, (String, DeviceConfig) -> Driver> = linkedMapOf(
        "scpi_raw" to ::ScpiDriver,
        "rigol_mho" to ::RigolDriver,
        "camera" to { id, dev -> CameraDriver(id, dev, cameraSourceFor(dev)) },
        "sensors" to { id, dev -> SensorsDriver(id, dev, sensorSourceFor(dev)) },
        "microphone" to { id, dev -> MicrophoneDriver(id, dev, audioSourceFor(dev)) },
        "generator" to { id, dev -> GeneratorDriver(id, dev, audioSinkFor(dev)) },
        "bluetooth" to { id, dev -> BluetoothDriver(id, dev, bluetoothFor(dev)) },
        // a USBTMC instrument: the serial driver's SCPI (scpi, identify, emergency_stop_commands) over USBTMC
        "usbtmc" to { id, dev -> SerialDriver(id, usbtmcConfig(dev), UsbtmcTransport(usbtmcFor(dev))) },
        "serial" to { id, dev -> SerialDriver(id, dev, serialPortFor(dev)) },
        "phone" to ::phone,
    )

    /**
     * A phone with its camera, sensors and microphone as one device. Listed features must work;
     * without a list, every feature this phone has (a phone without a camera simply has none).
     */
    private fun phone(id: String, dev: DeviceConfig): PhoneDriver {
        val listed = PhoneDriver.listedFeatures(dev)
        val parts = LinkedHashMap<String, Driver>()
        var model: String? = null
        // the microphone driver and the generator's frequency_response record one at a time
        val micLock = MicrophoneLock()
        var micSource: AudioSource? = null
        for (feature in listed ?: PhoneDriver.DEFAULT_FEATURES) {
            val sub = PhoneDriver.partConfig(dev, feature)
            val part: Driver? = try {
                when (feature) {
                    "camera" -> cameraSourceFor(sub).let { src -> model = model ?: src.model; CameraDriver(id, sub, src) }
                    "sensors" -> sensorSourceFor(sub).let { src ->
                        model = model ?: src.model
                        if (listed == null && src.available().isEmpty() && !src.hasLocation) null else SensorsDriver(id, sub, src)
                    }
                    // frequency_response also records: only with the microphone shared too
                    "bluetooth" -> BluetoothDriver(id, sub, bluetoothFor(sub))
                    "generator" -> GeneratorDriver(id, sub, audioSinkFor(sub), if ("microphone" in (listed ?: PhoneDriver.DEFAULT_FEATURES)) audioSourceFor(PhoneDriver.partConfig(dev, "microphone")) else null, micLock)
                    else -> audioSourceFor(sub).let { src -> model = model ?: src.model; micSource = src; MicrophoneDriver(id, sub, src, micLock) }
                }
            } catch (e: ConfigException) {
                if (listed != null) throw e
                Log.i("benchlink.$id", "phone: no $feature here (${e.message})")
                null
            }
            if (part != null) parts[feature] = part
        }
        // measurements on whatever the phone shares of its sensors, microphone and camera
        val sensors = parts["sensors"] as? SensorsDriver
        val camera = parts["camera"] as? CameraDriver
        if (sensors?.sharedKinds?.isNotEmpty() == true || micSource != null || camera?.canStream == true) {
            parts["measure"] = MeasureDriver(id, PhoneDriver.partConfig(dev, "measure"), sensors, micSource, micLock, camera)
        }
        // recordings of an hour, in files on the phone: only where the program has a place for them (the app)
        sessionStore?.let { store ->
            if (sensors?.sharedKinds?.isNotEmpty() == true || sensors?.canLocate == true || micSource != null || parts["bluetooth"] != null) {
                parts["sessions"] = SessionDriver(id, PhoneDriver.partConfig(dev, "sessions"), store(), sensors, micSource, micLock, parts["bluetooth"] as? BluetoothDriver)
            }
        }
        // pictures over hours, in files on the phone too
        if (camera?.canSeries == true) seriesStore?.let { parts["series"] = SeriesDriver(id, PhoneDriver.partConfig(dev, "series"), it(), camera) }
        if (parts.isEmpty() && listed == null) {
            throw ConfigException("device '$id': this program has none of a phone's features (camera, sensors, microphone); backend = \"sim\" gives simulated ones")
        }
        return PhoneDriver(id, dev, parts, model)
    }

    private fun serialPortFor(dev: DeviceConfig): ByteTransport {
        val opts = dev.raw["options"] as? kotlinx.serialization.json.JsonObject
        val settings = SerialDriver.settings(dev)
        // a Bluetooth serial device (an HC-05 module, a meter) instead of a USB adapter
        opts?.strOrNull("bluetooth")?.takeIf { it.isNotBlank() }?.let { addr ->
            val a = addr.uppercase()
            if (!BluetoothDriver.ADDRESS_RE.matches(a)) throw ConfigException("device '${dev.id}': bluetooth must be an address like AA:BB:CC:DD:EE:FF")
            return btSerial?.invoke(dev, a)
                ?: throw ConfigException("device '${dev.id}': this program has no Bluetooth (the benchlink app on a phone has)")
        }
        return when (val backend = opts?.strOrNull("backend") ?: "auto") {
            "sim" -> SimSerialTransport()
            "auto", "android" -> serialPort?.invoke(dev, settings)
                ?: throw ConfigException("device '${dev.id}': this program has no serial ports (the benchlink app on a phone has, with a USB serial adapter); backend = \"sim\" gives a simulated instrument")
            else -> throw ConfigException("device '${dev.id}': serial backend must be auto, android or sim (not '$backend')")
        }
    }

    /** A USBTMC device as the serial driver takes it: SCPI always, and its own name and description. */
    private fun usbtmcConfig(dev: DeviceConfig): DeviceConfig {
        val opts = dev.raw["options"] as? kotlinx.serialization.json.JsonObject ?: kotlinx.serialization.json.JsonObject(emptyMap())
        val extra = buildMap<String, kotlinx.serialization.json.JsonElement> {
            if (dev.str("model").isNullOrEmpty()) put("model", kotlinx.serialization.json.JsonPrimitive("USB instrument (USBTMC)"))
            if (dev.str("description").isNullOrEmpty()) put("description", kotlinx.serialization.json.JsonPrimitive("An instrument on the phone's USB port (USBTMC: SCPI over USB, as Rigol, Siglent and Keysight instruments offer)."))
            put("options", kotlinx.serialization.json.JsonObject(opts + ("scpi" to kotlinx.serialization.json.JsonPrimitive(true))))
        }
        return dev.copy(raw = kotlinx.serialization.json.JsonObject(dev.raw + extra))
    }

    private fun usbtmcFor(dev: DeviceConfig): UsbBulk {
        val opts = dev.raw["options"] as? kotlinx.serialization.json.JsonObject
        return when (val backend = opts?.strOrNull("backend") ?: "auto") {
            "sim" -> SimUsbtmc()
            "auto", "android" -> usbtmc?.invoke(dev)
                ?: throw ConfigException("device '${dev.id}': this program has no USB host (the benchlink app on a phone has); backend = \"sim\" simulates an instrument")
            else -> throw ConfigException("device '${dev.id}': usbtmc backend must be auto, android or sim (not '$backend')")
        }
    }

    private fun bluetoothFor(dev: DeviceConfig): BluetoothSource {
        val opts = dev.raw["options"] as? kotlinx.serialization.json.JsonObject
        return when (val backend = opts?.strOrNull("backend") ?: "auto") {
            "sim" -> SimBluetooth()
            "auto", "android" -> bluetooth?.invoke(dev)
                ?: throw ConfigException("device '${dev.id}': this program has no Bluetooth (the benchlink app on a phone has); backend = \"sim\" simulates two devices")
            else -> throw ConfigException("device '${dev.id}': bluetooth backend must be auto, android or sim (not '$backend')")
        }
    }

    private fun audioSinkFor(dev: DeviceConfig): AudioSink {
        val opts = dev.raw["options"] as? kotlinx.serialization.json.JsonObject
        return when (val backend = opts?.strOrNull("backend") ?: "auto") {
            "sim" -> SimAudioSink()
            "auto", "android" -> audioSink?.invoke(dev)
                ?: throw ConfigException("device '${dev.id}': this program has no audio output (the benchlink app on a phone has); backend = \"sim\" plays nowhere")
            else -> throw ConfigException("device '${dev.id}': generator backend must be auto, android or sim (not '$backend')")
        }
    }

    private fun audioSourceFor(dev: DeviceConfig): AudioSource {
        val opts = dev.raw["options"] as? kotlinx.serialization.json.JsonObject
        return when (val backend = opts?.strOrNull("backend") ?: "auto") {
            "sim" -> SimAudioSource()
            "auto", "android" -> audioSource?.invoke(dev)
                ?: throw ConfigException("device '${dev.id}': this program has no microphone (the benchlink app on a phone has); backend = \"sim\" gives a test sound")
            else -> throw ConfigException("device '${dev.id}': microphone backend must be auto, android or sim (not '$backend')")
        }
    }

    private fun sensorSourceFor(dev: DeviceConfig): SensorSource {
        val opts = dev.raw["options"] as? kotlinx.serialization.json.JsonObject
        return when (val backend = opts?.strOrNull("backend") ?: "auto") {
            "sim" -> SimSensorSource()
            "auto", "android" -> sensorSource?.invoke(dev)
                ?: throw ConfigException("device '${dev.id}': this program has no sensors (the benchlink app on a phone has); backend = \"sim\" gives simulated ones")
            else -> throw ConfigException("device '${dev.id}': sensors backend must be auto, android or sim (not '$backend')")
        }
    }

    private fun cameraSourceFor(dev: DeviceConfig): CameraSource {
        val opts = dev.raw["options"] as? kotlinx.serialization.json.JsonObject
        return when (val backend = opts?.strOrNull("backend") ?: "auto") {
            // light = true: the simulated camera has a light too (the measurement engine's tests)
            "sim" -> SimCameraSource(light = opts?.get("light")?.let { it is kotlinx.serialization.json.JsonPrimitive && it.content == "true" } == true)
            "auto", "android" -> cameraSource?.invoke(dev)
                ?: throw ConfigException("device '${dev.id}': this program has no camera access (the benchlink app on a phone has); backend = \"sim\" gives a test picture")
            else -> throw ConfigException("device '${dev.id}': camera backend must be auto, android or sim (not '$backend')")
        }
    }

    fun create(dev: DeviceConfig): Driver {
        // the simulators of the PC agent are not in the app: say so instead of polling 127.0.0.1
        if (dev.raw["simulate"].let { it is kotlinx.serialization.json.JsonPrimitive && it.content == "true" }) {
            throw ConfigException("device '${dev.id}': the simulated scope (simulate = true) runs only in the PC agent")
        }
        val f = factories[dev.driver] ?: throw ConfigException(
            if (dev.driver == "sim_psu") "device '${dev.id}': the simulated power supply (sim_psu) runs only in the PC agent"
            else if (dev.driver == "sim_sensors") "device '${dev.id}': the simulated sensors (sim_sensors) run only in the PC agent; on a phone use driver = \"sensors\""
            else if (dev.driver == "sim_microphone") "device '${dev.id}': the simulated microphone (sim_microphone) runs only in the PC agent; on a phone use driver = \"microphone\""
            else if (dev.driver == "sim_phone") "device '${dev.id}': the simulated phone (sim_phone) runs only in the PC agent; on a phone use driver = \"phone\""
            else if (dev.driver in PC_ONLY) "device '${dev.id}': driver '${dev.driver}' runs only in the PC agent"
            else "unknown driver '${dev.driver}' (available: ${factories.keys.sorted().joinToString(", ")})",
        )
        return f(dev.id, dev)
    }
}
