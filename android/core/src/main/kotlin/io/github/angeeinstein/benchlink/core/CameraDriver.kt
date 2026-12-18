package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.Deflater

/** One camera of a [CameraSource]: [id] is what the source opens, [name] what benchlink calls it. */
data class CameraInfo(val id: String, val name: String, val details: JsonObject = JsonObject(emptyMap()))

/**
 * Where the pictures come from: the phone's cameras in the app (Android's camera API), or a
 * generated test picture. Implementations take one picture at a time.
 */
interface CameraSource {
    /** "android" or "sim" (get_info shows it). */
    val backend: String
    /** The device's own name for the model, e.g. the phone's; null: the driver's default. */
    val model: String? get() = null
    /** The cameras this source can open, in a stable order. */
    fun cameras(): List<CameraInfo>
    /** The camera chosen on the device itself (the app's Camera section), as a benchlink name; null: none chosen. */
    val chosenCamera: String? get() = null
    /** Extra rotation chosen on the device itself (0, 90, 180, 270); null: the configuration's. */
    val chosenRotation: Int? get() = null

    /** One JPEG or PNG picture, at most [maxW] × [maxH] where the camera offers such a size. */
    suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray

    /** The same with the camera's light on while the picture is taken ([light]); only where [hasLight]. */
    suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean): ByteArray =
        take(camera, maxW, maxH, quality, warmupS, rotation)

    /** Whether this camera has a light (a phone's flash LED) the source can switch. */
    fun hasLight(camera: CameraInfo): Boolean = false

    /** Switches the camera's light on or off and keeps it so (a phone's torch); only where [hasLight]. */
    suspend fun setLight(camera: CameraInfo, on: Boolean): Unit = throw UnsupportedOperationException("this camera has no light")

    /** Whether the light is on now, also when an earlier driver switched it on (the agent restarted in the same app). */
    fun isLightOn(camera: CameraInfo): Boolean = false
}

/**
 * Camera (trait camera/1, docs/traits/README.md), the app's counterpart of the PC agent's camera
 * driver (agent/benchlink_agent/drivers/camera.py; the manifests are compared in a test):
 *
 *     [[device]]
 *     id = "phone-cam"
 *     driver = "camera"
 *     [device.options]
 *     device = "back"      # which camera: back, front, back2, ... or Android's camera id ("0"); default: the app's choice, else the first
 *     width = 1280         # largest size; the aspect ratio is kept
 *     height = 720
 *     quality = 80         # JPEG, 1-100
 *     warmup_s = 1.0       # let exposure and white balance settle
 *     rotation = 0         # added to the camera's own orientation: 0, 90, 180 or 270
 *     # backend = "sim"    # a generated test picture instead of the phone's camera
 *
 * Taking a picture is allowed for Claude only on explicit request until the owner switches the
 * camera to free mode in the dashboard (access "explicit", access_min "normal").
 */
class CameraDriver(deviceId: String, config: DeviceConfig, private val source: CameraSource) : Driver(deviceId, config) {
    override val vendor = "benchlink"
    override val model: String = config.str("model") ?: source.model ?: if (source.backend == "sim") "Simulated camera" else "Camera"
    override val kind = "camera"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() } ?: DESCRIPTION
    override val traits = listOf("camera/1")

    private val sim = source.backend == "sim"
    val width = options.num("width")?.toInt() ?: if (sim) 320 else 1280
    val height = options.num("height")?.toInt() ?: if (sim) 200 else 720
    val quality = options.num("quality")?.toInt() ?: 80
    private val warmupS = options.num("warmup_s") ?: 1.0
    private val rotation = options.num("rotation")?.toInt() ?: 0

    /** benchlink name -> camera: the configuration's `cameras` table, else every camera of the source. */
    val cameras: LinkedHashMap<String, CameraInfo>
    private val lock = Mutex()
    private var shots = 0
    /** The cameras with a light, and the lights switched on with set_light (until switched off). */
    private val lit: List<String>
    private val lights = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    init {
        if (rotation !in ROTATIONS) throw ConfigException("device '$deviceId': rotation must be 0, 90, 180 or 270")
        val found = source.cameras()
        val table = options["cameras"] as? JsonObject
        cameras = LinkedHashMap()
        if (table != null && table.isNotEmpty()) {
            for ((name, v) in table) {
                val want = (v as? JsonPrimitive)?.content ?: ""
                cameras[name] = found.firstOrNull { it.name == want || it.id == want } ?: CameraInfo(want, name)
            }
        } else {
            for (c in found) cameras[c.name] = c
        }
        if (cameras.isEmpty()) throw ConfigException("device '$deviceId': no camera found on this device")
        val names = cameras.keys.toList()
        lit = cameras.filter { (_, c) -> source.hasLight(c) }.keys.toList()
        action(ActionSpec(
            "capture",
            "Take one picture (JPEG; PNG for the simulated camera). Optional: largest width/height (the aspect " +
                "ratio is kept), JPEG quality, and delay_s to wait before taking it (e.g. for a screen to update).",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("width") { put("type", "integer"); put("minimum", 16); put("maximum", MAX_SIDE); put("description", "largest width in pixels") }
                    putJsonObject("height") { put("type", "integer"); put("minimum", 16); put("maximum", MAX_SIDE); put("description", "largest height in pixels") }
                    putJsonObject("quality") { put("type", "integer"); put("minimum", 1); put("maximum", 100); put("description", "JPEG quality") }
                    putJsonObject("delay_s") { put("type", "number"); put("minimum", 0); put("maximum", MAX_DELAY_S); put("description", "wait before taking the picture") }
                    putJsonObject("camera") {
                        put("type", "string")
                        if (names.size > 1) {
                            put("enum", JsonArray(names.map { JsonPrimitive(it) }))
                            put("description", "which camera (default: the first)")
                        } else {
                            put("description", "which camera, on devices with several")
                        }
                    }
                    if (lit.isNotEmpty()) putJsonObject("light") { put("type", "boolean"); put("description", "the camera's light (flash LED) on while the picture is taken") }
                }
                put("additionalProperties", false)
            },
            access = "explicit",
            accessMin = "normal",
            ui = buildJsonObject { put("group", "Camera") },
        )) { a -> capture(a) }
        action(ActionSpec("get_info", "The cameras of this device, the default picture size and what they can do.", ui = buildJsonObject { put("group", "Camera") })) {
            buildJsonObject {
                put("cameras", JsonArray(cameras.map { (n, c) ->
                    buildJsonObject {
                        put("id", n); put("name", if (sim) c.id.ifEmpty { n } else c.name)
                        for ((k, v) in c.details) put(k, v)
                    }
                }))
                put("default_size", JsonArray(listOf(JsonPrimitive(width), JsonPrimitive(height))))
                put("quality", quality)
                put("backend", source.backend)
                put("light", lit.isNotEmpty())
                if (lit.isNotEmpty()) put("light_cameras", JsonArray(lit.map { JsonPrimitive(it) }))
                put("zoom", false)
                if (!sim) { put("default_camera", defaultCamera()); put("rotation", source.chosenRotation ?: rotation) }
            }
        }
        if (lit.isNotEmpty()) {
            action(ActionSpec(
                "set_light",
                "Switch the camera's light (a phone's flash LED, as a torch) on or off; it stays so until switched " +
                    "again. capture(light: true) lights a single picture instead.",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("on") { put("type", "boolean"); put("description", "true: light on, false: off") }
                        putJsonObject("camera") {
                            put("type", "string"); put("enum", JsonArray(lit.map { JsonPrimitive(it) }))
                            put("description", "which camera's light (default: the default camera's, else the first with a light)")
                        }
                    }
                    putJsonArray("required") { add("on") }
                    put("additionalProperties", false)
                },
                mutating = true,
                ui = buildJsonObject { put("group", "Camera") },
            )) { a -> setLight(a) }
        }
        action(ActionSpec("emergency_stop", if (lit.isEmpty()) "Nothing to switch off on a camera; answers ok." else "Switches the camera's light off.", mutating = true)) {
            val on = lightsOn()
            // a picture with the light on would hold the camera (up to 30 s) and switch the light on again
            // afterwards: it is stopped first, so the light goes off within the hub's emergency-stop time
            val litPictures = running.filter { it.lit && it.job.isActive }
            val stopped = litPictures.isNotEmpty()
            for (r in litPictures) r.job.cancel(kotlinx.coroutines.CancellationException("emergency stop"))
            if (on.isEmpty()) return@action if (stopped) "the picture with light was stopped; the light is off" else if (lit.isEmpty()) "nothing to switch off: the camera only takes pictures" else "the light is off"
            val failed = mutableListOf<String>()
            for (n in on) {
                try {
                    withTimeoutOrNull(STOP_WAIT_MS) { lock.withLock { source.setLight(cameras.getValue(n), false) } }
                        ?: throw ActionException("the camera stayed busy for ${STOP_WAIT_MS / 1000} s")
                    lights[n] = false
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed += "$n: ${e.message}"
                }
            }
            if (failed.isNotEmpty()) throw ActionException("could not switch the light off (${failed.joinToString("; ")})")
            "light switched off"
        }
    }

    /** The picture being taken, and whether a light is on for it (emergency_stop stops such a one). */
    private class Running(val job: kotlinx.coroutines.Job, val lit: Boolean)
    private val running: MutableSet<Running> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Cameras whose light is on: switched on here, or (the source knows) by an earlier driver of this app. */
    private fun lightsOn(): List<String> = lit.filter { lights[it] == true || source.isLightOn(cameras.getValue(it)) }

    /** The agent stops or restarts: no light stays on without a driver that can switch it off. */
    override suspend fun close() {
        for (n in lightsOn()) {
            try { lock.withLock { source.setLight(cameras.getValue(n), false) }; lights[n] = false } catch (e: Exception) { Log.w(tag, "could not switch the light of $n off: ${e.message}") }
        }
    }

    private suspend fun setLight(a: JsonObject): JsonObject {
        val on = (a["on"] as? JsonPrimitive)?.booleanOrNull ?: throw ActionException("on must be true or false")
        val def = defaultCamera()
        val name = a.strOrNull("camera") ?: if (def in lit) def else lit.first()
        if (name !in lit) throw ActionException("camera '$name' has no light (cameras with one: ${lit.joinToString(", ")})")
        lock.withLock {
            try {
                source.setLight(cameras.getValue(name), on)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ActionException("camera '$name': cannot switch the light ${if (on) "on" else "off"}: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        lights[name] = on
        return buildJsonObject { put("light", on); put("camera", name) }
    }

    /** The app's choice, else the configuration's `device`, else the first camera. */
    fun defaultCamera(): String {
        // the app saves the phone's name for a camera (back, front2, ...): find the name it has here
        source.chosenCamera?.let { chosen ->
            if (chosen in cameras) return chosen
            cameras.entries.firstOrNull { (_, c) -> c.name == chosen || c.id == chosen }?.let { return it.key }
        }
        options.strOrNull("device")?.takeIf { it.isNotEmpty() }?.let { want ->
            cameras.entries.firstOrNull { (n, c) -> n == want || c.id == want }?.let { return it.key }
        }
        return cameras.keys.first()
    }

    private suspend fun capture(a: JsonObject): List<JsonObject> {
        val name = a.strOrNull("camera") ?: defaultCamera()
        val cam = cameras[name] ?: throw ActionException("unknown camera '$name' (cameras: ${cameras.keys.joinToString(", ")})")
        val w = a.num("width")?.toInt() ?: width
        val h = a.num("height")?.toInt() ?: height
        val q = a.num("quality")?.toInt() ?: quality
        val light = (a["light"] as? JsonPrimitive)?.booleanOrNull == true
        if (light && name !in lit) throw ActionException("camera '$name' has no light" + if (lit.isEmpty()) "" else " (cameras with one: ${lit.joinToString(", ")})")
        val delayMs = a.num("delay_s")?.takeIf { it > 0 }?.let { (it * 1000).toLong() } ?: 0L
        // the whole picture, its delay included, runs as one job emergency_stop can end (see Running)
        val data = try {
            kotlinx.coroutines.coroutineScope {
                val job = async {
                    if (delayMs > 0) delay(delayMs)
                    lock.withLock {
                        val rot = source.chosenRotation ?: rotation
                        withTimeoutOrNull((CAPTURE_TIMEOUT_S * 1000).toLong()) { if (light) source.take(cam, w, h, q, warmupS, rot, true) else source.take(cam, w, h, q, warmupS, rot) }
                    }
                }
                val r = Running(job, light || name in lightsOn())
                running += r
                try {
                    job.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    if (job.isCancelled && isActive) throw ActionException("the picture was not taken: an emergency stop switched the light off")
                    throw e
                } finally {
                    running -= r
                }
            } ?: throw ActionException("the camera gave no picture within ${CAPTURE_TIMEOUT_S.toInt()} s")
        } catch (e: ActionException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) { // IOException, SecurityException, the camera API's errors
            throw ActionException("camera '$name': ${e.message ?: e.javaClass.simpleName}")
        }
        val mime = Protocol.sniffImageMime(data)?.takeIf { it != "image/bmp" }
            ?: throw ActionException("the ${source.backend} camera did not return a JPEG or PNG picture (${data.size} bytes)")
        val size = imageSize(data)
        shots++
        return listOf(
            Protocol.image(data, mime),
            Protocol.jsonContent(buildJsonObject {
                put("width", size?.first); put("height", size?.second)
                put("taken_at", isoNow()); put("camera", name); put("bytes", data.size)
            }),
        )
    }

    companion object {
        const val MAX_SIDE = 4096
        const val MAX_DELAY_S = 30.0
        const val CAPTURE_TIMEOUT_S = 30.0
        /** How long emergency_stop waits for the camera when switching its light off (the hub allows 10 s). */
        const val STOP_WAIT_MS = 6000L
        val ROTATIONS = listOf(0, 90, 180, 270)
        const val DESCRIPTION = "A camera for single pictures, e.g. to look at a screen or a board while debugging."

        private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

        /** Width and height of a PNG or JPEG, or null. */
        fun imageSize(d: ByteArray): Pair<Int, Int>? {
            fun u8(i: Int) = d[i].toInt() and 0xff
            fun be16(i: Int) = (u8(i) shl 8) or u8(i + 1)
            fun be32(i: Int) = (u8(i) shl 24) or (u8(i + 1) shl 16) or (u8(i + 2) shl 8) or u8(i + 3)
            if (d.size >= 24 && u8(0) == 0x89 && d[1] == 'P'.code.toByte()) return be32(16) to be32(20)
            if (d.size >= 4 && u8(0) == 0xFF && u8(1) == 0xD8) {
                var i = 2
                while (i + 9 < d.size) {
                    if (u8(i) != 0xFF) { i++; continue }
                    val marker = u8(i + 1)
                    if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) { i += 2; continue }
                    val length = be16(i + 2)
                    if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) return be16(i + 7) to be16(i + 5)
                    i += 2 + length
                }
            }
            return null
        }
    }
}

/** A generated PNG test picture that changes with every picture (tests, and a camera without hardware). */
class SimCameraSource : CameraSource {
    override val backend = "sim"
    private var n = 0
    override fun cameras() = listOf(CameraInfo("", "main"))

    override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray =
        testPicture(minOf(maxW, 640), minOf(maxH, 480), n++ + (System.currentTimeMillis() / 500).toInt())

    companion object {
        fun testPicture(width: Int, height: Int, n: Int): ByteArray {
            val w = maxOf(16, width)
            val h = maxOf(16, height)
            val t = n * 0.6
            val bar = (n * 37) % w
            val raw = ByteArrayOutputStream(h * (w * 3 + 1))
            for (y in 0 until h) {
                raw.write(0) // filter: none
                val by = y / 8 * 8
                for (x in 0 until w) {
                    if (kotlin.math.abs(x - bar) < maxOf(2, w / 40)) { raw.write(255); raw.write(255); raw.write(255); continue }
                    val bx = x / 8 * 8
                    raw.write((127 + 127 * kotlin.math.sin(bx.toDouble() / w * 6.28 + t)).toInt())
                    raw.write((127 + 127 * kotlin.math.sin(by.toDouble() / h * 6.28 + t * 0.7)).toInt())
                    raw.write(((bx + by) * 255 / (w + h)) and 0xff)
                }
            }
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
            fun chunk(type: String, body: ByteArray) {
                val d = DataOutputStream(out)
                d.writeInt(body.size)
                val tb = type.toByteArray(Charsets.US_ASCII)
                d.write(tb); d.write(body)
                d.writeInt(CRC32().apply { update(tb); update(body) }.value.toInt())
            }
            chunk("IHDR", ByteArrayOutputStream().also { b -> DataOutputStream(b).apply { writeInt(w); writeInt(h); write(byteArrayOf(8, 2, 0, 0, 0)) } }.toByteArray())
            val deflater = Deflater(6)
            deflater.setInput(raw.toByteArray()); deflater.finish()
            val z = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (!deflater.finished()) z.write(buf, 0, deflater.deflate(buf))
            deflater.end()
            chunk("IDAT", z.toByteArray())
            chunk("IEND", ByteArray(0))
            return out.toByteArray()
        }
    }
}
