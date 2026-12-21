package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Pairing (docs/DEVICE_MODEL.md section 1, docs/PROTOCOL.md section 2.1): a one-time link from the
 * dashboard gives this app its device id and key, with no file. The link comes as
 * `benchlink://pair?hub=wss://host&t=<secret>` (from the link's page, a QR code's browser) or as the
 * link itself, `https://host/device/connect/pair#<secret>` (pasted). The app asks first, then sends
 * the secret and the name it suggests; benchlink answers with the new device's id and key.
 */
object PairLink {
    /** Where to pair: benchlink's device address, the request's address and the link's secret. */
    data class Target(val hubUrl: String, val pairUrl: String, val token: String) {
        val host: String get() = hubUrl.substringAfter("://").substringBefore('/')
        override fun toString() = "Target(hub=$hubUrl)" // never the secret
    }

    /** What benchlink answered: the new device. */
    data class Paired(val deviceId: String, val key: String, val label: String) {
        override fun toString() = "Paired(id=$deviceId)" // never the key
    }

    /** What pairing changes in the configuration, for the question before it. */
    data class Plan(val text: String, val replacesHub: String?, val replacesPhones: List<String>)

    private val TOKEN_RE = Regex("^[A-Za-z0-9_-]{22}$")
    private val KEY_RE = Regex("^[A-Za-z0-9_.-]{16,200}$")
    const val PATH = "/device/connect/pair"

    /** A pairing link in either form, checked; null when [text] is no pairing link at all. Throws ConfigException for a broken one. */
    fun parse(text: String): Target? {
        val s = text.trim()
        val (hub, token) = when {
            s.startsWith("benchlink://pair") -> {
                val q = s.substringAfter('?', "").substringBefore('#')
                val params = q.split('&').filter { '=' in it }.associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=')) }
                (params["hub"] ?: throw ConfigException("the pairing link has no benchlink address")) to params["t"].orEmpty()
            }
            (s.startsWith("https://") || s.startsWith("http://")) && s.substringBefore('#').trimEnd('/').endsWith(PATH) ->
                s.substringBefore('#').removeSuffix("/").removeSuffix(PATH) to s.substringAfter('#', "")
            else -> return null
        }
        val hubUrl = try { Config.hubUrl(hub) } catch (e: ConfigException) { throw ConfigException("the pairing link has no valid benchlink address") }
        if (!TOKEN_RE.matches(token)) throw ConfigException("the pairing link is incomplete: copy it again from the dashboard")
        val base = hubUrl.removeSuffix("/device/connect").replaceFirst("wss://", "https://").replaceFirst("ws://", "http://")
        // OkHttp has to accept the address too (a port that is no number, ...): an invalid link, not a crash later
        (base + PATH).toHttpUrlOrNull() ?: throw ConfigException("the pairing link has no valid benchlink address")
        return Target(hubUrl, base + PATH, token)
    }

    private fun decode(s: String) = try {
        java.net.URLDecoder.decode(s, "UTF-8")
    } catch (e: IllegalArgumentException) { // a broken %-escape: an invalid link, not a crash
        throw ConfigException("the pairing link is broken: copy it again from the dashboard")
    }

    private val client: OkHttpClient by lazy {
        DeviceLink.defaultClient.newBuilder().readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    }

    /** Pairs: sends the secret, this device's name and label; the new device's id and key, or a ConfigException with benchlink's reason. Blocking. */
    fun pair(target: Target, name: String, label: String = "", http: OkHttpClient = client): Paired {
        val body = JsonObject(mapOf("token" to JsonPrimitive(target.token), "name" to JsonPrimitive(name.take(100)), "label" to JsonPrimitive(label.take(100))))
        val url = target.pairUrl.toHttpUrlOrNull() ?: throw ConfigException("the pairing link has no valid benchlink address")
        val req = Request.Builder().url(url).post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val (code, text) = try {
            http.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
        } catch (e: java.io.IOException) {
            throw ConfigException("no connection to ${target.host}: ${e.message ?: e.javaClass.simpleName}")
        }
        val o = try { Json.parseToJsonElement(text) as? JsonObject } catch (e: Exception) { null }
        val ok = (o?.get("ok") as? JsonPrimitive)?.content == "true"
        if (code != 200 || !ok || o == null) {
            val why = (o?.get("error") as? JsonPrimitive)?.content ?: "benchlink answered HTTP $code"
            throw ConfigException(why)
        }
        val id = o.strOrNull("device_id").orEmpty()
        val key = o.strOrNull("key").orEmpty()
        if (!Protocol.DEVICE_ID_RE.matches(id) || !KEY_RE.matches(key)) throw ConfigException("benchlink's answer has no valid device id and key")
        return Paired(id, key, o.strOrNull("label").orEmpty())
    }

    /**
     * The configuration with this phone paired as [paired]: the app is one device, so it replaces the
     * phone devices of [current] (same benchlink: its instruments and other devices stay); for another
     * benchlink, or without a configuration, a new one with only this phone.
     */
    fun plan(current: String?, hubUrl: String, paired: Paired): Plan {
        val data = current?.let { try { Config.tomlToJson(it) } catch (e: ConfigException) { null } }
        val oldHub = (data?.get("hub") as? JsonObject)?.strOrNull("url")?.let { try { Config.hubUrl(it) } catch (e: ConfigException) { null } }
        fun phone(old: JsonObject?) = JsonObject(
            // pairing again: what the earlier phone device had in its configuration (what it shares,
            // camera options, ...) stays; only its identity is new
            (old?.filterKeys { it !in setOf("id", "driver", "key", "key_env", "key_file") } ?: emptyMap()) +
                mapOf("id" to JsonPrimitive(paired.deviceId), "driver" to JsonPrimitive("phone"), "key" to JsonPrimitive(paired.key)) +
                (if (paired.label.isNotEmpty()) mapOf("description" to JsonPrimitive(paired.label)) else emptyMap()))
        if (data == null || oldHub == null || oldHub != hubUrl) {
            val fresh = JsonObject(mapOf("hub" to JsonObject(mapOf("url" to JsonPrimitive(hubUrl))), "device" to JsonArray(listOf(phone(null)))))
            return Plan(TomlWriter.write(fresh), if (data != null && oldHub != null) oldHub else null, emptyList())
        }
        val devices = (data["device"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { it as? JsonObject }
        val phones = devices.filter { it.strOrNull("driver") == "phone" || it.strOrNull("id") == paired.deviceId }
        val rest: List<JsonElement> = devices.filter { it !in phones }
        val old = phones.firstOrNull { it.strOrNull("driver") == "phone" }
        return Plan(TomlWriter.write(JsonObject(data + ("device" to JsonArray(rest + phone(old))))), null, phones.mapNotNull { it.strOrNull("id") })
    }

    /** The name this device suggests: lower-case words of its name (benchlink makes the id of it). */
    fun suggestName(deviceName: String?, manufacturer: String?, model: String?): String {
        val n = deviceName?.trim().orEmpty()
        if (n.isNotEmpty()) return n
        val m = model?.trim().orEmpty()
        val brand = manufacturer?.trim().orEmpty()
        return when {
            m.isEmpty() -> brand.ifEmpty { "phone" }
            brand.isEmpty() || m.startsWith(brand, ignoreCase = true) -> m
            else -> "$brand $m"
        }
    }
}
