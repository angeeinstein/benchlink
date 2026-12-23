package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Log sink shared by the core. The CLI prints to stdout; the Android app adds Logcat and its log view. */
object Log {
    enum class Level { DEBUG, INFO, WARNING, ERROR }

    @Volatile var minLevel = Level.INFO
    @Volatile var sink: (Level, String, String) -> Unit = { level, tag, msg ->
        val t = System.currentTimeMillis() + java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis())
        val s = (t / 1000) % 86400
        println("%02d:%02d:%02d %-7s %s: %s".format(s / 3600, s / 60 % 60, s % 60, level.name, tag, msg))
    }

    fun log(level: Level, tag: String, msg: String) {
        if (level >= minLevel) sink(level, tag, msg)
    }

    fun d(tag: String, msg: String) = log(Level.DEBUG, tag, msg)
    fun i(tag: String, msg: String) = log(Level.INFO, tag, msg)
    fun w(tag: String, msg: String) = log(Level.WARNING, tag, msg)
    fun e(tag: String, msg: String) = log(Level.ERROR, tag, msg)
}

/** An error reported to the caller as the response's `error` text. */
class ActionException(message: String) : Exception(message)

val EMPTY_SCHEMA: JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(emptyMap()))
    put("additionalProperties", false)
}

val ACCESS_LEVELS = listOf("normal", "explicit", "dashboard", "none")

/** One manifest action (docs/PROTOCOL.md section 3.1). */
data class ActionSpec(
    val name: String,
    val description: String,
    val inputSchema: JsonObject = EMPTY_SCHEMA,
    val mutating: Boolean = false,
    val access: String = "normal",
    val confirm: Boolean = false,
    val ui: JsonObject? = null,
    val accessMin: String? = null,
    /** Keep the results in the measurement history although the action is mutating. */
    val history: Boolean = false,
    /** What the action uses (camera, microphone, sensors, location): the owner sets access per category. */
    val category: String? = null,
    /**
     * Arguments that make the action use another category too (argument name -> category): where one is
     * true, the hub also asks that category's choice for AI agents (a session's sound: the microphone's).
     */
    val uses: Map<String, String> = emptyMap(),
    /** For testing or service, not everyday use: listed by name only for AI agents, folded in the dashboard. */
    val advanced: Boolean = false,
) {
    init {
        require(Protocol.ACTION_NAME_RE.matches(name)) { "invalid action name '$name'" }
        require(access in ACCESS_LEVELS) { "action $name: access must be one of $ACCESS_LEVELS" }
        require(accessMin == null || (accessMin in ACCESS_LEVELS && ACCESS_LEVELS.indexOf(accessMin) < ACCESS_LEVELS.indexOf(access))) {
            "action $name: access_min must be a level looser than access"
        }
        require(category == null || (name != "emergency_stop" && CATEGORY_RE.matches(category))) {
            "action $name: category must be a short lowercase name (and emergency_stop has none)"
        }
    }

    companion object {
        val CATEGORY_RE = Regex("^[a-z][a-z0-9_]{0,31}$")
    }

    /** Optional fields only when set, as the Python agent. */
    fun manifestEntry(): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put("input_schema", inputSchema)
        put("mutating", mutating)
        if (access != "normal") put("access", access)
        if (accessMin != null) put("access_min", accessMin)
        if (confirm) put("confirm", true)
        if (history) put("history", true)
        if (advanced) put("advanced", true)
        if (category != null) put("category", category)
        if (uses.isNotEmpty()) put("uses", JsonObject(uses.mapValues { JsonPrimitive(it.value) }))
        if (ui != null) put("ui", ui)
    }
}

/**
 * A device driver: manifest fields plus actions. Subclasses register actions in their init block
 * with [action]; every driver has an `emergency_stop` action.
 */
abstract class Driver(val deviceId: String, val config: DeviceConfig) {
    abstract val vendor: String
    abstract val model: String
    abstract val kind: String
    open val description: String get() = config.str("description") ?: ""
    open val supportsScpi: Boolean = false
    /** Shared conventions this driver follows (ROADMAP.md), e.g. "telemetry/1". */
    open val traits: List<String> = emptyList()
    /**
     * Whether the device can switch something (an output, a light, a speaker, a connection): only
     * then the dashboard and the app show its STOP (docs/DEVICE_MODEL.md section 5). Sent as
     * `"outputs": false` in the manifest for devices that switch nothing.
     */
    open val outputs: Boolean get() = true
    /** The category of this driver's actions (camera, microphone, sensors, ...), unless an action names its own. */
    open val category: String? get() = null
    /** Telemetry channels; a driver that declares some implements [readTelemetry]. */
    open val telemetryChannels: List<JsonObject> = emptyList()
    open val defaultTelemetryPeriodS: Double = 1.0
    /** (width, height) of the instrument web control's screen this driver can relay, or null. */
    open val remoteScreenSize: Pair<Int, Int>? = null
    /** Ports where the instrument's web control may listen, tried in this order until one serves the screen. */
    open val webControlPorts: List<Int> = listOf(80)
    /** The order when the agent runs on the instrument itself (host 127.0.0.1); null: [webControlPorts]. */
    open val localWebControlPorts: List<Int>? = null

    /** What this device's hardware can do, as the system tells it (a phone's get_hardware); null: nothing to tell. */
    open suspend fun hardware(): JsonObject? = null

    protected val tag = "benchlink.$deviceId"
    val options: JsonObject get() = config.raw["options"] as? JsonObject ?: JsonObject(emptyMap())

    val telemetryPeriodS: Double
        get() = options.num("telemetry_period_s")?.let { maxOf(0.1, it) } ?: defaultTelemetryPeriodS

    /** ws:// address of the instrument's web control, if the owner switched the remote screen on. */
    val remoteScreenUrls: List<String>? by lazy {
        if (config.raw.bool("remote_screen") != true) return@lazy null
        if (remoteScreenSize == null) {
            Log.w(tag, "remote_screen = true is ignored: driver ${javaClass.simpleName} has no remote screen")
            return@lazy null
        }
        val host = config.str("host") ?: ""
        val local = host == "127.0.0.1" || host == "localhost" || host == "::1"
        val given = config.str("remote_screen_url")?.takeIf { it.isNotEmpty() }
        val urls = if (given != null) {
            listOf(given) // given: only this one
        } else {
            val name = if (local) "127.0.0.1" else host
            ((if (local) localWebControlPorts else null) ?: webControlPorts).map { p -> "ws://$name" + (if (p == 80) "" else ":$p") }
        }
        for (url in urls) {
            require((url.startsWith("ws://") || url.startsWith("wss://")) && url.substringAfter("://").isNotEmpty()) {
                "remote_screen_url must be ws://host[:port], not '$url'"
            }
        }
        urls
    }

    /** The first (preferred) of [remoteScreenUrls]. */
    val remoteScreenUrl: String? get() = remoteScreenUrls?.firstOrNull()

    private class Action(val spec: ActionSpec, val run: suspend (JsonObject) -> Any?)

    private val actions = LinkedHashMap<String, Action>()

    /** Register an action. [run] gets the validated arguments; see [normalizeContent] for results. */
    protected fun action(spec: ActionSpec, run: suspend (JsonObject) -> Any?) {
        val c = category
        actions[spec.name] = Action(if (spec.category == null && c != null && spec.name != "emergency_stop") spec.copy(category = c) else spec, run)
    }

    /** An action of the program running the driver rather than of the instrument (the app's
     *  app_update): added by the agent before the manifest is sent; never replaces one of the driver's. */
    fun addAgentAction(spec: ActionSpec, run: suspend (JsonObject) -> Any?) {
        require(spec.name !in actions) { "action ${spec.name} exists already in driver ${javaClass.simpleName}" }
        actions[spec.name] = Action(spec, run)
    }

    fun actionSpecs(): Map<String, ActionSpec> = actions.mapValues { it.value.spec }

    fun manifest(): JsonObject {
        check("emergency_stop" in actions) { "driver ${javaClass.simpleName} must implement emergency_stop" }
        return buildJsonObject {
            put("vendor", vendor)
            put("model", model)
            put("kind", kind)
            put("description", description)
            put("supports_scpi", supportsScpi)
            put("actions", JsonArray(actions.values.filter { it.spec.name != "scpi" }.map { it.spec.manifestEntry() }))
            if (traits.isNotEmpty()) put("traits", JsonArray(traits.map { JsonPrimitive(it) }))
            if (!outputs) put("outputs", false)
            if (telemetryChannels.isNotEmpty()) put("telemetry", JsonArray(telemetryChannels))
            val size = remoteScreenSize
            if (remoteScreenUrl != null && size != null) {
                put("remote_screen", buildJsonObject { put("codec", "h264"); put("width", size.first); put("height", size.second) })
            }
        }
    }

    suspend fun handle(actionName: String, args: JsonElement?): List<JsonObject> {
        val a = actions[actionName] ?: throw ActionException("unknown action '$actionName'")
        val validated = try {
            Protocol.validateArgs(args, a.spec.inputSchema)
        } catch (e: IllegalArgumentException) {
            throw ActionException(e.message ?: "invalid arguments")
        }
        return normalizeContent(a.run(validated))
    }

    // -- events and telemetry -------------------------------------------------------------------
    private val eventLock = Any()
    private val events = ArrayDeque<JsonObject>()
    /** Signalled when events are waiting (conflated: one wake-up for any number of events). */
    val eventSignal = Channel<Unit>(Channel.CONFLATED)

    /** A driver that is part of another one (a feature of [PhoneDriver]) sends its events there. */
    @Volatile var eventTarget: Driver? = null

    /** Queue an event for the hub; the oldest are dropped beyond [MAX_PENDING_EVENTS]. */
    fun emitEvent(name: String, data: JsonElement = JsonNull, level: String = "info", clears: List<String> = emptyList()) {
        eventTarget?.let { return it.emitEvent(name, data, level, clears) }
        synchronized(eventLock) {
            events.addLast(Protocol.event(name, data, level, clears))
            while (events.size > MAX_PENDING_EVENTS) events.removeFirst()
        }
        eventSignal.trySend(Unit)
        Log.log(if (level == "info") Log.Level.INFO else Log.Level.WARNING, tag, "event $name ($level): $data")
    }

    fun takeEvents(): List<JsonObject> = synchronized(eventLock) { events.toList().also { events.clear() } }

    fun requeueEvents(list: List<JsonObject>) {
        synchronized(eventLock) {
            for (e in list.asReversed()) events.addFirst(e)
            while (events.size > MAX_PENDING_EVENTS) events.removeFirst()
        }
        eventSignal.trySend(Unit)
    }

    /** Current values of the telemetry channels ({name: number|bool|null}), or null to skip. */
    open suspend fun readTelemetry(): JsonObject? = null

    open fun now(): Double = System.currentTimeMillis() / 1000.0

    /** Called once before the first connection. */
    open suspend fun start() {}

    /**
     * Ends what listens, films or takes pictures here, for a person at the device (the app's notification):
     * unlike emergency_stop also a session or a picture series, but no output and no connection. What ended, or null.
     */
    open suspend fun stopRecording(): String? = null

    /** Release resources. Must not send commands to the instrument (a camera switches off its own light). */
    open suspend fun close() {}

    companion object {
        const val MAX_PENDING_EVENTS = 100

        fun normalizeContent(result: Any?): List<JsonObject> = when {
            result == null || result == Unit -> listOf(Protocol.text("OK"))
            result is String -> listOf(Protocol.text(result))
            result is JsonObject && result.str("type") in setOf("text", "json", "image", "audio", "data") -> listOf(result)
            result is List<*> && result.isNotEmpty() && result.all { it is JsonObject && "type" in it } ->
                result.map { it as JsonObject }
            result is JsonElement -> listOf(Protocol.jsonContent(result))
            else -> throw IllegalArgumentException("unsupported action result ${result::class.simpleName}")
        }
    }
}

/** A JSON value from a list of strings (for manifests). */
fun jsonStrings(vararg s: String) = buildJsonArray { s.forEach { add(JsonPrimitive(it)) } }
