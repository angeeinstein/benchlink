package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Instruments as their own devices behind a gateway (docs/DEVICE_MODEL.md section 2, docs/PROTOCOL.md
 * section 2.2): this app adds an instrument plugged into the phone with the phone's own key and gets
 * the instrument's id and key; no step in the dashboard. Removing it deletes it in benchlink.
 */
object InstrumentLink {
    const val PATH = "/device/connect/instrument"
    private val KEY_RE = Regex("^[A-Za-z0-9_.-]{16,200}$")

    /** What benchlink answered: the instrument's device. */
    data class Added(val deviceId: String, val key: String, val label: String) {
        override fun toString() = "Added(id=$deviceId)" // never the key
    }

    private val client: OkHttpClient by lazy {
        DeviceLink.defaultClient.newBuilder().readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    }

    /** The https address of [PATH] for a hub URL (wss://host/device/connect). */
    fun url(hubUrl: String): String =
        hubUrl.removeSuffix("/").removeSuffix("/device/connect").replaceFirst("wss://", "https://").replaceFirst("ws://", "http://") + PATH

    /** Adds an instrument: its name (its id comes from it) and a note on what it is. Blocking. */
    fun add(hubUrl: String, gatewayKey: String, name: String, label: String, http: OkHttpClient = client): Added {
        val body = JsonObject(mapOf("name" to JsonPrimitive(name.take(100)), "label" to JsonPrimitive(label.take(100))))
        val (code, text) = send(Request.Builder().url(url(hubUrl)).header("Authorization", "Bearer $gatewayKey")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build(), http)
        val o = try { Json.parseToJsonElement(text) as? JsonObject } catch (e: Exception) { null }
        if (code != 200 || (o?.get("ok") as? JsonPrimitive)?.content != "true" || o == null) {
            throw ConfigException((o?.get("error") as? JsonPrimitive)?.content ?: "benchlink answered HTTP $code")
        }
        val id = o.strOrNull("device_id").orEmpty()
        val key = o.strOrNull("key").orEmpty()
        if (!Protocol.DEVICE_ID_RE.matches(id) || !KEY_RE.matches(key)) throw ConfigException("benchlink's answer has no valid device id and key")
        return Added(id, key, o.strOrNull("label").orEmpty())
    }

    /**
     * Deletes the instrument [id] in benchlink: true when it is gone (also when it was gone already),
     * false when it is not this gateway's (added with a key from the dashboard: deleted there). Blocking.
     */
    fun remove(hubUrl: String, gatewayKey: String, id: String, http: OkHttpClient = client): Boolean {
        val (code, text) = send(Request.Builder().url(url(hubUrl) + "/" + id).header("Authorization", "Bearer $gatewayKey").delete().build(), http)
        return when (code) {
            200, 404 -> true
            403 -> false
            else -> throw ConfigException(errorOf(text) ?: "benchlink answered HTTP $code")
        }
    }

    /**
     * This gateway takes over the instrument whose key is [instrumentKey] (the phone paired again: its
     * instruments move to the new phone before the old one is deleted). Blocking.
     */
    fun adopt(hubUrl: String, gatewayKey: String, instrumentKey: String, http: OkHttpClient = client) {
        val body = JsonObject(mapOf("key" to JsonPrimitive(instrumentKey)))
        val (code, text) = send(Request.Builder().url(url(hubUrl) + "/adopt").header("Authorization", "Bearer $gatewayKey")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build(), http)
        if (code != 200) throw ConfigException(errorOf(text) ?: "benchlink answered HTTP $code")
    }

    private fun errorOf(text: String) = try {
        ((Json.parseToJsonElement(text) as? JsonObject)?.get("error") as? JsonPrimitive)?.content
    } catch (e: Exception) { null }

    private fun send(req: Request, http: OkHttpClient): Pair<Int, String> = try {
        http.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
    } catch (e: java.io.IOException) {
        throw ConfigException("no connection to ${req.url.host}: ${e.message ?: e.javaClass.simpleName}")
    }

    /**
     * How an instrument in the configuration is attached: "usb:<vid:pid>" ("usb:" for the first one
     * of its kind), "bt:<address>" (Bluetooth serial or LE); null for a device that is no instrument
     * (the phone itself, a scope on the network).
     */
    fun selectorOf(d: DeviceConfig): String? {
        val o = d.raw["options"] as? JsonObject
        fun opt(k: String) = (o?.get(k) as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
        return when (d.driver) {
            "serial" -> opt("bluetooth")?.let { "bt:" + it.uppercase() } ?: ("usb:" + opt("usb").orEmpty().lowercase())
            "usbtmc" -> "usb:" + opt("usb").orEmpty().lowercase()
            "bluetooth" -> opt("address")?.let { "bt:" + it.uppercase() }
            else -> null
        }
    }

    /** The configuration [current] with [device] added as one more [[device]]. */
    fun withDevice(current: String, device: JsonObject): String {
        val data = Config.tomlToJson(current)
        val devices = (data["device"] as? JsonArray)?.toList().orEmpty()
        return TomlWriter.write(JsonObject(data + ("device" to JsonArray(devices + device))))
    }
}
