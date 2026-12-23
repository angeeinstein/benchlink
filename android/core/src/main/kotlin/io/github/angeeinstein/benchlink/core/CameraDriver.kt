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

/**
 * One way a camera films: its picture size and frames per second. [highSpeed]: Android's high-speed video,
 * where the camera sets focus and exposure itself.
 */
data class VideoMode(val w: Int, val h: Int, val fps: Int, val highSpeed: Boolean = false) {
    /** What people call its size: 1080, 720, ... */
    val lines get() = minOf(w, h)
    /** Bits per second for a good picture: neighbouring frames differ less at higher rates. */
    val bitrate get() = minOf(100e6, w * h * 0.15 * 30 * Math.pow(fps / 30.0, 0.75)).toInt()
}

/** A video that was taken: when each of its frames was (seconds since the first), its size as shown (upright), and for a telephoto camera whose [lens] filmed it (`lens`, `lens_by`, `zoom`, `lens_note`). */
class VideoTaken(val timesS: DoubleArray, val w: Int, val h: Int, val lens: JsonObject? = null)

/** One camera of a [CameraSource]: [id] is what the source opens, [name] what benchlink calls it, [manual] what can be set by hand, [video] how it films. [zoom]: a telephoto lens behind the camera with the same [id], and the zoom that reaches it. */
data class CameraInfo(val id: String, val name: String, val details: JsonObject = JsonObject(emptyMap()), val manual: CameraManual = CameraManual(), val video: List<VideoMode> = emptyList(), val zoom: Double? = null)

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

    /** What each camera's hardware can do (get_hardware), or null. */
    fun hardware(): JsonObject? = null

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

    /**
     * What else this source does for watching a display (a phone's camera): "crop", "focus",
     * "exposure" (in [take] with a [Shot]) and "watch" ([watch]). The capture action offers them.
     */
    val features: Set<String> get() = emptySet()

    /** A picture with [shot]'s crop, focus and exposure (those in [features]); the size limits the picture as delivered. */
    suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean, shot: Shot): ByteArray =
        take(camera, maxW, maxH, quality, warmupS, rotation, light)

    /** How the last picture was exposed, as the camera reports it (exposure_ms, iso, ...); asked right after [take], or null. */
    val exposed: JsonObject? get() = null

    /**
     * Watches [shot]'s area (crop; the whole picture without one) for at most [timeoutMs]: hands
     * [frame] a small brightness grid of every frame until it answers true. The answer says whether
     * it did, with that very frame as a picture (upright, cropped) where the source can make one.
     */
    suspend fun watch(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, timeoutMs: Long, frame: (FloatArray) -> Boolean): Watched =
        throw UnsupportedOperationException("this camera cannot watch")

    /**
     * Watches [shot]'s area until [shouldStop] (feature "watch_series"): every frame's brightness grid
     * goes to [frame], and where that answers true, that very frame to [picture] (upright, cropped).
     */
    suspend fun watchSeries(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, light: Boolean, shouldStop: () -> Boolean, frame: (FloatArray) -> Boolean, picture: (ByteArray) -> Unit): Unit =
        throw UnsupportedOperationException("this camera cannot watch")

    /**
     * Pictures of a series on one contact sheet (feature "sheet"), row by row, each read when it is drawn:
     * [layout] says how large, the texts go below them where the source can write.
     */
    fun sheet(layout: SheetLayout, pictures: List<Pair<String, () -> ByteArray>>): ByteArray =
        throw UnsupportedOperationException("no contact sheets here")

    /**
     * Every frame of [shot]'s area, as fast as the camera delivers them (feature "frames"), with the
     * exposure held still after a second and the light on where [light]; until [shouldStop] says so
     * or the coroutine is cancelled.
     */
    suspend fun frames(camera: CameraInfo, rotation: Int, shot: Shot, light: Boolean, shouldStop: () -> Boolean, frame: (CamFrame) -> Unit): Unit =
        throw UnsupportedOperationException("this camera cannot deliver frames")

    /**
     * [count] frames of [shot]'s area as the brightness of their rows (feature "rows", cameras with
     * [CameraManual.exposure]), with the row time as the camera or a calibration tells it: briefly exposed, bright enough but not cut
     * off, each frame as long as [Flicker.frameMs] says.
     */
    suspend fun rows(camera: CameraInfo, rotation: Int, shot: Shot, count: Int): RowFrames =
        throw UnsupportedOperationException("this camera cannot deliver rows")

    /** Keeps the row time a calibration found for the frames [rows] gives of this camera, and whether there is one. */
    fun keepRowTime(camera: CameraInfo, lineS: Double): Unit = throw UnsupportedOperationException("this camera cannot be calibrated")
    fun hasRowTime(camera: CameraInfo): Boolean = false

    /** Films [seconds] in one of the camera's [VideoMode]s into [file] (feature "video", MP4 without sound); ends early once [shouldStop] says so. */
    suspend fun video(camera: CameraInfo, rotation: Int, shot: Shot, mode: VideoMode, seconds: Double, light: Boolean, file: java.io.File, shouldStop: () -> Boolean): VideoTaken =
        throw UnsupportedOperationException("this camera cannot film")

    /**
     * Frames of such a [file] as pictures, upright: those numbered [n] (from 0, ascending) of its frames at
     * [timesS]; [crop] of them (as shown), no larger than [maxSide].
     */
    fun videoFrames(file: java.io.File, timesS: DoubleArray, n: List<Int>, crop: Crop?, maxSide: Int): List<ByteArray> =
        throw UnsupportedOperationException("this camera cannot film")

    /**
     * An exposure of [ask]'s length made of many frames (feature "long", cameras with [CameraManual.exposure]; [LongLight]), each as
     * [shot] says or as long as is good: the picture so far goes to [picture] now and then, the last one when all the light is
     * there or [shouldStop] says so. A camera that is lost meanwhile is tried again ([note] says so).
     */
    suspend fun longExposure(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, ask: LongAsk, shouldStop: () -> Boolean, note: (String) -> Unit, picture: (LongPicture) -> Unit): Unit =
        throw UnsupportedOperationException("this camera cannot do long exposures")

    /** Runs the camera as [plan] says (feature "lab"; for testing, see [CameraPlan]). */
    suspend fun lab(camera: CameraInfo, rotation: Int, plan: CameraPlan): LabResult = throw UnsupportedOperationException("no camera tests here")

    /** The limits telephoto lenses are used with (feature "lab"), set to [new] where given; [TuningFor.now] tells them. */
    fun tune(new: CameraTuning?): TuningFor = throw UnsupportedOperationException("no camera tests here")
}

/**
 * One camera frame for the measurement engine: [grid] the brightness of the watched area (32 × 24
 * cells, 0..1, rows from the top), [u] and [v] its mean colour (-0.5..0.5, YUV), [tNanos] when the
 * frame was exposed (the source's clock: only differences count).
 */
class CamFrame(val tNanos: Long, val grid: FloatArray, val u: Float, val v: Float)

/** What [CameraSource.watch] saw: whether the area changed, and the frame where it did (a JPEG), where known. */
class Watched(val changed: Boolean, val moment: ByteArray? = null)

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
    override val category: String get() = "camera"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() } ?: DESCRIPTION
    override val traits = listOf("camera/1")
    /** Only a camera with a light switches something (the flash as a torch). */
    override val outputs: Boolean get() = "set_light" in actionSpecs()

    private val sim = source.backend == "sim"
    val width = options.num("width")?.toInt() ?: if (sim) 320 else 1280
    val height = options.num("height")?.toInt() ?: if (sim) 200 else 720
    val quality = options.num("quality")?.toInt() ?: 80
    private val warmupS = options.num("warmup_s") ?: 1.0
    private val rotation = options.num("rotation")?.toInt() ?: 0

    /** benchlink name -> camera: the configuration's `cameras` table, else every camera of the source. */
    val cameras: LinkedHashMap<String, CameraInfo>
    private val lock = Mutex()
    /** How many wait for the camera: a series that watches it lets them in between. */
    private val waiting = java.util.concurrent.atomic.AtomicInteger()

    /** What everybody else is told while something has the camera that must not be interrupted (a long exposure); null: it is just ending, wait for it. */
    @Volatile private var taken: (() -> String?)? = null

    /** Runs [block] with the camera to itself. */
    private suspend fun <T> use(block: suspend () -> T): T {
        val patience = System.nanoTime() + ENDING_MS * 1_000_000
        while (true) {
            val by = taken ?: break
            by()?.let { throw ActionException(it) }
            if (System.nanoTime() > patience) throw ActionException("the camera is just finishing a long exposure: try again in some seconds")
            delay(50)
        }
        waiting.incrementAndGet()
        try { lock.lock() } finally { waiting.decrementAndGet() }
        try { return block() } finally { lock.unlock() }
    }
    private var shots = 0
    /** The cameras with a light, and the lights switched on with set_light (until switched off), by [lamp]. */
    private val lit: List<String>
    private val lights = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    /** The cameras whose exposure, and whose white balance, can be set by hand. */
    private val byHand: Map<String, CameraManual>
    private val balances: Map<String, List<String>>

    override suspend fun hardware(): JsonObject? = source.hardware()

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
        val teles = cameras.filterValues { it.zoom != null }.keys
        byHand = cameras.mapValues { it.value.manual }.filterValues { it.exposure }
        balances = cameras.mapValues { it.value.manual.whiteBalance }.filterValues { it.isNotEmpty() }
        // light = false: the light is not offered (the app's switch), though the camera has one
        lit = if ((options["light"] as? JsonPrimitive)?.booleanOrNull == false) emptyList() else cameras.filter { (_, c) -> source.hasLight(c) }.keys.toList()
        action(ActionSpec(
            "capture",
            "Take one picture (JPEG; PNG for the simulated camera). Optional: largest width/height of the camera's " +
                "frame (one of its own sizes that fits; with only one given, the other follows the default size's " +
                "aspect ratio), JPEG quality, and delay_s to wait before taking it (e.g. for a screen to update). " +
                "The picture comes upright; the result's width and height are as shown (a portrait picture: swapped)." +
                (if (byHand.isEmpty()) "" else " One that would come too dark is exposed longer by itself while the phone is still (exposure_note); exposure_ev 0 keeps the camera's own exposure."),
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
                            put("description", "which camera (default: the first)" + if (teles.isEmpty()) "" else "; ${teles.joinToString(", ")}: telephoto, for something further away (lens in the answer: whose lens the phone used)")
                        } else {
                            put("description", "which camera, on devices with several")
                        }
                    }
                    if (lit.isNotEmpty()) putJsonObject("light") { put("type", "boolean"); put("description", "the camera's light (flash LED) on while the picture is taken") }
                    shotProperties(this, long = true)
                    if ("series" in source.features) {
                        putJsonObject("count") { put("type", "integer"); put("minimum", 1); put("maximum", MAX_SERIES); put("description", "several pictures in one answer (a display over time)") }
                        putJsonObject("interval_s") { put("type", "number"); put("minimum", 0); put("maximum", 60); put("description", "seconds between them (default 2); count × interval_s plus about 2 s each (up to 5 s with the exposure by hand, up to 25 s with a telephoto lens that finds no focus: give focus_m) must fit timeout_ms") }
                    }
                }
                put("additionalProperties", false)
            },
            access = "explicit",
            accessMin = "normal",
            ui = buildJsonObject { put("group", "Camera") },
        )) { a -> capture(a) }
        if ("watch" in source.features) action(ActionSpec(
            "wait_for_change",
            "Watch part of the picture (crop: e.g. an instrument's display or an LED) and answer when it changes, " +
                "with a picture of that moment (cropped as asked): the phone compares small frames itself, so nothing " +
                "needs to be fetched while waiting. Without a change within timeout_s: changed false and a picture of " +
                "the end. Pass timeout_ms of at least timeout_s × 1000 + 50000. Focus and exposure as in capture.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("timeout_s") { put("type", "number"); put("minimum", 1); put("maximum", MAX_WATCH_S); put("description", "how long to watch (default 60)") }
                    putJsonObject("sensitivity_percent") { put("type", "number"); put("minimum", 0.2); put("maximum", 50); put("description", "how much of the area must change, in % (default 2: a digit of a display)") }
                    putJsonObject("level") { put("type", "number"); put("minimum", 0.02); put("maximum", 0.8); put("description", "how much brighter or darker a spot must get, 0..1 (default 0.12)") }
                    putJsonObject("camera") { put("type", "string"); if (names.size > 1) put("enum", JsonArray(names.map { JsonPrimitive(it) })) }
                    putJsonObject("width") { put("type", "integer"); put("minimum", 16); put("maximum", MAX_SIDE); put("description", "largest width of the picture") }
                    putJsonObject("height") { put("type", "integer"); put("minimum", 16); put("maximum", MAX_SIDE); put("description", "largest height of the picture") }
                    shotProperties(this)
                }
                put("additionalProperties", false)
            },
            access = "explicit",
            accessMin = "normal",
            ui = buildJsonObject { put("group", "Camera") },
        )) { a -> waitForChange(a) }
        if ("lab" in source.features) labActions(names)
        val flicker = if ("rows" in source.features) cameras.filterValues { it.manual.exposure && it.zoom == null }.let { m -> m.filterValues { it.manual.rowTime }.keys + m.keys }.toList() else emptyList()
        if (flicker.isNotEmpty()) action(ActionSpec(
            "measure_flicker",
            "How fast a light flickers (PWM of an LED or a display's backlight, a lamp on the mains), from a few Hz to some 10 kHz, " +
                "with its depth, its duty cycle and one period of its brightness. The camera reads its rows one after the other, so a fast " +
                "light makes stripes. Fill the picture with the light: the camera a few cm from the LED (out of focus is best), or a " +
                "white sheet lit by nothing else; or crop to it. Takes about 5 s. The phone must be still. " +
                "It needs the time the camera takes from row to row: where a camera does not tell it (flicker in get_info), calibrate it once with known_hz.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("camera") { put("type", "string"); put("enum", JsonArray(flicker.map { JsonPrimitive(it) })); put("description", "which camera (default: the default camera, unless only another one can measure right away)") }
                    if ("crop" in source.features) put("crop", cropSchema("only this part of the picture as shown, fractions 0..1: where the light is"))
                    putJsonObject("exposure_ms") { put("type", "number"); put("minimum", 0.001); put("maximum", MAX_FLICKER_MS); put("description", "exposure time (default: chosen, about 0.1); at most a fifth of the light's period shows its course well") }
                    putJsonObject("known_hz") { put("type", "number"); put("minimum", 200); put("maximum", 20000); put("description", "calibrate instead: the exact frequency of the light in the picture (e.g. an LED on a function generator, about 1000 Hz, 50 % duty); the camera's row time is worked out from it and kept on the phone") }
                }
                put("additionalProperties", false)
            },
            access = "explicit",
            accessMin = "normal",
            ui = buildJsonObject { put("group", "Camera") },
        )) { a -> measureFlicker(a, flicker) }
        action(ActionSpec("get_info", "The cameras of this device, the default picture size and what they can do.", ui = buildJsonObject { put("group", "Camera") })) {
            buildJsonObject {
                put("cameras", JsonArray(cameras.map { (n, c) ->
                    buildJsonObject {
                        put("id", n); put("name", if (sim) c.id.ifEmpty { n } else c.name)
                        for ((k, v) in c.details) put(k, v)
                        byHand[n]?.let { m ->
                            putJsonArray("exposure_ms") { add(Protocol.num(m.exposureMs!!.start)); add(Protocol.num(m.exposureMs.endInclusive)) }
                            putJsonArray("iso") { add(m.iso!!.first); add(m.iso.last) }
                        }
                        balances[n]?.let { l -> putJsonArray("white_balance") { l.forEach { add(it) } } }
                        if ("rows" in source.features && c.zoom == null) put("flicker", when {
                            n !in flicker -> "no measure_flicker: this camera has no exposure by hand"
                            c.manual.rowTime -> "ready"
                            source.hasRowTime(c) -> "ready (calibrated)"
                            else -> "calibrate first: this camera does not say that it tells its row time; measure_flicker with known_hz"
                        })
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
            stoppedBy = "an emergency stop"
            // a series of pictures stops before its next one (which could switch the light on again)
            estops.incrementAndGet()
            val on = lampsOn()
            // a picture with the light on would hold the camera (up to 30 s) and switch the light on again
            // afterwards: it is stopped first, so the light goes off within the hub's emergency-stop time
            val ended = running.filter { (it.lit || it.test) && it.job.isActive }
            val stopped = ended.any { it.lit }
            for (r in ended) r.job.cancel(kotlinx.coroutines.CancellationException("emergency stop"))
            if (on.isEmpty()) return@action if (stopped) "the picture with light was stopped; the light is off" else if (ended.isNotEmpty()) "the camera test was stopped" else if (lit.isEmpty()) "nothing to switch off: the camera only takes pictures" else "the light is off"
            val failed = mutableListOf<String>()
            for (n in on) {
                try {
                    withTimeoutOrNull(STOP_WAIT_MS) { use { source.setLight(cameras.getValue(n), false) } }
                        ?: throw ActionException("the camera stayed busy for ${STOP_WAIT_MS / 1000} s")
                    lights[lamp(n)] = false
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

    override suspend fun stopRecording(): String? {
        stoppedBy = "somebody at the phone"
        estops.incrementAndGet()
        val now = running.filter { it.job.isActive }
        for (r in now) r.job.cancel(kotlinx.coroutines.CancellationException(SessionDriver.ON_PHONE))
        return if (now.isEmpty()) null else "the camera"
    }

    /** Who ended the camera's work last, for the answer of the action that waited for it. */
    @Volatile private var stoppedBy = "an emergency stop"

    /** The picture being taken, and whether a light is on for it (emergency_stop stops such a one, and any [test]). */
    private class Running(val job: kotlinx.coroutines.Job, val lit: Boolean, val test: Boolean = false)
    /** Counts emergency stops: a series of pictures started before the latest one takes no more. */
    private val estops = java.util.concurrent.atomic.AtomicInteger()
    private val running: MutableSet<Running> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Cameras whose light is on: switched on here, or (the source knows) by an earlier driver of this app. */
    private fun lightsOn(): List<String> = lit.filter { lights[lamp(it)] == true || source.isLightOn(cameras.getValue(it)) }

    /** The light of the camera [name]: a camera and its telephoto lenses share one. */
    private fun lamp(name: String): String = cameras.getValue(name).id.ifEmpty { name }

    /** As [lightsOn], each light once. */
    private fun lampsOn(): List<String> = lightsOn().distinctBy { lamp(it) }

    /** The agent stops or restarts: no light stays on without a driver that can switch it off. */
    override suspend fun close() {
        for (n in lampsOn()) {
            try { use { source.setLight(cameras.getValue(n), false) }; lights[lamp(n)] = false } catch (e: Exception) { Log.w(tag, "could not switch the light of $n off: ${e.message}") }
        }
    }

    private suspend fun setLight(a: JsonObject): JsonObject {
        val on = (a["on"] as? JsonPrimitive)?.booleanOrNull ?: throw ActionException("on must be true or false")
        val def = defaultCamera()
        val name = a.strOrNull("camera") ?: if (def in lit) def else lit.first()
        if (name !in lit) throw ActionException("camera '$name' has no light (cameras with one: ${lit.joinToString(", ")})")
        use {
            try {
                source.setLight(cameras.getValue(name), on)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ActionException("camera '$name': cannot switch the light ${if (on) "on" else "off"}: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        lights[lamp(name)] = on
        return buildJsonObject { put("light", on); put("camera", name) }
    }

    // -- for the measurement engine --------------------------------------------------------------

    /** Whether the measurement engine can read this camera's frames. */
    val canStream: Boolean get() = "frames" in source.features

    /** Whether the default camera's light may be switched (the app's switch, and the camera has one). */
    val lightOffered: Boolean get() = defaultCamera() in lit

    /** The shot (crop, focus, exposure) from a measurement's camera options. */
    fun shotFor(o: JsonObject) = shotOf(o, defaultCamera())

    /**
     * The default camera's frames for a measurement until [shouldStop] (see [CameraSource.frames]),
     * under the camera's lock; an emergency stop of the camera ends it as it ends watching.
     */
    suspend fun frames(shot: Shot, light: Boolean, shouldStop: () -> Boolean, frame: (CamFrame) -> Unit) {
        val name = defaultCamera()
        val cam = cameras.getValue(name)
        if (!canStream) throw ActionException("the ${source.backend} camera cannot deliver frames for measuring")
        if (light && name !in lit) throw ActionException("camera '$name' has no light that may be used (the app's light switch)")
        stoppable(name, light) { source.frames(cam, source.chosenRotation ?: rotation, shot, light, shouldStop, frame) }
    }

    /** [block] with the camera [name] to itself, as a job an emergency stop can end while its light is on; its errors as answers. */
    private suspend fun <T> stoppable(name: String, light: Boolean, test: Boolean = false, block: suspend () -> T): T {
        val gen = estops.get()
        val out = try {
            kotlinx.coroutines.coroutineScope {
                val job = async { use(block) }
                val r = Running(job, light || name in lightsOn(), test)
                running += r
                try {
                    job.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    if (job.isCancelled && isActive) throw ActionException("the camera was stopped by $stoppedBy")
                    throw e
                } finally {
                    running -= r
                }
            }
        } catch (e: ActionException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (estops.get() != gen) throw ActionException("the camera was stopped by $stoppedBy")
            throw ActionException("camera '$name': ${e.message ?: e.javaClass.simpleName}")
        }
        if (estops.get() != gen) throw ActionException("the camera was stopped by $stoppedBy")
        return out
    }

    // -- for testing (CameraLab.kt) -------------------------------------------------------------------

    private fun labActions(names: List<String>) {
        action(ActionSpec(
            "camera_test",
            "For testing how this phone's cameras behave, not for everyday pictures (capture): runs one camera session step by step with any of " +
                "Android's camera settings and answers with small pictures and what changed over time. Settings have Android's names, e.g. " +
                "android.control.afMode, android.control.afTrigger, android.lens.focusDistance (dioptres), android.control.zoomRatio; areas as [x, y, w, h, weight], " +
                "in fractions 0..1 or pixels. The flash is only for light. Pass timeout_ms of the steps' time + 35000 (and 3000 per picture).",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("camera") { put("type", "string"); if (names.size > 1) put("enum", JsonArray(names.map { JsonPrimitive(it) })) }
                    putJsonObject("open") { put("type", "string"); put("description", "open this Android camera id instead (e.g. a lens by itself, where the phone lets one)") }
                    putJsonObject("lenses") { put("type", "array"); putJsonObject("items") { put("type", "string") }; put("description", "one stream from each: 'own' (default: the lens of the camera chosen, asked for directly), 'none' (the phone chooses the lens) or a lens_id of get_hardware; at most ${CameraPlan.MAX_LENSES}") }
                    putJsonObject("zoom") { put("type", "number"); put("description", "default: the camera's own") }
                    putJsonObject("width") { put("type", "integer") }
                    putJsonObject("height") { put("type", "integer") }
                    putJsonObject("template") { put("type", "string"); put("enum", JsonArray(CameraPlan.TEMPLATES.map { JsonPrimitive(it) })) }
                    putJsonObject("light") { put("type", "boolean"); put("description", "the flash LED on throughout") }
                    putJsonObject("steps") {
                        put("type", "array"); put("maxItems", CameraPlan.MAX_STEPS)
                        putJsonObject("items") { put("type", "object") }
                        put("description", "each {set: {name: value} from here on, set_lens: the same for the lenses themselves, clear: [names], once: {name: value} for a single request, " +
                            "for_ms: how long it lasts (default 500; all steps together ${CameraPlan.MAX_MS / 1000} s), until: {key, in: [values], lens: true for the lens's own report} ends it earlier, picture: true, all: true (everything reported)}")
                    }
                    putJsonObject("log") { put("type", "array"); putJsonObject("items") { put("type", "string") }; put("description", "more reported settings to follow, by Android's name") }
                    putJsonObject("facts") { put("type", "boolean"); put("description", "also all the phone says about the camera and these lenses") }
                    putJsonObject("picture_side") { put("type", "integer"); put("description", "longest side of the pictures (default 480)") }
                }
                put("additionalProperties", false)
            },
            access = "explicit",
            accessMin = "normal",
            advanced = true,
            ui = buildJsonObject { put("group", "Camera test") },
        )) { a ->
            val (name, cam) = cameraOf(a)
            val plan = CameraPlan.parse(a, (cam.details["lens_id"] as? JsonPrimitive)?.content)
            if (plan.light && name !in lit) throw ActionException("camera '$name' has no light")
            for ((k, v) in plan.settings) CameraSettings.check(k, v, name in lit)
            val got = stoppable(name, plan.light, test = true) { withTimeoutOrNull(plan.limitMs) { source.lab(cam, source.chosenRotation ?: rotation, plan) } }
                ?: throw ActionException("the camera did not finish within ${plan.limitMs / 1000} s")
            got.pictures.map { Protocol.image(it, mime(it)) } + Protocol.jsonContent(JsonObject(mapOf<String, kotlinx.serialization.json.JsonElement>("camera" to JsonPrimitive(name)) + got.report))
        }
        // only telephoto lenses have such limits
        if (cameras.values.any { it.zoom != null }) action(ActionSpec(
            "camera_tuning",
            "For testing: the limits telephoto lenses are used with in this app's pictures and videos. Without anything it tells them; set changes some, " +
                "reset: true gives the normal ones back. Kept for ${TuningFor.KEEP_MS / 3_600_000} hours after the last change, or until the app starts anew; pictures say tuned: true meanwhile.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("set") { put("type", "object"); put("description", "own_focus_ms, search_ms (0: no search is asked for), from_near (true/false), blur_below (0: not checked), pause_ms, direct (${CameraTuning.DIRECT.joinToString(", ")}), near (true/false), keys ({Android's setting: value} on every request to the lens itself)") }
                    putJsonObject("reset") { put("type", "boolean") }
                }
                put("additionalProperties", false)
            },
            mutating = true,
            advanced = true,
            ui = buildJsonObject { put("group", "Camera test") },
        )) { a ->
            val from = if ((a["reset"] as? JsonPrimitive)?.booleanOrNull == true) CameraTuning() else source.tune(null).now
            val new = when (val s = a["set"]) { null, kotlinx.serialization.json.JsonNull -> from; is JsonObject -> from.with(s); else -> throw ActionException("set must be an object") }
            for ((k, v) in new.keys) CameraSettings.check(k, v, lit.isNotEmpty())
            // only asked: how long they are kept stays as it is
            val changes = (a["reset"] as? JsonPrimitive)?.booleanOrNull == true || (a["set"] as? JsonObject)?.isNotEmpty() == true
            val kept = try { source.tune(new.takeIf { changes }) } catch (e: IllegalArgumentException) { throw ActionException(e.message ?: "not possible") }
            buildJsonObject { put("limits", kept.now.json()); put("normal", CameraTuning().json()); put("tuned", kept.now != CameraTuning()); kept.leftMs?.let { put("normal_again_in_min", (it + 59_999) / 60_000) } }
        }
    }

    // -- for picture series ------------------------------------------------------------------------

    /** Whether series of pictures work here ([SeriesDriver]), and whether they can follow the changes of an area. */
    val canSeries: Boolean get() = "sheet" in source.features
    val canWatchSeries: Boolean get() = "watch_series" in source.features
    val hasLights: Boolean get() = lit.isNotEmpty()

    /** Which picture a series takes, checked: as capture's arguments. */
    class SeriesShot(val name: String, val camera: CameraInfo, val w: Int, val h: Int, val quality: Int, val light: Boolean, val shot: Shot) {
        /** The same without an exposure by hand. */
        fun ordinary() = SeriesShot(name, camera, w, h, quality, light, shot.copy(exposureMs = null, iso = null))
    }

    /** The cameras that do long exposures ([CameraSource.longExposure]). */
    private val longs = if ("long" in source.features && canSeries) cameras.filterValues { it.manual.exposure }.keys.toList() else emptyList()
    val canLong: Boolean get() = longs.isNotEmpty()

    /** The arguments of a long exposure, but for its length. */
    fun longProperties(b: kotlinx.serialization.json.JsonObjectBuilder) {
        val all = (actionSpecs().getValue("capture").inputSchema["properties"] as JsonObject)
        fun other(k: String, text: String) = all[k]?.let { b.put(k, JsonObject((it as JsonObject) + ("description" to JsonPrimitive(text)))) }
        for (k in listOf("camera", "width", "height", "quality", "crop")) all[k]?.let { b.put(k, it) }
        other("focus_m", "fixed focus at this distance in metres; in the dark better than the autofocus, which finds nothing there (100: stars, anything far away)")
        other("exposure_ms", "how long each single frame is exposed (default: chosen from the brightness, up to ${(LongPlan.FRAME_MS / 1000).toInt()} s; stars become lines after some 15 s, with a 5x lens after 4)")
        other("iso", "sensitivity of the frames (default: chosen)")
        all["white_balance"]?.let { b.put("white_balance", it) }
    }

    fun longShot(a: JsonObject): SeriesShot {
        val s = seriesShot(JsonObject(a - "light" + if ("width" in a || "height" in a) emptyMap() else mapOf("width" to JsonPrimitive(maxOf(width, 1920)), "height" to JsonPrimitive(maxOf(height, 1080)))))
        if (s.name !in longs) throw ActionException("camera '${s.name}' cannot do long exposures (cameras that can: ${longs.joinToString(", ")})")
        if (lightsOn().isNotEmpty()) throw ActionException("the camera's light is on: switch it off first (set_light)")
        return s
    }

    /** The camera does [ask] for a series until [shouldStop]; everybody else is told [others] meanwhile. */
    suspend fun longExposure(s: SeriesShot, ask: LongAsk, others: () -> String?, shouldStop: () -> Boolean, note: (String) -> Unit, picture: (LongPicture) -> Unit) {
        taken = others
        try {
            lock.withLock {
                // switched on while the first picture was taken: nobody could switch it off again
                if (lightsOn().isNotEmpty()) throw ActionException("the camera's light was switched on")
                source.longExposure(s.camera, source.chosenRotation ?: rotation, s.shot, s.w, s.h, ask, shouldStop, note, picture)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ActionException) {
            throw e
        } catch (e: Exception) {
            throw ActionException("camera '${s.name}': ${e.message ?: e.javaClass.simpleName}")
        } finally { taken = null }
    }

    fun seriesShot(a: JsonObject): SeriesShot {
        val (name, cam) = cameraOf(a)
        val (w, h) = sizeOf(a)
        val light = (a["light"] as? JsonPrimitive)?.booleanOrNull == true
        if (light && name !in lit) throw ActionException("camera '$name' has no light that may be used")
        return SeriesShot(name, cam, w, h, a.num("quality")?.toInt() ?: quality, light, shotOf(a, name, long = true))
    }

    /** The arguments that say which picture (camera, size, light, crop, focus, exposure, white balance), as capture has them. */
    fun seriesProperties(b: kotlinx.serialization.json.JsonObjectBuilder) {
        val all = (actionSpecs().getValue("capture").inputSchema["properties"] as JsonObject)
        for ((k, v) in all) if (k !in setOf("delay_s", "count", "interval_s")) b.put(k, v)
    }

    /** One picture; [warn] gets what is wrong with it though it came (not exposed as asked). */
    suspend fun seriesPicture(s: SeriesShot, warn: (String) -> Unit = {}): ByteArray =
        takeOne(s.name, s.camera, s.w, s.h, s.quality, s.light, s.shot, 0L).also { it.exposed?.strOrNull("warning")?.let(warn) }.data

    /** Watches for a series until [shouldStop], until somebody else needs the camera, or an emergency stop. */
    suspend fun watchSeries(s: SeriesShot, shouldStop: () -> Boolean, frame: (FloatArray) -> Boolean, warn: (String) -> Unit = {}, picture: (ByteArray) -> Unit) {
        val gen = estops.get()
        try {
            lock.withLock {
                // how the camera exposes is known from the first frame on
                var look = s.shot.byHand
                source.watchSeries(s.camera, source.chosenRotation ?: rotation, s.shot, s.w, s.h, s.light, { shouldStop() || waiting.get() > 0 || estops.get() != gen }, { grid ->
                    if (look) { look = false; source.exposed?.strOrNull("warning")?.let(warn) }
                    frame(grid)
                }, picture)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ActionException("camera '${s.name}': ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun sheet(layout: SheetLayout, pictures: List<Pair<String, () -> ByteArray>>): ByteArray = source.sheet(layout, pictures)

    // -- for video clips ---------------------------------------------------------------------------
    private val films = if ("video" in source.features) cameras.filterValues { it.video.isNotEmpty() } else emptyMap()
    val canVideo: Boolean get() = films.isNotEmpty()

    /** The arguments of a clip: what these cameras offer. */
    fun videoProperties(b: kotlinx.serialization.json.JsonObjectBuilder) {
        val modes = films.values.flatMap { it.video }
        fun each(f: (VideoMode) -> Int) = JsonArray(modes.map(f).distinct().sorted().map { JsonPrimitive(it) })
        val per = films.entries.joinToString("; ") { (n, c) -> n + " " + c.video.groupBy { it.fps }.toSortedMap().entries.joinToString(", ") { (fps, m) -> "$fps fps at ${m.map { it.lines }.distinct().sorted().joinToString("/")}" } }
        b.putJsonObject("camera") { put("type", "string"); put("enum", JsonArray(films.keys.map { JsonPrimitive(it) })); put("description", "which camera (default: ${defaultCamera().takeIf { it in films } ?: films.keys.first()})") }
        b.putJsonObject("fps") { put("type", "integer"); put("enum", each { it.fps }); put("description", "frames per second (default: the camera's fastest). $per") }
        b.putJsonObject("height") { put("type", "integer"); put("enum", each { it.lines }); put("description", "lines of the picture, e.g. 720 (default: the largest up to 1080 at this fps)") }
        val all = (actionSpecs().getValue("capture").inputSchema["properties"] as JsonObject)
        for (k in listOf("light", "exposure_ev", "white_balance", "focus_m", "iso")) all[k]?.let { b.put(k, it) }
        exposureTime(b)
    }

    /** How a clip is taken, checked. */
    class ClipShot(val name: String, val camera: CameraInfo, val mode: VideoMode, val shot: Shot, val light: Boolean)

    fun clipShot(a: JsonObject): ClipShot {
        val name = a.strOrNull("camera") ?: defaultCamera().takeIf { it in films } ?: films.keys.first()
        val cam = films[name] ?: throw ActionException("camera '$name' does not film (cameras that do: ${films.keys.joinToString(", ")})")
        val fps = a.num("fps")?.toInt() ?: cam.video.maxOf { it.fps }
        val modes = cam.video.filter { it.fps == fps }.ifEmpty { throw ActionException("camera '$name' films at ${cam.video.map { it.fps }.distinct().sorted().joinToString(", ")} fps, not $fps") }
        val lines = a.num("height")?.toInt()
        val mode = if (lines != null) modes.firstOrNull { it.lines == lines } ?: throw ActionException("camera '$name' films at $fps fps with ${modes.map { it.lines }.distinct().sorted().joinToString(", ")} lines, not $lines")
        else modes.filter { it.lines <= 1100 }.maxByOrNull { it.lines } ?: modes.minBy { it.lines }
        val light = (a["light"] as? JsonPrimitive)?.booleanOrNull == true
        if (light && name !in lit) throw ActionException("camera '$name' has no light that may be used")
        val shot = shotOf(JsonObject(a - "crop"), name)
        if (mode.highSpeed && (shot.byHand || shot.focusM != null)) {
            val slow = cam.video.filter { !it.highSpeed }.maxOfOrNull { it.fps }
            throw ActionException("at $fps fps the camera sets focus and exposure itself: leave out focus_m, exposure_ms and iso" + if (slow != null) ", or film at $slow fps or less" else "")
        }
        return ClipShot(name, cam, mode, shot, light)
    }

    /** Films [seconds] into [file]. */
    suspend fun video(c: ClipShot, seconds: Double, file: java.io.File, warn: (String) -> Unit = {}): VideoTaken {
        val gen = estops.get()
        return stoppable(c.name, c.light) {
            withTimeoutOrNull(((seconds + CAPTURE_TIMEOUT_S) * 1000).toLong()) { source.video(c.camera, source.chosenRotation ?: rotation, c.shot, c.mode, seconds, c.light, file) { estops.get() != gen } }?.also { if (c.shot.byHand) source.exposed?.strOrNull("warning")?.let(warn) }
        }?.let { v -> v.lens?.let { VideoTaken(v.timesS, v.w, v.h, named(it)) } ?: v } ?: throw ActionException("camera '${c.name}' did not deliver its video in time")
    }

    fun videoFrames(file: java.io.File, timesS: DoubleArray, n: List<Int>, crop: Crop?, maxSide: Int): List<ByteArray> = try {
        source.videoFrames(file, timesS, n, crop, maxSide)
    } catch (e: ActionException) {
        throw e
    } catch (e: Exception) {
        throw ActionException("the video's frames could not be read: ${e.message ?: e.javaClass.simpleName}")
    }

    /** The default camera's light on or off (a stroboscope blinks it); counted as set_light, so an emergency stop switches it off. */
    suspend fun switchLight(on: Boolean) {
        val name = defaultCamera()
        if (name !in lit) throw ActionException("camera '$name' has no light that may be used (the app's light switch)")
        use { source.setLight(cameras.getValue(name), on) }
        lights[lamp(name)] = on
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

    /** exposure_ms; [long]: also longer than the cameras say they can. */
    private fun exposureTime(b: kotlinx.serialization.json.JsonObjectBuilder, long: Boolean = false) {
        if (byHand.isEmpty()) return
        val stated = byHand.values.maxOf { it.exposureMs!!.endInclusive }
        val most = if (long) byHand.values.maxOf { it.longestMs } else stated
        b.putJsonObject("exposure_ms") {
            put("type", "number"); put("minimum", Protocol.num(byHand.values.minOf { it.exposureMs!!.start })); put("maximum", Protocol.num(most))
            put("description", "exposure time in ms by hand; without iso the ISO follows, so the brightness stays as automatic (e.g. 20 or 40 ms against a display's or lamp's flicker at 50 Hz, short to freeze a movement" +
                (if (byHand.size < cameras.size) "; only ${byHand.keys.joinToString(", ")}" else "") + "); above 1000 pass timeout_ms of at least 35000 + 3 × it" +
                if (most > stated) ". The camera states at most ${Protocol.num(stated)}; longer is tried, and the result says how long it really was" else "")
        }
    }

    /** crop, focus and exposure, for the sources (and cameras) that have them (a phone's camera); [long]: exposure times as [exposureTime]. */
    private fun shotProperties(b: kotlinx.serialization.json.JsonObjectBuilder, long: Boolean = false) {
        if ("crop" in source.features) b.put("crop", cropSchema("only this part of the picture as shown, fractions 0..1 (e.g. a display: {x: 0.3, y: 0.4, w: 0.4, h: 0.2}); taken at a higher resolution, so it stays sharp"))
        if ("focus" in source.features) b.putJsonObject("focus_m") { put("type", "number"); put("minimum", 0.02); put("maximum", 100); put("description", "fixed focus at this distance in metres (default: autofocus); where the camera has manual focus") }
        if ("exposure" in source.features) b.putJsonObject("exposure_ev") { put("type", "number"); put("minimum", -4); put("maximum", 4); put("description", "brighter (+) or darker (-) than automatic, in EV steps (e.g. -1 for a bright display)") }
        if (byHand.isNotEmpty()) {
            val some = if (byHand.size < cameras.size) "; only ${byHand.keys.joinToString(", ")}" else ""
            exposureTime(b, long)
            b.putJsonObject("iso") {
                put("type", "integer"); put("minimum", byHand.values.minOf { it.iso!!.first }); put("maximum", byHand.values.maxOf { it.iso!!.last })
                put("description", "sensitivity by hand: low for little noise; without exposure_ms the exposure time follows (keep the phone still$some)")
            }
        }
        if (balances.isNotEmpty()) b.putJsonObject("white_balance") {
            put("type", "string"); put("enum", JsonArray(balances.values.flatten().distinct().map { JsonPrimitive(it) }))
            put("description", "a fixed white balance (default: automatic), so that colours can be compared between pictures")
        }
    }

    private suspend fun measureFlicker(a: JsonObject, able: List<String>): JsonObject {
        val ready = able.filter { cameras.getValue(it).let { c -> c.manual.rowTime || source.hasRowTime(c) } }
        val name = a.strOrNull("camera") ?: (if (a.num("known_hz") == null) ready.ifEmpty { able } else able).let { l -> defaultCamera().takeIf { it in l } ?: l.first() }
        if (name !in able) throw ActionException("camera '$name' cannot measure flicker (cameras that can: ${able.joinToString(", ")})")
        val known = a.num("known_hz")
        if (known != null && known !in 200.0..20000.0) throw ActionException("known_hz must be 200 to 20000: the picture must show several of the light's periods")
        val cam = cameras.getValue(name)
        val shot = shotOf(JsonObject(a.filterKeys { it == "crop" || it == "exposure_ms" }), name)
        val got = stoppable(name, false) {
            withTimeoutOrNull((CAPTURE_TIMEOUT_S * 1000).toLong()) { source.rows(cam, source.chosenRotation ?: rotation, shot, FLICKER_FRAMES) }
        } ?: throw ActionException("the camera did not deliver its frames within ${CAPTURE_TIMEOUT_S.toInt()} s")
        if (got.frames.size < FLICKER_FRAMES / 2) throw ActionException("the camera delivered only ${got.frames.size} of $FLICKER_FRAMES frames: try again")
        if (known != null) return calibrate(name, cam, got, known)
        val lineS = got.lineS ?: throw ActionException("camera '$name' does not tell how fast it reads its rows: calibrate it once. Fill the picture with a light of a known frequency " +
            "(e.g. an LED on a function generator, 1000 Hz, 50 % duty) and call measure_flicker with known_hz; it is kept on the phone")
        val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Flicker.analyse(got.frames, lineS) }
        fun round(v: Double, digits: Int) = Protocol.num(java.math.BigDecimal(v).round(java.math.MathContext(digits)).toDouble())
        val bright = got.frames.sumOf { f -> f.rows.average() } / got.frames.size
        val cut = got.frames.sumOf { it.clipped.toDouble() } / got.frames.size
        val notes = buildList {
            if (bright < 0.01) add("too dark to tell: bring the light closer, or give a longer exposure_ms")
            if (cut > 0.02) add("the brightest parts are overexposed: the depth and the duty cycle are not exact")
            if (r.hz != null && !r.exact) add("several frequencies fit: true to within error_hz only; measure again with the phone still, or with the light filling the picture")
            if (r.hz != null && r.hz * got.exposureMs / 1000 > 0.3) add("the exposure is long for this frequency: the light flickers deeper than flicker_percent says; try a shorter exposure_ms")
            if (r.hz != null && !got.linear) add("this camera brightens dark parts by itself: the depth is an estimate")
        }
        return buildJsonObject {
            put("flicker", r.hz != null)
            if (r.hz != null) {
                put("frequency_hz", round(r.hz, if (r.exact) 7 else 3))
                put("error_hz", round(r.errorHz, 1))
                put("flicker_percent", round(r.percent, 3))
                put("duty_percent", Math.round(100 * r.duty))
                putJsonArray("period") { for (v in r.wave) add(Protocol.num(Math.round(v * 1000) / 1000.0)) }
            }
            putJsonArray("range_hz") { add(round(r.minHz, 2)); add(round(r.maxHz, 2)) }
            put("exposure_ms", round(got.exposureMs, 3))
            put("iso", got.iso)
            put("row_time_us", round(lineS * 1e6, 4))
            if (got.calibrated) put("calibrated", true)
            put("camera", name)
            if (notes.isNotEmpty()) putJsonArray("notes") { notes.forEach { add(it) } }
        }
    }

    /** The row time of camera [name], from a light that flickers with [hz]. */
    private suspend fun calibrate(name: String, cam: CameraInfo, got: RowFrames, hz: Double): JsonObject {
        if (got.lineS != null && !got.calibrated) throw ActionException("camera '$name' tells its row time itself: nothing to calibrate, call measure_flicker without known_hz")
        val line = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Flicker.calibrate(got.frames, hz) }
            ?: throw ActionException("not calibrated: the picture shows no stripes that fit ${Protocol.num(hz)} Hz. The light must fill the picture (out of focus), flicker deeply with exactly " +
                "this frequency (within 0.05 %; a function generator, or a PWM whose real frequency is known), best 500 to 3000 Hz, and the phone must be still")
        source.keepRowTime(cam, line)
        return buildJsonObject {
            put("calibrated", true); put("camera", name)
            put("row_time_us", Protocol.num(java.math.BigDecimal(line * 1e6).round(java.math.MathContext(4)).toDouble()))
            put("known_hz", Protocol.num(hz)); put("exposure_ms", Protocol.num(java.math.BigDecimal(got.exposureMs).round(java.math.MathContext(3)).toDouble()))
        }
    }

    /** The picture asked for, checked against what the camera [name] can do. */
    private fun shotOf(a: JsonObject, name: String, long: Boolean = false): Shot {
        val ms = a.num("exposure_ms")
        val iso = a.num("iso")?.toInt()
        val balance = a.strOrNull("white_balance")
        if (ms != null || iso != null) {
            val m = byHand[name] ?: throw ActionException("camera '$name' has no exposure by hand" + if (byHand.isEmpty()) "" else " (cameras with it: ${byHand.keys.joinToString(", ")})")
            val most = if (long) m.longestMs else m.exposureMs!!.endInclusive
            if (ms != null && ms !in m.exposureMs!!.start..most) throw ActionException("camera '$name' exposes ${Protocol.num(m.exposureMs.start)} to ${Protocol.num(most)} ms, not ${Protocol.num(ms)}")
            if (iso != null && iso !in m.iso!!) throw ActionException("camera '$name' has ISO ${m.iso.first} to ${m.iso.last}, not $iso")
        }
        if (balance != null && balance !in balances[name].orEmpty()) {
            throw ActionException("camera '$name' has no white balance '$balance'" + (balances[name]?.let { " (it has ${it.joinToString(", ")})" } ?: ""))
        }
        return Shot(
            crop = if ("crop" in source.features) Crop.parse(a["crop"] as? JsonObject) else null,
            focusM = if ("focus" in source.features) a.num("focus_m") else null,
            exposureEv = if ("exposure" in source.features) a.num("exposure_ev") else null,
            exposureMs = ms, iso = iso, whiteBalance = balance,
        )
    }

    /** Width and height asked for: only one side given, the other follows the default size's aspect ratio (960 wide: 960 x 540 for 1280 x 720). */
    private fun sizeOf(a: JsonObject): Pair<Int, Int> {
        val aw = a.num("width")?.toInt()
        val ah = a.num("height")?.toInt()
        val w = aw ?: ah?.let { maxOf(16, Math.round(it.toDouble() * width / height).toInt()) } ?: width
        val h = ah ?: aw?.let { maxOf(16, Math.round(it.toDouble() * height / width).toInt()) } ?: height
        return w to h
    }

    private fun cameraOf(a: JsonObject): Pair<String, CameraInfo> {
        val name = a.strOrNull("camera") ?: defaultCamera()
        return name to (cameras[name] ?: throw ActionException("unknown camera '$name' (cameras: ${cameras.keys.joinToString(", ")})"))
    }

    private suspend fun capture(a: JsonObject): List<JsonObject> {
        val (name, cam) = cameraOf(a)
        val (w, h) = sizeOf(a)
        val q = a.num("quality")?.toInt() ?: quality
        val light = (a["light"] as? JsonPrimitive)?.booleanOrNull == true
        if (light && name !in lit) throw ActionException("camera '$name' has no light" + if (lit.isEmpty()) "" else " (cameras with one: ${lit.joinToString(", ")})")
        val delayMs = a.num("delay_s")?.takeIf { it > 0 }?.let { (it * 1000).toLong() } ?: 0L
        val shot = shotOf(a, name, long = true)
        val count = if ("series" in source.features) (a.num("count")?.toInt() ?: 1).coerceIn(1, MAX_SERIES) else 1
        val intervalMs = ((a.num("interval_s") ?: 2.0).coerceIn(0.0, 60.0) * 1000).toLong()
        if (count == 1) return picture(name, takeOne(name, cam, w, h, q, light, shot, delayMs))
        // a series: the pictures in order, then what each is (when it was taken)
        val out = mutableListOf<JsonObject>()
        val meta = mutableListOf<JsonObject>()
        val t0 = System.currentTimeMillis()
        val gen = estops.get()
        for (i in 0 until count) {
            if (i > 0) delay(intervalMs)
            if (estops.get() != gen) throw ActionException("the series was stopped by an emergency stop after $i picture(s)")
            val taken = takeOne(name, cam, w, h, q, light, shot, if (i == 0) delayMs else 0L)
            val data = taken.data
            val size = imageSize(data)
            out += Protocol.image(data, mime(data))
            meta += buildJsonObject { put("n", i + 1); put("t_s", (System.currentTimeMillis() - t0) / 1000.0); put("width", size?.first); put("height", size?.second); put("bytes", data.size); taken.exposed?.forEach { (k, v) -> put(k, v) } }
        }
        out += Protocol.jsonContent(buildJsonObject { put("camera", name); put("taken_at", Protocol.isoNow()); put("pictures", JsonArray(meta)) })
        return out
    }

    private suspend fun waitForChange(a: JsonObject): List<JsonObject> {
        val (name, cam) = cameraOf(a)
        val (w, h) = sizeOf(a)
        val shot = shotOf(a, name)
        val timeoutS = (a.num("timeout_s") ?: 60.0).coerceIn(1.0, MAX_WATCH_S)
        val detector = ChangeDetector(level = (a.num("level") ?: 0.12).coerceIn(0.02, 0.8), percent = (a.num("sensitivity_percent") ?: 2.0).coerceIn(0.2, 50.0))
        var share = 0.0
        val t0 = System.currentTimeMillis()
        // one job emergency_stop can end (as a picture with light: a light switched on stays on while watching)
        val gen = estops.get()
        val seen = try {
            kotlinx.coroutines.coroutineScope {
                val job = async {
                    use {
                        source.watch(cam, source.chosenRotation ?: rotation, shot, w, h, (timeoutS * 1000).toLong()) { grid -> detector.feed(grid)?.let { share = it; true } ?: false }
                    }
                }
                val r = Running(job, name in lightsOn())
                running += r
                try {
                    job.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    if (job.isCancelled && isActive) throw ActionException("the watching was stopped by $stoppedBy")
                    throw e
                } finally {
                    running -= r
                }
            }
        } catch (e: ActionException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ActionException("camera '$name': ${e.message ?: e.javaClass.simpleName}")
        }
        if (estops.get() != gen) throw ActionException("the watching was stopped by $stoppedBy")
        val after = (System.currentTimeMillis() - t0) / 1000.0
        val changed = seen.changed
        // the very frame of the change (a blinking LED is caught), else a picture of the end as capture takes it
        val data = seen.moment?.takeIf { changed } ?: takeOne(name, cam, w, h, quality, false, shot, 0L).data
        val size = imageSize(data)
        return listOf(
            Protocol.image(data, mime(data)),
            Protocol.jsonContent(buildJsonObject {
                put("changed", changed)
                put("after_s", Math.round(after * 10) / 10.0)
                if (changed) put("changed_percent", Math.round(share * 10) / 10.0)
                if (changed && seen.moment != null) put("picture", "the frame of the change, at the watching resolution: capture again for a sharper one")
                put("width", size?.first); put("height", size?.second); put("camera", name); put("taken_at", Protocol.isoNow())
            }),
        )
    }

    private fun mime(data: ByteArray) = Protocol.sniffImageMime(data)?.takeIf { it != "image/bmp" }
        ?: throw ActionException("the ${source.backend} camera did not return a JPEG or PNG picture (${data.size} bytes)")

    /** A picture, with how the camera says it was exposed. */
    /** [exposed] with the lens as this driver calls its cameras (the configuration can name them). */
    private fun named(exposed: JsonObject): JsonObject {
        val lens = exposed.strOrNull("lens") ?: return exposed
        val own = cameras.entries.firstOrNull { it.value.name == lens }?.key ?: return exposed
        return JsonObject(exposed + ("lens" to JsonPrimitive(own)))
    }

    private class Taken(val data: ByteArray, val exposed: JsonObject?)

    private fun picture(name: String, taken: Taken): List<JsonObject> {
        val data = taken.data
        val size = imageSize(data)
        return listOf(
            Protocol.image(data, mime(data)),
            Protocol.jsonContent(buildJsonObject {
                put("width", size?.first); put("height", size?.second)
                put("taken_at", Protocol.isoNow()); put("camera", name); put("bytes", data.size)
                taken.exposed?.forEach { (k, v) -> put(k, v) }
            }),
        )
    }

    /** One picture, its delay included, as one job emergency_stop can end (see Running). */
    private suspend fun takeOne(name: String, cam: CameraInfo, w: Int, h: Int, q: Int, light: Boolean, shot: Shot, delayMs: Long): Taken {
        // a long exposure comes on top
        val limitS = CAPTURE_TIMEOUT_S + 3 * (cam.manual.exposureMs?.endInclusive?.takeIf { shot.byHand }?.let { shot.exposureMs ?: it } ?: 0.0) / 1000
        val taken = try {
            kotlinx.coroutines.coroutineScope {
                val job = async {
                    if (delayMs > 0) delay(delayMs)
                    use {
                        val rot = source.chosenRotation ?: rotation
                        withTimeoutOrNull((limitS * 1000).toLong()) {
                            val data = when {
                                shot != Shot() -> source.take(cam, w, h, q, warmupS, rot, light, shot)
                                light -> source.take(cam, w, h, q, warmupS, rot, true)
                                else -> source.take(cam, w, h, q, warmupS, rot)
                            }
                            Taken(data, source.exposed?.let(::named))
                        }
                    }
                }
                val r = Running(job, light || name in lightsOn())
                running += r
                try {
                    job.await()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    if (job.isCancelled && isActive) throw ActionException("the picture was not taken: stopped by $stoppedBy")
                    throw e
                } finally {
                    running -= r
                }
            } ?: throw ActionException("the camera gave no picture within ${limitS.toInt()} s")
        } catch (e: ActionException) {
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) { // IOException, SecurityException, the camera API's errors
            throw ActionException("camera '$name': ${e.message ?: e.javaClass.simpleName}")
        }
        mime(taken.data)
        shots++
        return taken
    }

    companion object {
        /** A camera that exposes a last frame of up to 10 s closes only after it. */
        private const val ENDING_MS = 20_000L
        const val MAX_SIDE = 4096
        const val MAX_SERIES = 10
        const val MAX_WATCH_S = 250.0 // and 50 s for the camera's start and the last picture: the hub waits 300 s at most
        const val MAX_DELAY_S = 30.0
        fun cropSchema(text: String) = buildJsonObject {
            put("type", "object")
            put("description", text)
            putJsonObject("properties") { for (k in listOf("x", "y", "w", "h")) putJsonObject(k) { put("type", "number"); put("minimum", 0); put("maximum", 1) } }
            putJsonArray("required") { for (k in listOf("x", "y", "w", "h")) add(k) }
            put("additionalProperties", false)
        }

        const val CAPTURE_TIMEOUT_S = 30.0
        const val FLICKER_FRAMES = 40
        const val MAX_FLICKER_MS = 10.0
        /** How long emergency_stop waits for the camera when switching its light off (the hub allows 10 s). */
        const val STOP_WAIT_MS = 6000L
        val ROTATIONS = listOf(0, 90, 180, 270)
        const val DESCRIPTION = "A camera for single pictures, e.g. to look at a screen or a board while debugging."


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
class SimCameraSource(
    /** With a light (as a phone's flash LED): for the measurement engine's tests; off by default, as the PC agent's simulated camera. */
    private val light: Boolean = false,
) : CameraSource {
    override val backend = "sim"
    private var n = 0
    override fun cameras() = listOf(CameraInfo("", "main"))

    override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray =
        testPicture(minOf(maxW, 640), minOf(maxH, 480), n++ + (System.currentTimeMillis() / 500).toInt())

    override val features = setOf("frames", "sheet", "watch_series")
    override fun hasLight(camera: CameraInfo) = light
    @Volatile private var torch = false
    override suspend fun setLight(camera: CameraInfo, on: Boolean) { torch = on }
    override fun isLightOn(camera: CameraInfo) = torch

    /** What the simulated camera sees: brightness (0..1) of the area at a time (s); default a mark passing 5 times a second. */
    @Volatile var scene: (Double) -> Double = { t -> if ((t * 5) % 1.0 < 0.2) 0.9 else 0.2 }

    /** 30 frames a second of [scene], in real time. */
    override suspend fun frames(camera: CameraInfo, rotation: Int, shot: Shot, light: Boolean, shouldStop: () -> Boolean, frame: (CamFrame) -> Unit) {
        val t0 = System.nanoTime()
        var k = 0L
        while (!shouldStop()) {
            val t = t0 + k * 33_333_333L
            val wait = (t - System.nanoTime()) / 1_000_000
            if (wait > 0) kotlinx.coroutines.delay(wait)
            val b = scene((t - t0) / 1e9).toFloat()
            frame(CamFrame(t, FloatArray(32 * 24) { b }, 0f, 0f))
            k++
        }
    }

    /** 10 looks a second at [scene]. */
    override suspend fun watchSeries(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, light: Boolean, shouldStop: () -> Boolean, frame: (FloatArray) -> Boolean, picture: (ByteArray) -> Unit) {
        val t0 = System.nanoTime()
        while (!shouldStop()) {
            val b = scene((System.nanoTime() - t0) / 1e9).toFloat()
            if (frame(FloatArray(32 * 24) { b })) picture(take(camera, maxW, maxH, 80, 0.0, rotation))
            kotlinx.coroutines.delay(100)
        }
    }

    /** The test pictures side by side, without texts. */
    override fun sheet(layout: SheetLayout, pictures: List<Pair<String, () -> ByteArray>>): ByteArray {
        val out = ByteArray(layout.width * layout.height * 3)
        for ((i, p) in pictures.withIndex()) {
            val (w, h, px) = Png.decodeRgb(p.second())
            for (y in 0 until layout.pictureH) for (x in 0 until layout.cellW - SheetLayout.GAP) {
                val from = (y * h / layout.pictureH * w + x * w / (layout.cellW - SheetLayout.GAP)) * 3
                px.copyInto(out, ((i / layout.columns * layout.cellH + y) * layout.width + i % layout.columns * layout.cellW + x) * 3, from, from + 3)
            }
        }
        return Png.rgb(layout.width, layout.height, out)
    }

    companion object {
        fun testPicture(width: Int, height: Int, n: Int): ByteArray {
            val w = maxOf(16, width)
            val h = maxOf(16, height)
            val t = n * 0.6
            val bar = (n * 37) % w
            val px = ByteArray(w * h * 3)
            var k = 0
            for (y in 0 until h) {
                val by = y / 8 * 8
                for (x in 0 until w) {
                    if (kotlin.math.abs(x - bar) < maxOf(2, w / 40)) { px[k++] = -1; px[k++] = -1; px[k++] = -1; continue }
                    val bx = x / 8 * 8
                    px[k++] = (127 + 127 * kotlin.math.sin(bx.toDouble() / w * 6.28 + t)).toInt().toByte()
                    px[k++] = (127 + 127 * kotlin.math.sin(by.toDouble() / h * 6.28 + t * 0.7)).toInt().toByte()
                    px[k++] = (((bx + by) * 255 / (w + h)) and 0xff).toByte()
                }
            }
            return Png.rgb(w, h, px)
        }
    }
}
