// benchlink protocol v1 (docs/PROTOCOL.md): message builders, chunking, argument checks, backoff.
// The same rules as the Python agent (agent/benchlink_agent/protocol.py); the tests compare both.
package io.github.angeeinstein.benchlink.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.math.min
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import kotlin.random.Random

object Protocol {
    /** Now, by this device's clock, as text (UTC). */
    fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    const val VERSION = 1
    const val PING_FRAME = """{"type":"ping"}"""
    const val PONG_FRAME = """{"type":"pong"}"""
    const val DEFAULT_CHUNK_BYTES = 49152
    const val DEFAULT_MAX_FRAME_BYTES = 262144
    const val DEFAULT_PING_INTERVAL_S = 20.0
    const val DEFAULT_OFFLINE_AFTER_S = 60.0

    val DEVICE_ID_RE = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
    val ACTION_NAME_RE = Regex("^[a-z][a-z0-9_]{0,63}$")

    const val CLOSE_NORMAL = 1000
    const val CLOSE_PROTOCOL = 4400
    const val CLOSE_UNAUTHORIZED = 4401
    const val CLOSE_REVOKED = 4403
    const val CLOSE_TIMEOUT = 4408
    const val CLOSE_REPLACED = 4409
    const val CLOSE_TOO_LARGE = 4413

    /** Binary frames (PROTOCOL.md section 3.11): type 0x01, the stream id (uint16, big-endian), H.264. */
    const val SCREEN_DATA = 0x01
    private val SLOW_RETRY_CODES = setOf(CLOSE_UNAUTHORIZED, CLOSE_REVOKED, CLOSE_REPLACED)
    val CLOSE_TEXT = mapOf(
        CLOSE_NORMAL to "disconnected",
        CLOSE_PROTOCOL to "protocol error",
        CLOSE_UNAUTHORIZED to "key rejected: wrong or revoked key, or the device was deleted (dashboard: Manage → New key)",
        CLOSE_REVOKED to "key revoked",
        CLOSE_TIMEOUT to "timed out",
        CLOSE_REPLACED to "replaced by another connection with the same device id",
        CLOSE_TOO_LARGE to "message too large",
    )

    val json = Json { encodeDefaults = true; explicitNulls = true }

    /** Compact JSON. Non-finite numbers are already null (see [num]). */
    fun dumps(msg: JsonElement): String = json.encodeToString(JsonElement.serializer(), msg)

    /** A message with a string "type", or an error. */
    fun parse(frame: String): JsonObject {
        val el = try {
            json.parseToJsonElement(frame)
        } catch (e: Exception) {
            throw IllegalArgumentException("not JSON: ${e.message}")
        }
        val obj = el as? JsonObject ?: throw IllegalArgumentException("message must be a JSON object with a string 'type'")
        val t = obj["type"] as? JsonPrimitive
        if (t == null || !t.isString) throw IllegalArgumentException("message must be a JSON object with a string 'type'")
        return obj
    }

    /** A number for JSON: NaN and infinities become null (the hub's JSON.parse refuses them). */
    fun num(v: Double): JsonElement = if (v.isFinite()) JsonPrimitive(v) else JsonNull

    // -- content ---------------------------------------------------------------------------------
    fun text(t: String) = buildJsonObject { put("type", "text"); put("text", t) }
    fun jsonContent(data: JsonElement) = buildJsonObject { put("type", "json"); put("data", data) }
    fun image(data: ByteArray, mimeType: String = "image/png") = buildJsonObject {
        put("type", "image"); put("mime_type", mimeType); put("data", b64encode(data))
    }

    /** A piece of a file for the dashboard (never for AI agents: the hub leaves it out there). */
    fun data(data: ByteArray, mimeType: String = "application/octet-stream") = buildJsonObject {
        put("type", "data"); put("mime_type", mimeType); put("data", b64encode(data))
    }

    /** A whole file with its name, e.g. a CSV (PROTOCOL.md section 3.5). */
    fun file(name: String, data: ByteArray, mimeType: String = "application/octet-stream") = buildJsonObject {
        put("type", "file"); put("name", name); put("mime_type", mimeType); put("data", b64encode(data))
    }

    /** A recording, e.g. a WAV from a phone's microphone (PROTOCOL.md section 3.5). */
    fun audio(data: ByteArray, mimeType: String = "audio/wav") = buildJsonObject {
        put("type", "audio"); put("mime_type", mimeType); put("data", b64encode(data))
    }

    fun sniffImageMime(data: ByteArray): String? = when {
        data.startsWith(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)) -> "image/png"
        data.startsWith(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())) -> "image/jpeg"
        data.startsWith(byteArrayOf('B'.code.toByte(), 'M'.code.toByte())) -> "image/bmp"
        else -> null
    }

    private fun ByteArray.startsWith(p: ByteArray) = size >= p.size && p.indices.all { this[it] == p[it] }

    // -- messages --------------------------------------------------------------------------------
    /** [features]: optional hub messages this device understands (PROTOCOL.md 3.1), e.g. telemetry_live. */
    fun hello(deviceId: String, agentVersion: String, manifest: JsonObject, key: String?, features: List<String> = emptyList()) = buildJsonObject {
        put("type", "hello")
        put("protocol", VERSION)
        put("device_id", deviceId)
        put("agent_version", agentVersion)
        put("manifest", manifest)
        if (!key.isNullOrEmpty()) put("key", key)
        if (features.isNotEmpty()) put("features", JsonArray(features.map { JsonPrimitive(it) }))
    }

    val EVENT_LEVELS = listOf("info", "warning", "alarm")

    /** [clears]: names of earlier events this one resolves (e.g. protection_reset clears protection_tripped). */
    fun event(name: String, data: JsonElement = JsonNull, level: String = "info", clears: List<String> = emptyList()): JsonObject {
        require(level in EVENT_LEVELS) { "event level must be one of $EVENT_LEVELS" }
        return buildJsonObject {
            put("type", "event"); put("name", name); put("data", data); put("level", level)
            if (clears.isNotEmpty()) put("clears", JsonArray(clears.map { JsonPrimitive(it) }))
        }
    }

    fun error(code: String, message: String, id: String? = null) = buildJsonObject {
        put("type", "error"); put("code", code); put("message", message)
        if (id != null) put("id", id)
    }

    private fun utf8Len(s: String) = s.toByteArray(Charsets.UTF_8).size

    private fun itemPayload(item: JsonObject): ByteArray = when (item.str("type")) {
        "image", "audio", "data", "file" -> b64decode(item.str("data"))
        "text" -> item.str("text").toByteArray(Charsets.UTF_8)
        "json" -> dumps(item["data"] ?: JsonNull).toByteArray(Charsets.UTF_8)
        else -> throw IllegalArgumentException("cannot chunk content type '${item.str("type")}'")
    }

    /** The frames for one response; the largest content item is sent in chunks if needed. */
    fun responseFrames(
        id: String,
        ok: Boolean,
        content: List<JsonObject>,
        error: String? = null,
        chunkBytes: Int = DEFAULT_CHUNK_BYTES,
        maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
    ): List<String> {
        fun msg(items: List<JsonElement>, chunks: Int?) = buildJsonObject {
            put("type", "response"); put("id", id); put("ok", ok)
            put("content", JsonArray(items))
            if (error != null) put("error", error)
            if (chunks != null) put("chunks", chunks)
        }
        val limit = maxFrameBytes - 1024 // safety margin
        // a large file is not written out as a whole first: an app on an old device has little memory
        val long = { i: JsonObject -> i.str("data").length + i.str("text").length }
        if (content.sumOf(long) <= limit) {
            val frame = dumps(msg(content, null))
            if (utf8Len(frame) <= limit) return listOf(frame)
        }

        val items = content.toMutableList()
        val big = items.indices.maxBy { i -> long(items[i]).takeIf { it > limit } ?: dumps(items[i]).length }
        val payload = itemPayload(items[big])
        items[big] = JsonObject(items[big].filterKeys { it != "data" && it != "text" } + ("chunked" to JsonPrimitive(true)))
        val n = maxOf(1, (payload.size + chunkBytes - 1) / chunkBytes)
        val head = dumps(msg(items, n))
        require(utf8Len(head) <= limit) { "response too large even after chunking one item; return less content" }
        return object : AbstractList<String>() { // each made when it is sent, not all at once
            override val size = n + 1
            override fun get(index: Int): String {
                if (index == 0) return head
                val part = payload.copyOfRange((index - 1) * chunkBytes, min(payload.size, index * chunkBytes))
                return dumps(buildJsonObject {
                    put("type", "chunk"); put("id", id); put("seq", index - 1); put("data_b64", b64encode(part))
                })
            }
        }
    }

    /** A telemetry message (PROTOCOL.md section 3.10): samples as (unix seconds, {channel: value}). */
    fun telemetry(samples: List<Pair<Double, JsonObject>>): JsonObject {
        fun t(v: Double) = JsonPrimitive(Math.round(v * 1000) / 1000.0)
        if (samples.size == 1) return buildJsonObject { put("type", "telemetry"); put("t", t(samples[0].first)); put("values", samples[0].second) }
        return buildJsonObject {
            put("type", "telemetry")
            put("samples", buildJsonArray { for ((ts, v) in samples) add(buildJsonObject { put("t", t(ts)); put("values", v) }) })
        }
    }

    /** Serialized telemetry messages of at most [maxBytes] each: samples are split by size. */
    fun telemetryFrames(samples: List<Pair<Double, JsonObject>>, maxBytes: Int): List<String> {
        val overhead = utf8Len(dumps(buildJsonObject { put("type", "telemetry"); put("samples", JsonArray(emptyList())) }))
        val frames = mutableListOf<String>()
        var chunk = mutableListOf<Pair<Double, JsonObject>>()
        var size = overhead
        for ((ts, values) in samples) {
            val n = utf8Len(dumps(buildJsonObject { put("t", Math.round(ts * 1000) / 1000.0); put("values", values) })) + 1
            if (n + overhead > maxBytes) throw IllegalArgumentException("one telemetry sample is larger than $maxBytes bytes")
            if (chunk.isNotEmpty() && size + n > maxBytes) {
                frames += dumps(telemetry(chunk))
                chunk = mutableListOf(); size = overhead
            }
            chunk += ts to values
            size += n
        }
        if (chunk.isNotEmpty()) frames += dumps(telemetry(chunk))
        return frames
    }

    // -- arguments (a small JSON Schema subset, as the Python agent and the hub) -------------------
    /** Checks args against a flat object schema and fills in defaults; throws IllegalArgumentException. */
    fun validateArgs(args: JsonElement?, schema: JsonObject): JsonObject {
        val a = when (args) {
            null, JsonNull -> JsonObject(emptyMap())
            is JsonObject -> args
            else -> throw IllegalArgumentException("args must be an object")
        }
        val props = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
        (schema["required"] as? JsonArray)?.forEach { r ->
            val name = r.jsonPrimitive.content
            if (name !in a) throw IllegalArgumentException("missing required argument '$name'")
        }
        if ((schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull == false) {
            val extra = a.keys - props.keys
            if (extra.isNotEmpty()) throw IllegalArgumentException("unknown argument(s): ${extra.sorted().joinToString(", ")}")
        }
        val out = a.toMutableMap()
        for ((name, specEl) in props) {
            val spec = specEl.jsonObject
            if (name !in out) {
                spec["default"]?.let { out[name] = it }
                continue
            }
            var v = out[name]!!
            val typ = (spec["type"] as? JsonPrimitive)?.content
            if (typ != null) {
                v = checkType(name, typ, v)
                out[name] = v
            }
            (spec["enum"] as? JsonArray)?.let { choices ->
                val given = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (given != null) {
                    choices.firstOrNull { it is JsonPrimitive && it.isString && it.content.equals(given, ignoreCase = true) }?.let { v = it; out[name] = it }
                }
                if (v !in choices) throw IllegalArgumentException("argument '$name' must be one of ${pyRepr(choices)}")
            }
            val x = (v as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
            spec.num("minimum")?.let { if (x != null && x < it) throw IllegalArgumentException("argument '$name' must be >= ${fmt(it)}") }
            spec.num("maximum")?.let { if (x != null && x > it) throw IllegalArgumentException("argument '$name' must be <= ${fmt(it)}") }
            val sv = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
            spec.num("maxLength")?.let { if (sv != null && sv.length > it) throw IllegalArgumentException("argument '$name' is too long") }
        }
        return JsonObject(out)
    }

    /** A list as Python prints it (['A', 'B']), so error texts match the Python agent. */
    private fun pyRepr(list: JsonArray): String = list.joinToString(", ", "[", "]") { el ->
        val p = el as? JsonPrimitive
        when {
            p == null || p is JsonNull -> if (p is JsonNull) "None" else el.toString()
            p.isString -> if ('\'' in p.content && '"' !in p.content) "\"${p.content}\"" else "'" + p.content.replace("\\", "\\\\").replace("'", "\\'") + "'"
            p.content == "true" -> "True"
            p.content == "false" -> "False"
            else -> p.content
        }
    }

    private fun fmt(d: Double) = if (d == Math.floor(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString()

    private fun checkType(name: String, typ: String, v: JsonElement): JsonElement {
        val p = v as? JsonPrimitive
        val bad = IllegalArgumentException("argument '$name' must be $typ")
        return when (typ) {
            "string" -> if (p != null && p.isString) v else throw bad
            "boolean" -> if (p != null && !p.isString && p.booleanOrNull != null) v else throw bad
            "integer" -> {
                if (p == null || p.isString || p.booleanOrNull != null) throw bad
                p.longOrNull?.let { return JsonPrimitive(it) }
                val d = p.doubleOrNull ?: throw bad
                if (d == Math.floor(d) && d.isFinite()) JsonPrimitive(d.toLong()) else throw bad
            }
            "number" -> if (p != null && !p.isString && p.booleanOrNull == null && p.doubleOrNull != null) v else throw bad
            "object" -> if (v is JsonObject) v else throw bad
            "array" -> if (v is JsonArray) v else throw bad
            else -> v
        }
    }

    /** Seconds to wait before reconnect attempt [attempt] (0, 1, ...). */
    fun backoffDelay(attempt: Int, closeCode: Int?, rng: () -> Double = { Random.nextDouble() }): Double {
        if (closeCode in SLOW_RETRY_CODES) return 60.0
        val base = min(60.0, Math.pow(2.0, min(attempt, 10).toDouble()))
        return base * (0.5 + 0.5 * rng())
    }
}

// Base64 through okio (OkHttp's I/O library): java.util.Base64 needs Android 8, the scope has 7.1.
fun b64encode(data: ByteArray): String = data.toByteString().base64()

fun b64decode(s: String): ByteArray = s.decodeBase64()?.toByteArray() ?: throw IllegalArgumentException("invalid base64")

/** A string member ("" when missing or not a string). */
fun JsonObject.str(key: String): String = strOrNull(key) ?: ""

fun JsonObject.strOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull

fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
