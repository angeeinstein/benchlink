package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Connecting with a link from the dashboard (benchlink://connect?hub=…&id=…&key=…&type=phone): the
 * app checks it, asks, and adds the device to its configuration. The dashboard's link page
 * (worker/src/connect.ts) builds it from the part of its address after '#', which browsers never
 * send to a server.
 */
object ConnectLink {
    /** What a link connects: the hub's device address, the device's id and key, and what it is. */
    data class Link(val hubUrl: String, val id: String, val key: String, val driver: String) {
        override fun toString() = "Link(hub=$hubUrl, id=$id, driver=$driver)" // never the key
    }

    /** What applying a link changes, for the question before it. */
    data class Plan(val text: String, val replacesHub: String?, val replacesDevice: Boolean)

    private val KEY_RE = Regex("^[A-Za-z0-9_.-]{16,200}$")
    private val TYPES = mapOf("phone" to "phone", "serial" to "serial", "usbtmc" to "usbtmc")

    /** The link's parameters, checked; a ConfigException says what is wrong. */
    fun parse(params: Map<String, String?>): Link {
        val hub = try { Config.hubUrl(params["hub"]) } catch (e: ConfigException) { throw ConfigException("the link has no valid benchlink address") }
        val id = params["id"]?.trim().orEmpty()
        if (!Protocol.DEVICE_ID_RE.matches(id)) throw ConfigException("the link has no valid device id")
        val key = params["key"]?.trim().orEmpty()
        if (!KEY_RE.matches(key)) throw ConfigException("the link has no valid device key")
        val driver = TYPES[params["type"] ?: "phone"] ?: throw ConfigException("the link is for a kind of device this app does not know (${params["type"]})")
        return Link(hub, id, key, driver)
    }

    /**
     * The configuration with the link's device: added to [current] (the app's configuration file, or
     * null) when it connects to the same benchlink; with a device of the same id, its key (and kind)
     * replaced, its other settings kept; for another benchlink, a new configuration with only this
     * device.
     */
    fun plan(current: String?, link: Link): Plan {
        val data = current?.let { try { Config.tomlToJson(it) } catch (e: ConfigException) { null } }
        val oldHub = (data?.get("hub") as? JsonObject)?.strOrNull("url")?.let { try { Config.hubUrl(it) } catch (e: ConfigException) { null } }
        val fresh = JsonObject(mapOf(
            "hub" to JsonObject(mapOf("url" to JsonPrimitive(link.hubUrl))),
            "device" to JsonArray(listOf(device(null, link))),
        ))
        if (data == null || oldHub == null || oldHub != link.hubUrl) {
            return Plan(TomlWriter.write(fresh), if (data != null && oldHub != null) oldHub else null, false)
        }
        val devices = (data["device"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val same = devices.firstOrNull { it.strOrNull("id") == link.id }
        val out = if (same != null) devices.map { if (it === same) device(it, link) else it } else devices + device(null, link)
        return Plan(TomlWriter.write(JsonObject(data + ("device" to JsonArray(out)))), null, same != null)
    }

    /** The device's table: the link's id, key and kind; an existing one's other settings kept when it is the same kind. */
    private fun device(old: JsonObject?, link: Link): JsonObject {
        val keep = if (old != null && old.strOrNull("driver") == link.driver) old.filterKeys { it !in setOf("id", "driver", "key", "key_env", "key_file") } else emptyMap()
        return JsonObject(mapOf("id" to JsonPrimitive(link.id), "driver" to JsonPrimitive(link.driver), "key" to JsonPrimitive(link.key)) + keep)
    }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

    /**
     * The configuration [current] without the device [id] (removed in the app's Settings); its other
     * devices and settings stay. Null when it was the last one (that is not switched off): then there
     * is nothing left to run.
     */
    fun without(current: String, id: String): String? {
        val data = Config.tomlToJson(current)
        val devices = (data["device"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (devices.none { it.strOrNull("id") == id }) throw ConfigException("no device '$id' in this app's configuration")
        val rest = devices.filter { it.strOrNull("id") != id }
        // only devices switched off in the file (enabled = false) left: nothing to run either
        if (rest.none { (it["enabled"] as? JsonPrimitive)?.content != "false" }) return null
        return TomlWriter.write(JsonObject(data + ("device" to JsonArray(rest))))
    }
}

/**
 * A JSON object written as TOML, for configurations the app writes itself: top-level values, then
 * tables ([hub]), then arrays of tables ([[device]]) with their nested tables ([device.options]).
 * Strings, numbers, booleans and arrays of them; comments of the file it came from are not kept.
 */
object TomlWriter {
    fun write(o: JsonObject): String = buildString { table(this, emptyList(), o, arrayItem = false) }.trimStart()

    private fun table(sb: StringBuilder, path: List<String>, o: JsonObject, arrayItem: Boolean) {
        val plain = o.filterValues { !isTable(it) && !isTableArray(it) && it !is JsonNull }
        val tables = o.filterValues { isTable(it) }
        val arrays = o.filterValues { isTableArray(it) }
        if (path.isNotEmpty() && (plain.isNotEmpty() || arrayItem || tables.isEmpty() && arrays.isEmpty())) {
            sb.append('\n').append(if (arrayItem) "[[" else "[").append(path.joinToString(".") { key(it) }).append(if (arrayItem) "]]" else "]").append('\n')
        }
        for ((k, v) in plain) sb.append(key(k)).append(" = ").append(value(v)).append('\n')
        for ((k, v) in tables) table(sb, path + k, v as JsonObject, arrayItem = false)
        for ((k, v) in arrays) for (item in v as JsonArray) table(sb, path + k, item as JsonObject, arrayItem = true)
    }

    private fun isTable(v: JsonElement) = v is JsonObject
    private fun isTableArray(v: JsonElement) = v is JsonArray && v.isNotEmpty() && v.all { it is JsonObject }

    private fun key(k: String) = if (Regex("^[A-Za-z0-9_-]+$").matches(k)) k else string(k)

    private fun value(v: JsonElement): String = when (v) {
        is JsonPrimitive -> if (v.isString) string(v.content) else v.content
        is JsonArray -> v.joinToString(", ", "[", "]") { value(it) }
        is JsonObject -> v.entries.joinToString(", ", "{ ", " }") { (k, x) -> "${key(k)} = ${value(x)}" }
        else -> "\"\""
    }

    private fun string(s: String) = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c.code < 0x20 || c.code == 0x7f -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
}
