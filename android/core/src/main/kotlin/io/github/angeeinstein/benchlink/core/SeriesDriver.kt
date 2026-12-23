package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.max
import kotlin.math.min

/**
 * Picture series (trait series/1, docs/SERIES.md): the phone watches a display for hours with its
 * camera and keeps a picture every so often, or whenever the watched part changes, in files on the
 * phone. It goes on without a connection and with the screen off. They are read as contact sheets:
 * many pictures with their times on one; single pictures at full size.
 *
 * A video clip (clip_record) is kept and read the same way: its pictures are the frames of its video,
 * at the highest rate the camera offers, each with its exact time.
 *
 * Everything here is the camera's: its choice for AI agents and its switch in the app count.
 */
class SeriesDriver(
    deviceId: String,
    config: DeviceConfig,
    private val store: SessionStore,
    private val camera: CameraDriver,
) : Driver(deviceId, config) {
    override val vendor = "benchlink"
    override val model = "Picture series"
    override val kind = "series"
    override val category: String get() = "camera"
    override val description = "Pictures over hours on the phone, read as contact sheets."
    override val outputs: Boolean get() = false
    override val traits = listOf("series/1")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var current: Run? = null
    private val startLock = Any()

    init {
        action(ActionSpec(
            "series_start",
            "Take pictures by itself for hours, e.g. of an instrument's display: one every every_s seconds" +
                (if (camera.canWatchSeries) ", or with on_change whenever the watched part (crop) changes" else "") +
                ". They stay on the phone; it goes on without a connection until series_stop, max_hours or max_pictures. " +
                "Answers with the first picture: check that crop, focus and brightness are right. Read it with series_sheet, also while it runs.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("name") { put("type", "string"); put("maxLength", MAX_NAME); put("description", "what it shows, e.g. \"battery discharge\"") }
                    putJsonObject("every_s") {
                        put("type", "number"); put("minimum", MIN_EVERY_S); put("maximum", 3600)
                        put("description", "seconds from one picture to the next (default ${DEFAULT_EVERY_S.toInt()}; a camera needs about 2 s per picture)" + if (camera.canWatchSeries) "; with on_change the shortest time between two (default 1)" else "")
                    }
                    if (camera.canWatchSeries) {
                        putJsonObject("on_change") { put("type", "boolean"); put("default", false); put("description", "a picture only when the area changes; the camera then stays on (warm phone, more power: connect a charger)") }
                        putJsonObject("sensitivity_percent") { put("type", "number"); put("minimum", 0.2); put("maximum", 50); put("description", "on_change: how much of the area must change, in % (default 2: a digit of a display)") }
                        putJsonObject("level") { put("type", "number"); put("minimum", 0.02); put("maximum", 0.8); put("description", "on_change: how much brighter or darker a spot must get, 0..1 (default 0.12)") }
                    }
                    putJsonObject("max_hours") { put("type", "number"); put("minimum", 0.001); put("maximum", MAX_HOURS); put("description", "stop by itself after (default ${DEFAULT_HOURS.toInt()})") }
                    putJsonObject("max_pictures") { put("type", "integer"); put("minimum", 1); put("maximum", MAX_PICTURES); put("description", "stop by itself after (default $MAX_PICTURES)") }
                    camera.seriesProperties(this)
                }
                put("additionalProperties", false)
            },
            mutating = true,
            access = "explicit",
            accessMin = "normal",
            ui = group(),
        )) { a -> startSeries(a) }
        if (camera.canVideo) action(ActionSpec(
            "clip_record",
            "Film a short clip, as fast as the phone's camera can (see fps), to see a quick movement frame by frame: a relay, a spring, " +
                "a drop, a display that flickers past. Answers with an overview of its frames; look closer with series_sheet " +
                "(from_s/to_s or from_n/to_n, crop) and series_picture: every frame has its number and exact time. The video (MP4, no sound) stays " +
                "on the phone with the picture series, for download in the dashboard. High rates need much light. " +
                "Pass timeout_ms of at least seconds × 1000 + 45000.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("name") { put("type", "string"); put("maxLength", MAX_NAME); put("description", "what it shows, e.g. \"relay switching\"") }
                    putJsonObject("seconds") { put("type", "number"); put("minimum", 0.1); put("maximum", MAX_CLIP_S); put("description", "length (default ${DEFAULT_CLIP_S.toInt()}); it begins about 2 s after the call (a telephoto lens that searches its focus: up to 15 s; sooner with focus_m)") }
                    camera.videoProperties(this)
                }
                put("additionalProperties", false)
            },
            mutating = true,
            access = "explicit",
            accessMin = "normal",
            ui = group(),
        )) { a -> recordClip(a) }
        action(ActionSpec("series_stop", "End the running picture series; its pictures stay on the phone.", mutating = true, ui = group())) {
            val r = current ?: throw ActionException("no picture series is running")
            r.finish("stopped")
            describe(r.id)
        }
        action(ActionSpec("series_list", "The picture series on the phone, newest first: name, start, length, pictures, size; and the space they take.", ui = group())) {
            buildJsonObject {
                put("running", current?.id?.let { JsonPrimitive(it) } ?: JsonNull)
                putJsonArray("series") { for (id in store.ids().asReversed()) runCatching { short(id) }.getOrNull()?.let { add(it) } }
                put("bytes", store.total())
                put("bytes_limit", store.limit())
            }
        }
        action(ActionSpec(
            "series_info",
            "Everything about one picture series but its pictures: how it was taken, when each picture was (t_s, for a long series only some), problems.",
            schema { series() },
            ui = group(),
        )) { a -> describe(id(a)) }
        action(ActionSpec(
            "series_sheet",
            "Pictures of a series on one contact sheet, row by row, each with its number and time (h:mm:ss since the start). " +
                "Look at the whole series first (count pictures spread evenly over it), then at the part you need " +
                "(from_s/to_s or from_n/to_n), then at single ones with series_picture.",
            schema {
                series()
                putJsonObject("from_s") { put("type", "number"); put("minimum", 0); put("description", "default: the start") }
                putJsonObject("to_s") { put("type", "number"); put("minimum", 0); put("description", "default: the end") }
                putJsonObject("from_n") { put("type", "integer"); put("minimum", 1); put("description", "from this picture on (they count from 1)") }
                putJsonObject("to_n") { put("type", "integer"); put("minimum", 1) }
                putJsonObject("count") { put("type", "integer"); put("minimum", 1); put("maximum", MAX_ON_SHEET); put("description", "at most so many pictures, spread evenly over the range (default $DEFAULT_ON_SHEET)") }
                putJsonObject("columns") { put("type", "integer"); put("minimum", 1); put("maximum", 12); put("description", "default: so that the pictures get largest") }
                putJsonObject("size") { put("type", "integer"); put("minimum", 400); put("maximum", 2400); put("description", "the sheet's longest side in pixels (default $DEFAULT_SIDE)") }
                clipCrop()
            },
            access = "explicit",
            accessMin = "normal",
            ui = group(),
        )) { a -> sheet(a) }
        action(ActionSpec(
            "series_picture",
            "One picture of a series at full size: number n, or the one shown at at_s (default: the last).",
            schema {
                series()
                putJsonObject("n") { put("type", "integer"); put("minimum", 1) }
                putJsonObject("at_s") { put("type", "number"); put("minimum", 0); put("description", "the last picture up to this time since the start") }
                clipCrop()
            },
            access = "explicit",
            accessMin = "normal",
            ui = group(),
        )) { a -> picture(a) }
        action(ActionSpec(
            "series_keep",
            "Keep a picture series: it is not deleted to make room for new ones (keep: false lets it go again).",
            schema(required = listOf("series")) { series(); putJsonObject("keep") { put("type", "boolean"); put("description", "default true") } },
            mutating = true,
            ui = group(),
        )) { a ->
            val id = id(a)
            val keep = (a["keep"] as? JsonPrimitive)?.booleanOrNull != false
            val r = current?.takeIf { it.id == id }
            if (r != null) r.setKept(keep) else store.update(id, "kept" to JsonPrimitive(keep))
            short(id)
        }
        action(ActionSpec(
            "series_delete", "Delete a picture series with all its pictures from the phone.",
            schema(required = listOf("series")) { series() },
            mutating = true, access = "dashboard", confirm = true, ui = group(),
        )) { a ->
            val id = id(a)
            store.delete(id)
            buildJsonObject { put("deleted", id) }
        }
        action(ActionSpec(
            "series_read",
            "A piece of one of a series' files, for the download in the dashboard.",
            schema(required = listOf("series", "file")) {
                series()
                putJsonObject("file") { put("type", "string"); put("maxLength", 64) }
                putJsonObject("offset") { put("type", "integer"); put("minimum", 0) }
                putJsonObject("length") { put("type", "integer"); put("minimum", 1); put("maximum", SessionDriver.MAX_PIECE) }
            },
            access = "dashboard", ui = group(),
        )) { a -> readFile(a) }
        action(ActionSpec("get_info", "Whether a picture series runs, and the limits.", ui = group())) {
            buildJsonObject {
                put("on_change", camera.canWatchSeries)
                put("video", camera.canVideo)
                put("max_hours", MAX_HOURS)
                put("max_pictures", MAX_PICTURES)
                put("running", current?.id?.let { JsonPrimitive(it) } ?: JsonNull)
                put("bytes", store.total())
                put("bytes_limit", store.limit())
                put("docs", "docs/SERIES.md in the benchlink repository")
            }
        }
        action(ActionSpec("emergency_stop", "Ends a picture series that uses the camera's light; any other goes on.", mutating = true)) {
            val r = current
            when {
                r == null -> "nothing to switch off"
                !r.shot.light -> "nothing to switch off: the picture series goes on (series_stop ends it)"
                else -> { r.finish("emergency stop"); "the picture series with light ended" }
            }
        }
    }

    /** The running series, for the app's own card. */
    data class Now(val id: String, val name: String, val pictures: Int, val everyS: Double, val onChange: Boolean)

    fun running(): Now? = current?.state()

    /** Ends the running one from the app. */
    suspend fun stopNow() { current?.finish("stopped") }

    override suspend fun stopRecording(): String? = current?.let { it.finish(SessionDriver.ON_PHONE); "the picture series" }

    override suspend fun close() {
        current?.finish("the app's agent stopped")
        scope.cancel()
    }

    // -- schemas and small helpers ---------------------------------------------------------------
    private fun group() = buildJsonObject { put("group", "Picture series") }

    private fun schema(required: List<String> = emptyList(), props: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", "object")
        putJsonObject("properties", props)
        if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(it) } }
        put("additionalProperties", false)
    }

    private fun JsonObjectBuilder.series() = putJsonObject("series") { put("type", "string"); put("maxLength", 32); put("description", "from series_list (default: the newest)") }

    private fun JsonObjectBuilder.clipCrop() {
        if (camera.canVideo) put("crop", CameraDriver.cropSchema("of a video clip: only this part of its frames, fractions 0..1"))
    }

    // a clip that is just being filmed has no series.json yet
    private fun id(a: JsonObject): String = a.strOrNull("series")?.takeIf { it.isNotEmpty() }?.also { store.folder(it) }
        ?: store.ids().lastOrNull { i -> current?.id == i || runCatching { store.meta(i) }.isSuccess } ?: throw ActionException("no picture series on this phone yet (series_start takes one)")

    private fun r3(v: Double) = Protocol.num(Math.round(v * 1000) / 1000.0)
    /** A picture's time: a clip's frames are only some ms apart. */
    private fun time(p: Pic) = if (p.bytes == 0) Protocol.num(Math.round(p.t * 1e5) / 1e5) else r3(p.t)

    /** One picture: where it lies in pictures.mjpeg (0 bytes: a frame of the clip's video), and when it was taken. */
    private class Pic(val n: Int, val t: Double, val offset: Long, val bytes: Int, val w: Int, val h: Int)

    /** The index of a series that has ended, kept while its sheets are looked through. */
    @Volatile private var cached: Pair<String, List<Pic>>? = null

    private fun pics(id: String): List<Pic> {
        current?.takeIf { it.id == id }?.let { return it.list() }
        cached?.takeIf { it.first == id }?.let { return it.second }
        if (isClip(id)) {
            val m = store.meta(id)
            val (w, h) = (m.num("width")?.toInt() ?: 0) to (m.num("height")?.toInt() ?: 0)
            return File(store.folder(id), FRAMES).readLines().drop(1).mapIndexedNotNull { i, l -> l.toDoubleOrNull()?.let { Pic(i + 1, it, 0, 0, w, h) } }.also { cached = id to it }
        }
        val f = File(store.folder(id), INDEX)
        val size = File(store.folder(id), PICTURES).length()
        val out = ArrayList<Pic>()
        if (f.isFile) f.useLines { lines ->
            for (l in lines.drop(1)) {
                val c = l.split(',')
                // a line cut off by a crash, or one whose picture did not get to the storage
                val p = runCatching { Pic(out.size + 1, c[0].toDouble(), c[1].toLong(), c[2].toInt(), c[3].toInt(), c[4].toInt()) }.getOrNull() ?: continue
                if (p.offset + p.bytes <= size) out += p
            }
        }
        // still running when it was read by a driver that is just closing: not kept
        if (runCatching { store.meta(id).str("state") }.getOrNull() == "done") cached = id to out
        return out
    }

    private fun isClip(id: String) = File(store.folder(id), VIDEO).isFile

    /** Frames of a clip, no larger than [maxSide]. */
    private fun frames(id: String, all: List<Pic>, which: List<Pic>, crop: Crop?, maxSide: Int): List<ByteArray> =
        camera.videoFrames(File(store.folder(id), VIDEO), DoubleArray(all.size) { all[it].t }, which.map { it.n - 1 }, crop, maxSide)

    /** The part of a clip's frames asked for. */
    private fun cropOf(a: JsonObject, id: String): Crop? = Crop.parse(a["crop"] as? JsonObject)?.also {
        if (!isClip(id)) throw ActionException("crop is for video clips: a picture series was cropped when it was taken")
    }

    private fun load(id: String, p: Pic): ByteArray = ByteArray(p.bytes).also { b ->
        RandomAccessFile(File(store.folder(id), PICTURES), "r").use { it.seek(p.offset); it.readFully(b) }
    }

    private fun meta(id: String): JsonObject = current?.takeIf { it.id == id }?.meta() ?: store.meta(id)

    private fun short(id: String): JsonObject {
        val m = meta(id)
        return buildJsonObject {
            put("series", id)
            for (k in listOf("name", "started", "state", "duration_s", "ended_by", "every_s", "on_change", "video", "fps", "kept")) m[k]?.let { put(k, it) }
            put("pictures", if (id == cached?.first || current?.id == id || m.str("ended_by").startsWith("interrupted")) pics(id).size else m.num("pictures")?.toInt() ?: 0)
            put("bytes", store.bytes(id))
        }
    }

    private fun describe(id: String): JsonObject {
        val m = meta(id)
        val list = pics(id)
        val files = store.files(id)
        return buildJsonObject {
            put("series", id)
            for ((k, v) in m) put(k, v)
            put("pictures", list.size)
            list.firstOrNull()?.let { put("width", it.w); put("height", it.h) }
            putJsonArray("times_s") { for (p in spread(list, MAX_TIMES)) add(time(p)) }
            putJsonArray("files") { for (f in files) add(buildJsonObject { put("name", f.name); put("bytes", f.length()) }) }
            put("bytes", files.sumOf { it.length() })
        }
    }

    /** At most [n] of them, evenly, the first and the last included. */
    private fun spread(l: List<Pic>, n: Int): List<Pic> = when {
        l.size <= n -> l
        n == 1 -> listOf(l.first())
        else -> (0 until n).map { l[Math.round(it.toDouble() * (l.size - 1) / (n - 1)).toInt()] }
    }

    // -- filming -----------------------------------------------------------------------------------
    /** Room for [bytes] more, or why not. */
    private fun room(bytes: Long = 0) {
        if (!store.makeRoom() || !store.fits(bytes)) throw ActionException("the kept series ${if (bytes > 0) "leave too little of" else "already take all"} the space series may have: download and delete some, or let some go (series_keep keep: false)${if (bytes > 0) ", or film for a shorter time" else ""}")
        if (store.free() < SessionDriver.MIN_FREE + bytes) throw ActionException("the phone has less than ${(SessionDriver.MIN_FREE + bytes) shr 20} MB of free storage")
    }

    private suspend fun recordClip(a: JsonObject): List<JsonObject> {
        val c = camera.clipShot(a)
        val seconds = (a.num("seconds") ?: DEFAULT_CLIP_S).coerceIn(0.1, MAX_CLIP_S)
        room((c.mode.bitrate / 8 * seconds * 1.5).toLong())
        val by = kotlin.coroutines.coroutineContext[ActivityLog.Caller]?.by
        val started = Protocol.isoNow()
        val id = store.create()
        store.begun(id)
        var ok = false
        val info = try {
            val folder = store.folder(id)
            var warned: String? = null
            val v = camera.video(c, seconds, File(folder, VIDEO)) { warned = it }
            val t = v.timesS
            if (t.size < 2) throw ActionException("the camera delivered no video")
            val fps = (t.size - 1) / (t.last() - t.first())
            File(folder, FRAMES).writeText(t.joinToString("\n", "t_s\n", "\n") { "%.6f".format(java.util.Locale.ROOT, it) })
            store.writeMeta(id, buildJsonObject {
                put("name", a.strOrNull("name")?.trim().orEmpty())
                put("device", deviceId)
                put("started", started)
                by?.let { put("started_by", it.text()) }
                put("state", "done")
                put("duration_s", r3(t.last() + 1 / fps))
                put("video", true)
                put("fps", Protocol.num(Math.round(fps * 100) / 100.0))
                put("fps_asked", c.mode.fps)
                // gaps where the phone could not keep up (or a long exposure by hand)
                put("missed_frames", (1 until t.size).sumOf { maxOf(0, Math.round((t[it] - t[it - 1]) * c.mode.fps).toInt() - 1) })
                put("camera", c.name)
                put("width", v.w); put("height", v.h)
                v.lens?.forEach { (k, x) -> put(k, x) }
                for (k in listOf("focus_m", "exposure_ev", "exposure_ms", "iso", "white_balance", "light")) a[k]?.let { put(k, it) }
                warned?.let { w -> putJsonArray("problems") { add(w) } }
                put("kept", false)
                put("pictures", t.size)
            })
            ok = true
            store.makeRoom() // while this one counts as running: the older ones go
            JsonObject(short(id) + store.meta(id).filterKeys { it in setOf("fps_asked", "missed_frames", "camera", "width", "height", "lens", "lens_by", "zoom", "lens_note", "problems") })
        } finally {
            store.ended(id)
            if (!ok) runCatching { store.delete(id) }
        }
        return try {
            val s = sheet(buildJsonObject { put("series", id); put("count", CLIP_OVERVIEW) })
            listOf(s[0], Protocol.jsonContent(JsonObject(info + ("shown" to (s[1]["data"] as JsonObject).getValue("shown")))))
        } catch (e: ActionException) { // the video itself is there
            listOf(Protocol.jsonContent(JsonObject(info + ("note" to JsonPrimitive("${e.message} (the video can be downloaded in the dashboard)")))))
        }
    }

    // -- taking ------------------------------------------------------------------------------------
    private suspend fun startSeries(a: JsonObject): List<JsonObject> {
        val onChange = camera.canWatchSeries && (a["on_change"] as? JsonPrimitive)?.booleanOrNull == true
        val shot = camera.seriesShot(a)
        fun busy() = current?.let { throw ActionException("the picture series ${it.id} is running already: series_stop first") }
        busy()
        room()
        val caller = kotlin.coroutines.coroutineContext[ActivityLog.Caller]
        // the first picture before anything else: a camera that cannot be used says so here
        var warned: String? = null
        val first = camera.seriesPicture(shot) { warned = it }
        val r = synchronized(startLock) {
            busy()
            Run(
                id = store.create(), name = a.strOrNull("name")?.trim().orEmpty(), by = caller?.by, shot = shot, asked = a, onChange = onChange,
                everyS = max(MIN_EVERY_S, a.num("every_s") ?: if (onChange) 1.0 else DEFAULT_EVERY_S),
                detector = SeriesDetector((a.num("level") ?: 0.12).coerceIn(0.02, 0.8), (a.num("sensitivity_percent") ?: 2.0).coerceIn(0.2, 50.0)),
                maxS = (a.num("max_hours") ?: DEFAULT_HOURS).coerceIn(0.001, MAX_HOURS) * 3600,
                maxN = (a.num("max_pictures")?.toInt() ?: MAX_PICTURES).coerceIn(1, MAX_PICTURES),
            ).also { store.begun(it.id); current = it }
        }
        try {
            warned?.let(r::note)
            r.begin(first, caller)
        } catch (e: Exception) {
            withContext(NonCancellable) { r.finish(null) }
            runCatching { store.delete(r.id) }
            throw if (e is CancellationException || e is ActionException) e else ActionException("the series did not start: ${e.message ?: e.javaClass.simpleName}")
        }
        return listOf(Protocol.image(first, mime(first)), Protocol.jsonContent(short(r.id)))
    }

    private fun mime(b: ByteArray) = Protocol.sniffImageMime(b) ?: "image/jpeg"

    private inner class Run(
        val id: String,
        val name: String,
        val by: ActivityLog.By?,
        val shot: CameraDriver.SeriesShot,
        private val asked: JsonObject,
        val onChange: Boolean,
        val everyS: Double,
        private val detector: SeriesDetector,
        private val maxS: Double,
        private val maxN: Int,
    ) {
        private val folder = store.folder(id)
        private val t0 = System.nanoTime()
        private val started = Protocol.isoNow()
        private val lock = Any()
        private val pics = ArrayList<Pic>()
        private val out = FileOutputStream(File(folder, PICTURES))
        private val index = FileOutputStream(File(folder, INDEX))
        private var end = 0L
        private var failed = 0
        private val problems = LinkedHashSet<String>()
        private var kept = false
        private var duration: Double? = null
        /** Why it ends, once that is known. */
        @Volatile private var reason: String? = null
        private val done = CompletableDeferred<Unit>()
        private var job: Job? = null
        @Volatile private var began = false

        private fun nowS() = (System.nanoTime() - t0) / 1e9
        fun list(): List<Pic> = synchronized(lock) { pics.toList() }
        fun state() = Now(id, name, synchronized(lock) { pics.size }, everyS, onChange)
        fun setKept(k: Boolean) { synchronized(lock) { kept = k }; save() }
        private fun save() = synchronized(out) { store.writeMeta(id, meta()) }

        fun begin(first: ByteArray, caller: ActivityLog.Caller?) {
            index.write("$COLUMNS\n".toByteArray())
            add(first, null)
            save()
            began = true
            job = scope.launch(caller ?: EmptyCoroutineContext, CoroutineStart.UNDISPATCHED) {
                try {
                    if (onChange) watch() else everySoOften()
                } catch (e: CancellationException) {
                    // finish() says why
                } catch (e: Exception) {
                    Log.w(tag, "series $id: $e")
                    ends("error: ${e.message ?: e.javaClass.simpleName}")
                }
                withContext(NonCancellable) { complete() }
            }
        }

        /** The first reason counts. */
        private fun ends(why: String) = synchronized(lock) { if (reason == null) reason = why }

        /** Whether it is over: its time, its pictures or the space are used up, or somebody ended it. */
        private fun over(): Boolean {
            if (reason == null && nowS() >= maxS) ends("max_hours")
            return reason != null
        }

        private suspend fun everySoOften() {
            var next = everyS
            while (!over()) {
                val wait = min(next, maxS) - nowS()
                if (wait > 0) delay((wait * 1000).toLong() + 1)
                if (over()) return
                try {
                    val b = camera.seriesPicture(shot, ::note)
                    if (over()) return
                    add(b, null)
                } catch (e: ActionException) {
                    problem(e)
                }
                // on its beat: a time that has passed (a slow camera, somebody else used it) is left out
                next = max(next + everyS, Math.ceil(nowS() / everyS - 1e-6) * everyS)
            }
        }

        private suspend fun watch() {
            while (!over()) {
                val until = nowS() + ROUND_S
                detector.restart()
                var share = 0.0
                try {
                    camera.watchSeries(shot, { over() || nowS() > until }, { grid ->
                        detector.feed(grid, nowS() - last() >= everyS)?.let { share = it; true } ?: false
                    }, ::note) { add(it, share) }
                    delay(20) // whoever waits for the camera gets it first
                } catch (e: ActionException) {
                    problem(e)
                    delay(RETRY_MS)
                }
            }
        }

        private fun last(): Double = synchronized(lock) { pics.lastOrNull()?.t ?: 0.0 }

        /** Something wrong with the pictures, though they came (not exposed as asked). */
        fun note(text: String) {
            // the camera's exact values differ a little each time: said once
            synchronized(lock) { if (problems.none { it.substringBefore(':') == text.substringBefore(':') }) problems.add(text) }
        }

        private fun problem(e: Exception) {
            val new = synchronized(lock) { failed++; problems.size < 20 && problems.add(e.message ?: e.javaClass.simpleName) }
            if (new) Log.w(tag, "series $id: ${e.message}")
        }

        /** Keeps a picture: first its bytes, then its line in the index. */
        private fun add(b: ByteArray, changed: Double?) {
            try {
                val n = synchronized(lock) {
                    if (reason != null || pics.size >= maxN) return
                    val (w, h) = CameraDriver.imageSize(b) ?: (0 to 0)
                    val p = Pic(pics.size + 1, nowS(), end, b.size, w, h)
                    out.write(b)
                    index.write("${r3(p.t)},${p.offset},${p.bytes},$w,$h,${changed?.let { Math.round(it * 10) / 10.0 } ?: ""}\n".toByteArray())
                    end += b.size
                    pics += p
                    p.n
                }
                if (n >= maxN) ends("max_pictures")
                else if (n % 10 == 0) {
                    save()
                    if (!store.makeRoom()) ends("the space for picture series is used up")
                    else if (store.free() < SessionDriver.MIN_FREE) ends("the phone's storage is almost full")
                }
            } catch (e: java.io.IOException) {
                ends("the picture could not be stored: ${e.message}")
            }
        }

        /** Ends it once; every caller waits until the files are complete. null: it did not start. */
        suspend fun finish(why: String?) = withContext(NonCancellable) {
            ends(why ?: "error")
            val j = job
            if (!began) complete() else { j?.cancel(); done.await() }
        }

        private fun complete() {
            if (done.isCompleted) return
            synchronized(lock) { duration = nowS() }
            try {
                out.close(); index.close()
                save()
            } catch (e: Exception) {
                Log.w(tag, "series $id: could not be completed: $e")
            } finally {
                current = null
                store.ended(id)
                done.complete(Unit)
            }
            val why = reason ?: return
            if (began && why != "stopped") emitEvent("series_ended", buildJsonObject { put("series", id); put("reason", why) }, if (why.startsWith("max_")) "info" else "warning")
        }

        fun meta(): JsonObject = synchronized(lock) {
            val d = duration
            buildJsonObject {
                put("name", name)
                put("device", deviceId)
                put("started", started)
                by?.let { put("started_by", it.text()) }
                put("state", if (d == null) "recording" else "done")
                put("duration_s", r3(d ?: nowS()))
                if (d != null) put("ended_by", reason ?: "stopped")
                put("every_s", Protocol.num(everyS))
                put("on_change", onChange)
                put("camera", shot.name)
                for (k in listOf("crop", "focus_m", "exposure_ev", "exposure_ms", "iso", "white_balance", "light")) asked[k]?.let { put(k, it) }
                put("kept", kept)
                put("pictures", pics.size)
                if (failed > 0) put("failed", failed)
                if (problems.isNotEmpty()) putJsonArray("problems") { problems.forEach { add(it) } }
            }
        }
    }

    // -- reading -----------------------------------------------------------------------------------
    private suspend fun sheet(a: JsonObject): List<JsonObject> = withContext(Dispatchers.IO) {
        val id = id(a)
        val all = pics(id)
        val fromS = a.num("from_s") ?: 0.0
        val toS = a.num("to_s") ?: Double.MAX_VALUE
        val fromN = a.num("from_n")?.toInt() ?: 1
        val toN = a.num("to_n")?.toInt() ?: Int.MAX_VALUE
        val part = all.filter { it.t in fromS..toS && it.n in fromN..toN }
        if (part.isEmpty()) throw ActionException(if (all.isEmpty()) "series $id has no pictures" else "no pictures in this range: series $id has ${all.size}, from ${r3(all.first().t)} to ${r3(all.last().t)} s")
        val shown = spread(part, (a.num("count")?.toInt() ?: DEFAULT_ON_SHEET).coerceIn(1, MAX_ON_SHEET))
        val crop = cropOf(a, id)
        val (pw, ph) = max(1, ((crop?.w ?: 1.0) * shown[0].w).toInt()) to max(1, ((crop?.h ?: 1.0) * shown[0].h).toInt())
        val layout = SheetLayout.of(shown.size, pw, ph, (a.num("size")?.toInt() ?: DEFAULT_SIDE).coerceIn(400, 2400), a.num("columns")?.toInt())
        val image = try {
            if (isClip(id)) {
                val f = frames(id, all, shown, crop, max(layout.cellW, layout.cellH))
                camera.sheet(layout, shown.mapIndexed { i, p -> "${p.n}  ${"%.1f".format(java.util.Locale.ROOT, p.t * 1000)} ms" to { f[i] } })
            } else camera.sheet(layout, shown.map { p -> "${p.n}  ${clock(p.t)}" to { load(id, p) } })
        } catch (e: OutOfMemoryError) {
            throw ActionException("the phone has too little memory for this sheet: ask for a smaller size")
        }
        listOf(
            Protocol.image(image, mime(image)),
            Protocol.jsonContent(buildJsonObject {
                put("series", id)
                put("pictures", all.size)
                put("in_range", part.size)
                put("columns", layout.columns)
                put("width", layout.width); put("height", layout.height)
                put("cell_width", layout.cellW); put("cell_height", layout.cellH)
                putJsonArray("shown") { for (p in shown) add(buildJsonObject { put("n", p.n); put("t_s", time(p)) }) }
                put("started", meta(id).str("started"))
            }),
        )
    }

    private suspend fun picture(a: JsonObject): List<JsonObject> = withContext(Dispatchers.IO) {
        val id = id(a)
        val all = pics(id)
        val n = a.num("n")?.toInt()
        val at = a.num("at_s")
        val p = (when {
            n != null -> all.getOrNull(n - 1)
            at != null -> all.lastOrNull { it.t <= at } ?: all.firstOrNull()
            else -> all.lastOrNull()
        }) ?: throw ActionException("series $id has no picture ${n ?: ""} (it has ${all.size})")
        val crop = cropOf(a, id)
        val b = if (isClip(id)) frames(id, all, listOf(p), crop, max(p.w, p.h)).single() else load(id, p)
        val (w, h) = if (crop == null) p.w to p.h else CameraDriver.imageSize(b) ?: (p.w to p.h)
        listOf(Protocol.image(b, mime(b)), Protocol.jsonContent(buildJsonObject { put("series", id); put("n", p.n); put("t_s", time(p)); put("pictures", all.size); put("width", w); put("height", h) }))
    }

    private suspend fun readFile(a: JsonObject): List<JsonObject> = withContext(Dispatchers.IO) {
        val id = id(a)
        if (current?.id == id) throw ActionException("the picture series $id is still running: series_stop first, then its files are complete")
        val f = store.file(id, a.str("file"))
        val (b, meta) = SessionDriver.piece(f, a)
        listOf(Protocol.data(b), Protocol.jsonContent(JsonObject(mapOf("series" to JsonPrimitive(id)) + meta)))
    }

    companion object {
        const val PICTURES = "pictures.mjpeg"
        const val INDEX = "pictures.csv"
        const val COLUMNS = "t_s,offset,bytes,width,height,changed_percent"
        /** A clip's video, and the times of its frames. */
        const val VIDEO = "video.mp4"
        const val FRAMES = "frames.csv"
        const val DEFAULT_CLIP_S = 2.0
        const val MAX_CLIP_S = 30.0
        const val CLIP_OVERVIEW = 12
        const val MAX_NAME = 200
        const val MIN_EVERY_S = 0.5
        const val DEFAULT_EVERY_S = 10.0
        const val DEFAULT_HOURS = 12.0
        const val MAX_HOURS = 72.0
        const val MAX_PICTURES = 10_000
        const val DEFAULT_ON_SHEET = 20
        const val MAX_ON_SHEET = 60
        const val DEFAULT_SIDE = 1600
        const val MAX_TIMES = 1000
        /** Watching starts anew after this time, so the exposure follows the daylight. */
        const val ROUND_S = 600.0
        /** Until a camera that could not be used is tried again. */
        const val RETRY_MS = 10_000L

        /** 3725.4 -> "1:02:05". */
        fun clock(t: Double): String = t.toLong().let { "%d:%02d:%02d".format(java.util.Locale.ROOT, it / 3600, it / 60 % 60, it % 60) }
    }
}
