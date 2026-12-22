package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Changes the app makes to its own configuration (written by pairing and the setup script). */
object ConfigEdit {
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

    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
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
