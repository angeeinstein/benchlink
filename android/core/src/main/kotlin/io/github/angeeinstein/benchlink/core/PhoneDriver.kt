package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An Android phone with the benchlink app as one device (driver = "phone"): its camera, sensors and
 * microphone are features of the same device instead of devices of their own.
 *
 *     [[device]]
 *     id = "phone"
 *     driver = "phone"
 *     key = "..."
 *     [device.options]
 *     features = ["camera", "sensors", "microphone"]   # default: every one this phone has
 *     [device.options.camera]        # the camera driver's options (CameraDriver)
 *     device = "back"
 *     [device.options.sensors]       # the sensors driver's options (SensorsDriver)
 *     location = false
 *     [device.options.microphone]    # the microphone driver's options (MicrophoneDriver)
 *     sample_rate = 16000
 *     # backend = "sim"              # simulated camera, sensors and microphone (tests)
 *
 * Each feature is the driver of its own (with its actions, traits, telemetry and events); the phone
 * offers them together. Two actions every feature has are combined: `get_info` answers with one
 * section per feature, `emergency_stop` stops every feature at once. A USB serial instrument at the
 * phone stays a device of its own (driver = "serial").
 */
class PhoneDriver(
    deviceId: String,
    config: DeviceConfig,
    /** feature name -> its driver, in [FEATURES] order. */
    val parts: Map<String, Driver>,
    phoneModel: String? = null,
) : Driver(deviceId, config) {
    override val vendor = "benchlink"
    override val model: String = config.str("model")?.takeIf { it.isNotEmpty() } ?: phoneModel ?: "Android phone"
    override val kind = "phone"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() }
        ?: if (parts.isEmpty()) "An Android phone with the benchlink app; it shares nothing yet (switched on in the app)."
        else "An Android phone with the benchlink app: ${parts.keys.joinToString(", ") { LABELS.getValue(it) }}."
    override val traits: List<String> = parts.values.flatMap { it.traits }.distinct()
    /** STOP only where one of the shared features switches something (the flash, the sound output, Bluetooth). */
    override val outputs: Boolean get() = parts.values.any { it.outputs }
    override val telemetryChannels: List<JsonObject> = parts.values.flatMap { it.telemetryChannels }

    init {
        for (p in parts.values) p.eventTarget = this
        val seen = mutableMapOf<String, String>()
        for ((feature, part) in parts) {
            for ((name, spec) in part.actionSpecs()) {
                if (name == "get_info" || name == "emergency_stop") continue
                seen[name]?.let { other -> throw ConfigException("device '$deviceId': action $name is in both $other and $feature") }
                seen[name] = feature
                action(spec) { a -> part.handle(name, a) }
            }
        }
        action(ActionSpec(
            "get_info",
            "What this phone offers: one section per feature (${parts.keys.joinToString(", ")}), each as the feature's own get_info.",
            ui = buildJsonObject { put("group", "Phone") },
        )) {
            buildJsonObject {
                put("features", JsonArray(parts.keys.map { JsonPrimitive(it) }))
                for ((feature, part) in parts) {
                    val content = part.handle("get_info", null)
                    put(feature, content.firstOrNull { it.str("type") == "json" }?.get("data") ?: JsonPrimitive(content.joinToString { it.str("text") }))
                }
            }
        }
        if (parts.isNotEmpty()) action(ActionSpec(
            "get_hardware",
            "What this phone's hardware can do, as Android tells it, for the features it shares: per camera the exposure, " +
                "ISO and focus ranges, RAW, frame rates and high-speed video; per sensor its name, fastest rate, " +
                "resolution and range; the microphones and their channels. Long; get_info has the short version.",
            ui = buildJsonObject { put("group", "Phone") },
        )) {
            buildJsonObject {
                put("model", model)
                for ((feature, part) in parts) {
                    try {
                        part.hardware()?.let { put(feature, it) }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) { // one feature's error must not hide the others
                        put(feature, buildJsonObject { put("error", e.message ?: e.javaClass.simpleName) })
                    }
                }
            }
        }
        action(ActionSpec("emergency_stop", "Stops every feature at once: the light off, a recording stopped.", mutating = true)) {
            // all at once: the camera may wait some seconds for a picture, the others must not wait for it
            val results = coroutineScope {
                parts.map { (feature, part) ->
                    feature to async { runCatching { part.handle("emergency_stop", null).joinToString(" ") { it.str("text") } } }
                }.map { (feature, d) -> feature to d.await() }
            }
            val failed = results.filter { it.second.isFailure }
            val text = results.joinToString("; ") { (f, r) -> "$f: " + (r.getOrNull() ?: "FAILED: ${r.exceptionOrNull()?.message}") }
            if (failed.isNotEmpty()) throw ActionException("emergency stop incomplete ($text)")
            text
        }
    }

    override suspend fun stopRecording(): String? = coroutineScope {
        // first what takes pictures or records for longer: ended before the camera, it does not take that for a failure
        val (long, short) = parts.entries.partition { it.value is SeriesDriver || it.value is SessionDriver || it.value is MeasureDriver }
        val all = listOf(long, short).flatMap { some -> some.map { (feature, part) -> feature to async { runCatching { part.stopRecording() } } }.map { (f, d) -> f to d.await() } }
        val failed = all.filter { it.second.isFailure }
        if (failed.isNotEmpty()) throw ActionException("not all of it stopped (${failed.joinToString("; ") { (f, r) -> "$f: ${r.exceptionOrNull()?.message}" }})")
        all.mapNotNull { it.second.getOrNull() }.joinToString(", ").ifEmpty { null }
    }

    override suspend fun readTelemetry(): JsonObject? {
        val merged = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        for ((feature, p) in parts) {
            if (p.telemetryChannels.isEmpty()) continue
            // one feature that cannot measure (the microphone without permission) must not stop the others
            try {
                p.readTelemetry()?.let { merged.putAll(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "telemetry of $feature: ${e.message}")
            }
        }
        return if (merged.isEmpty()) null else JsonObject(merged)
    }

    override suspend fun start() {
        for (p in parts.values) p.start()
    }

    override suspend fun close() {
        // in reverse: the measurements end before the sensors, microphone and camera they read
        for (p in parts.values.reversed()) runCatching { p.close() }.onFailure { Log.w(tag, "closing ${p.kind}: ${it.message}") }
    }

    companion object {
        val FEATURES = listOf("camera", "sensors", "microphone", "generator", "bluetooth")
        /** A phone without a features list (a configuration from before the app's switches): these, never an output. */
        val DEFAULT_FEATURES = listOf("camera", "sensors", "microphone")
        val LABELS = mapOf("camera" to "camera", "sensors" to "sensors", "microphone" to "microphone", "generator" to "signal output", "bluetooth" to "Bluetooth", "measure" to "measurements", "sessions" to "session recordings", "series" to "picture series")

        /**
         * The features a configured device has, with each one's options: a phone's listed (or, without
         * a list, all three: the app only knows the hardware once the driver runs), or the single
         * feature of the older drivers camera, sensors and microphone. Empty for other drivers.
         */
        fun featuresOf(dev: DeviceConfig): Map<String, JsonObject> {
            val opts = dev.raw["options"] as? JsonObject ?: JsonObject(emptyMap())
            return when (dev.driver) {
                in FEATURES -> mapOf(dev.driver to opts)
                "phone" -> (listedFeatures(dev) ?: DEFAULT_FEATURES).associateWith { partOptions(opts, it) }
                else -> emptyMap()
            }
        }

        /** The `features` list of a phone's options, checked; null when not given, empty: nothing shared (yet). */
        fun listedFeatures(dev: DeviceConfig): List<String>? {
            val opts = dev.raw["options"] as? JsonObject ?: return null
            val raw = opts["features"] ?: return null
            val list = (raw as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            if (list == null || list.any { it == null || it !in FEATURES }) {
                throw ConfigException("device '${dev.id}': features must be a list of ${FEATURES.joinToString(", ")}")
            }
            return list.filterNotNull().distinct()
        }

        /** The app's switches (Phone tab): what a phone shares; nothing unless switched on. */
        val SHARE_KEYS = listOf("camera", "camera.light", "sensors.motion", "sensors.compass", "sensors.light", "sensors.pressure", "sensors.battery", "microphone", "location", "generator", "bluetooth")

        /** The switches' first state for a configuration from before them: what its `features` list names, else nothing. */
        fun initialShare(dev: DeviceConfig): Set<String> {
            val listed = try { listedFeatures(dev) } catch (e: ConfigException) { null } ?: return emptySet()
            val opts = dev.raw["options"] as? JsonObject
            val out = mutableSetOf<String>()
            if ("camera" in listed) out += listOf("camera", "camera.light")
            if ("sensors" in listed) {
                out += SHARE_KEYS.filter { it.startsWith("sensors.") }
                if (((opts?.get("sensors") as? JsonObject)?.get("location") as? JsonPrimitive)?.content == "true") out += "location"
            }
            if ("microphone" in listed) out += "microphone"
            if ("generator" in listed) out += "generator"
            if ("bluetooth" in listed) out += "bluetooth"
            return out
        }

        /** The phone device as the switches make it: its features list and each one's options (light, sensor groups, location). */
        fun withShare(dev: DeviceConfig, on: Set<String>): DeviceConfig {
            val opts = dev.raw["options"] as? JsonObject ?: JsonObject(emptyMap())
            val groups = SensorsDriver.GROUPS.filter { "sensors.$it" in on }
            val features = buildList {
                if ("camera" in on) add("camera")
                if (groups.isNotEmpty() || "location" in on) add("sensors")
                if ("microphone" in on) add("microphone")
                if ("generator" in on) add("generator")
                if ("bluetooth" in on) add("bluetooth")
            }
            fun table(name: String) = opts[name] as? JsonObject ?: JsonObject(emptyMap())
            val newOpts = JsonObject(opts.filterKeys { it !in setOf("features", "camera", "sensors") } + mapOf(
                "features" to JsonArray(features.map { JsonPrimitive(it) }),
                "camera" to JsonObject(table("camera") + ("light" to JsonPrimitive("camera.light" in on))),
                "sensors" to JsonObject(table("sensors") + mapOf(
                    "sensors" to JsonArray(groups.map { JsonPrimitive(it) }),
                    "location" to JsonPrimitive("location" in on),
                )),
            ))
            return dev.copy(raw = JsonObject(dev.raw + ("options" to newOpts)))
        }

        /** A feature's options: its own table, plus the phone's backend unless the table has one. */
        fun partOptions(opts: JsonObject, feature: String): JsonObject {
            val own = opts[feature] as? JsonObject ?: JsonObject(emptyMap())
            val backend = opts["backend"]
            return if (backend != null && "backend" !in own) JsonObject(own + ("backend" to backend)) else own
        }

        /** The configuration a feature's driver gets: the phone's id and key, the feature's options. */
        fun partConfig(dev: DeviceConfig, feature: String): DeviceConfig {
            val opts = dev.raw["options"] as? JsonObject ?: JsonObject(emptyMap())
            val raw = dev.raw.filterKeys { it !in setOf("options", "description", "model", "driver") } +
                mapOf("driver" to JsonPrimitive(feature), "options" to partOptions(opts, feature))
            return DeviceConfig(dev.id, dev.key, feature, JsonObject(raw))
        }
    }
}
