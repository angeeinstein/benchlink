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

    /** Deletes the instrument [id] in benchlink (gone already: fine). Blocking. */
    fun remove(hubUrl: String, gatewayKey: String, id: String, http: OkHttpClient = client) {
        val (code, text) = send(Request.Builder().url(url(hubUrl) + "/" + id).header("Authorization", "Bearer $gatewayKey").delete().build(), http)
        if (code == 200 || code == 404) return
        val o = try { Json.parseToJsonElement(text) as? JsonObject } catch (e: Exception) { null }
        throw ConfigException((o?.get("error") as? JsonPrimitive)?.content ?: "benchlink answered HTTP $code")
    }

    private fun send(req: Request, http: OkHttpClient): Pair<Int, String> = try {
        http.newCall(req).execute().use { it.code to (it.body?.string() ?: "") }
    } catch (e: java.io.IOException) {
        throw ConfigException("no connection to ${req.url.host}: ${e.message ?: e.javaClass.simpleName}")
    }

    /** The configuration [current] with [device] added as one more [[device]]. */
    fun withDevice(current: String, device: JsonObject): String {
        val data = Config.tomlToJson(current)
        val devices = (data["device"] as? JsonArray)?.toList().orEmpty()
        return TomlWriter.write(JsonObject(data + ("device" to JsonArray(devices + device))))
    }
}
