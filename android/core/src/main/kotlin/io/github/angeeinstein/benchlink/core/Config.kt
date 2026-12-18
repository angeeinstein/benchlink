package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tomlj.Toml
import org.tomlj.TomlArray
import org.tomlj.TomlTable
import java.io.File
import java.io.IOException

class ConfigException(message: String) : Exception(message)

/** One `[[device]]` section; [raw] holds all its keys (options included) as JSON. */
data class DeviceConfig(val id: String, val key: String, val driver: String, val raw: JsonObject) {
    fun str(name: String): String? = raw.strOrNull(name)
    fun num(name: String): Double? = raw.num(name)

    override fun toString() = "DeviceConfig(id=$id, driver=$driver)" // never the key
}

/** The agent configuration: the same agent.toml format as the Python agent (agent.example.toml). */
data class Config(
    val hubUrl: String,
    val keyInHello: Boolean = false,
    val logLevel: String = "INFO",
    val devices: List<DeviceConfig>,
) {
    companion object {
        /**
         * [defaultHost]: for a device whose `host` is missing or empty (the Android app passes
         * 127.0.0.1: it runs on the instrument itself, and the dashboard's PC config leaves it empty).
         */
        fun load(file: File, env: (String) -> String? = System::getenv, defaultHost: String? = null): Config {
            val text = try {
                file.readText(Charsets.UTF_8)
            } catch (e: IOException) {
                throw ConfigException("cannot read config file $file: ${e.message}")
            }
            return parse(text, file.absoluteFile.parentFile ?: File("."), env, defaultHost)
        }

        fun parse(text: String, base: File = File("."), env: (String) -> String? = System::getenv, defaultHost: String? = null): Config =
            fromJson(tomlToJson(text), base, env, defaultHost)

        /** TOML text as a JSON object (tables become objects, arrays of tables arrays). */
        fun tomlToJson(text: String): JsonObject {
            val res = Toml.parse(text)
            if (res.hasErrors()) {
                val e = res.errors().first()
                throw ConfigException("TOML error at line ${e.position()?.line() ?: "?"}: ${e.message}")
            }
            return tableToJson(res)
        }

        private fun tableToJson(t: TomlTable): JsonObject = JsonObject(t.keySet().associateWith { k -> valueToJson(t.get(listOf(k))) })

        private fun valueToJson(v: Any?): JsonElement = when (v) {
            null -> JsonNull
            is TomlTable -> tableToJson(v)
            is TomlArray -> JsonArray((0 until v.size()).map { valueToJson(v.get(it)) })
            is String -> JsonPrimitive(v)
            is Boolean -> JsonPrimitive(v)
            is Long -> JsonPrimitive(v)
            is Double -> JsonPrimitive(v)
            else -> JsonPrimitive(v.toString()) // dates and times
        }

        /** The hub's device address from what a person enters: the dashboard address (https://) works too. */
        fun hubUrl(raw: String?): String {
            var u = raw?.trim().orEmpty()
            if (u.startsWith("https://")) u = "wss://" + u.removePrefix("https://")
            else if (u.startsWith("http://")) u = "ws://" + u.removePrefix("http://")
            val host = if ("://" in u) u.substringAfter("://").substringBefore('/') else ""
            if (!(u.startsWith("ws://") || u.startsWith("wss://")) || host.isEmpty()) {
                throw ConfigException("[hub] url: enter your benchlink address, e.g. wss://benchlink.example.com " +
                    "(the dashboard address https://... works too; ws:// only for local tests)")
            }
            u = u.trimEnd('/')
            return if (u.endsWith("/device/connect")) u else "$u/device/connect"
        }

        fun fromJson(data: JsonObject, base: File = File("."), env: (String) -> String? = System::getenv, defaultHost: String? = null): Config {
            val hub = data["hub"] as? JsonObject ?: JsonObject(emptyMap())
            val url = hubUrl(hub.strOrNull("url"))
            val logging = data["logging"] as? JsonObject ?: JsonObject(emptyMap())
            val devices = data["device"] as? JsonArray
            if (devices == null || devices.isEmpty()) throw ConfigException("at least one [[device]] section is required")
            val seen = mutableSetOf<String>()
            val out = mutableListOf<DeviceConfig>()
            for (el in devices) {
                var dev = el as? JsonObject ?: throw ConfigException("[[device]] must be a table")
                if (defaultHost != null && dev.strOrNull("host").isNullOrBlank()) dev = JsonObject(dev + ("host" to JsonPrimitive(defaultHost)))
                val id = dev.strOrNull("id")
                if (id == null || !Protocol.DEVICE_ID_RE.matches(id)) {
                    throw ConfigException("invalid device id '${id ?: ""}' (lowercase letters, digits, '-', '_')")
                }
                if (!seen.add(id)) throw ConfigException("duplicate device id '$id'")
                val driver = dev.strOrNull("driver")?.takeIf { it.isNotEmpty() } ?: throw ConfigException("device '$id': driver is required")
                if (dev.bool("enabled") == false) continue
                out += DeviceConfig(id, resolveKey(id, dev, base, env), driver, dev)
            }
            if (out.isEmpty()) throw ConfigException("all devices are disabled")
            return Config(
                hubUrl = url,
                keyInHello = hub.bool("key_in_hello") ?: false,
                logLevel = (logging.strOrNull("level") ?: "INFO").uppercase(),
                devices = out,
            )
        }

        private fun resolveKey(id: String, dev: JsonObject, base: File, env: (String) -> String?): String {
            dev.strOrNull("key")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            dev.strOrNull("key_env")?.takeIf { it.isNotEmpty() }?.let { name ->
                return env(name)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw ConfigException("device '$id': environment variable $name is empty")
            }
            dev.strOrNull("key_file")?.takeIf { it.isNotEmpty() }?.let { name ->
                var f = File(if (name.startsWith("~/")) System.getProperty("user.home") + name.substring(1) else name)
                if (!f.isAbsolute) f = File(base, name)
                return try {
                    f.readText(Charsets.UTF_8).trim()
                } catch (e: IOException) {
                    throw ConfigException("device '$id': cannot read key_file: ${e.message}")
                }
            }
            throw ConfigException("device '$id': set one of key, key_env or key_file")
        }
    }
}
