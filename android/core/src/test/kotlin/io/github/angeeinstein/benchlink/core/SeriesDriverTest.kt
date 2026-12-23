package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Picture series with the simulated camera: taking, following changes, sheets, files, a crash. */
class SeriesDriverTest {
    private val dir = File.createTempFile("series", "").let { it.delete(); it.mkdirs(); it }
    @AfterTest fun cleanUp() { dir.deleteRecursively() }

    /** The simulated camera; [broken]: it gives no pictures for now. */
    private class Src(val sim: SimCameraSource = SimCameraSource(light = true)) : CameraSource by sim {
        @Volatile var broken = false
        @Volatile var watched = 0
        override var exposed: JsonObject? = null
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean): ByteArray = take(camera, maxW, maxH, quality, warmupS, rotation)
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray {
            if (broken) throw java.io.IOException("the camera is in use by another app")
            return sim.take(camera, maxW, maxH, quality, warmupS, rotation)
        }
        override suspend fun watchSeries(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, light: Boolean, shouldStop: () -> Boolean, frame: (FloatArray) -> Boolean, picture: (ByteArray) -> Unit) {
            watched++
            sim.watchSeries(camera, rotation, shot, maxW, maxH, light, shouldStop, frame, picture)
        }
    }

    private class Phone(val store: SessionStore, val src: Src = Src()) {
        val opts = buildJsonObject { put("options", buildJsonObject { put("width", 64); put("height", 48) }) }
        val cam = CameraDriver("p", DeviceConfig("p", "k", "camera", opts), src)
        val s = SeriesDriver("p", DeviceConfig("p", "k", "series", opts), store, cam)
        suspend fun call(a: String, args: String = "{}") = s.handle(a, Json.parseToJsonElement(args))
        suspend fun json(a: String, args: String = "{}") = call(a, args).first { it.s("type") == "json" }["data"]!!.jsonObject
        suspend fun close() { s.close(); cam.close() }
    }

    private fun store() = SessionStore(dir, what = "series")

    @Test fun takesPicturesAndShowsThemOnSheets() = runBlocking<Unit> {
        val p = Phone(store())
        val first = p.call("series_start", """{"name": "discharge", "every_s": 0.5}""")
        assertEquals(listOf("image", "json"), first.map { it.s("type") })
        val id = first[1]["data"]!!.jsonObject.s("series")
        assertFailsWith<ActionException> { p.call("series_start") }
        delay(1300)
        // read while it runs; the files only afterwards
        assertTrue(p.json("series_sheet")["pictures"]!!.jsonPrimitive.int in 3..4)
        assertTrue("still running" in assertFailsWith<ActionException> { p.call("series_read", """{"series": "$id", "file": "pictures.csv"}""") }.message!!)
        assertFailsWith<ActionException> { p.call("series_delete", """{"series": "$id"}""") }
        delay(1300)
        val done = p.json("series_stop")
        assertEquals(listOf("done", "stopped", "discharge"), listOf(done.s("state"), done.s("ended_by"), done.s("name")))
        val n = done["pictures"]!!.jsonPrimitive.int
        assertTrue(n in 5..7, "$done")
        val times = done["times_s"]!!.jsonArray.map { it.jsonPrimitive.double }
        assertEquals(n, times.size)
        // on the beat of half a second
        for ((i, t) in times.withIndex()) assertEquals(i * 0.5, t, 0.25)

        val all = p.call("series_sheet", """{"count": 3}""")
        val meta = all[1]["data"]!!.jsonObject
        assertEquals(listOf(1, n), meta["shown"]!!.jsonArray.map { it.jsonObject["n"]!!.jsonPrimitive.int }.let { listOf(it.first(), it.last()) })
        assertEquals(3, meta["shown"]!!.jsonArray.size)
        val png = Base64.getDecoder().decode(all[0].s("data"))
        assertEquals(CameraDriver.imageSize(png), meta["width"]!!.jsonPrimitive.int to meta["height"]!!.jsonPrimitive.int)
        val part = p.json("series_sheet", """{"from_n": 2, "to_n": 4, "columns": 1}""")
        assertEquals(listOf(2, 3, 4), part["shown"]!!.jsonArray.map { it.jsonObject["n"]!!.jsonPrimitive.int })
        assertEquals(1, part["columns"]!!.jsonPrimitive.int)
        assertEquals(listOf(2, 3), p.json("series_sheet", """{"from_s": 0.3, "to_s": 1.3}""")["shown"]!!.jsonArray.map { it.jsonObject["n"]!!.jsonPrimitive.int })
        assertTrue("it has" in assertFailsWith<ActionException> { p.call("series_picture", """{"n": 99}""") }.message!!)
        assertTrue("no pictures in this range" in assertFailsWith<ActionException> { p.call("series_sheet", """{"from_s": 50}""") }.message!!)
        assertEquals(2, p.json("series_picture", """{"at_s": 0.8}""")["n"]!!.jsonPrimitive.int)

        // the files: the index says where each picture lies
        val rows = File(dir, "$id/pictures.csv").readLines()
        assertEquals("t_s,offset,bytes,width,height,changed_percent", rows[0])
        val data = File(dir, "$id/pictures.mjpeg").readBytes()
        val c = rows[2].split(',')
        val second = Base64.getDecoder().decode(p.call("series_picture", """{"n": 2}""")[0].s("data"))
        assertContentEquals(data.copyOfRange(c[1].toInt(), c[1].toInt() + c[2].toInt()), second)
        val got = p.call("series_read", """{"series": "$id", "file": "pictures.mjpeg", "offset": 5, "length": 100}""")
        assertContentEquals(data.copyOfRange(5, 105), Base64.getDecoder().decode(got[0].s("data")))
        assertTrue("series.json" in done["files"]!!.jsonArray.map { it.jsonObject.s("name") })

        p.call("series_keep", """{"series": "$id"}""")
        assertEquals("true", p.json("series_list")["series"]!!.jsonArray[0].jsonObject.s("kept"))
        p.call("series_delete", """{"series": "$id"}""")
        assertTrue(p.json("series_list")["series"]!!.jsonArray.isEmpty() && dir.list()!!.isEmpty())
        p.close()
    }

    @Test fun followsTheChangesAndLetsOthersUseTheCamera() = runBlocking<Unit> {
        val p = Phone(store())
        var level = 0.3
        p.src.sim.scene = { level }
        p.call("series_start", """{"on_change": true, "every_s": 0.5}""")
        delay(1200)
        assertEquals(2, p.s.running()!!.pictures, "the start, and how it looks when the watching begins")
        level = 0.8
        delay(500)
        assertEquals(3, p.s.running()!!.pictures)
        // others get the camera in between; what changes meanwhile is found too
        val before = p.src.watched
        val t0 = System.nanoTime()
        p.cam.handle("capture", JsonNull)
        assertTrue((System.nanoTime() - t0) / 1e9 < 1.0)
        delay(900)
        assertTrue(p.src.watched > before)
        assertEquals(3, p.s.running()!!.pictures)
        val info = p.json("series_stop")
        assertEquals("true", info.s("on_change"))
        assertTrue(File(dir, "${info.s("series")}/pictures.csv").readLines().last().endsWith(",100.0"))
        p.close()
    }

    /** A series the camera does not expose as asked says so, once; and Stop in the phone's notification ends it. */
    @Test fun saysWhatTheCameraDidOtherwiseAndEndsAtThePhone() = runBlocking<Unit> {
        val p = Phone(store())
        p.src.exposed = buildJsonObject { put("exposure_ms", 20.0); put("warning", "not exposed as asked: the camera took it with 20 ms") }
        p.call("series_start", """{"every_s": 0.5}""")
        p.src.exposed = buildJsonObject { put("exposure_ms", 19.9); put("warning", "not exposed as asked: the camera took it with 19.9 ms") }
        delay(800)
        assertEquals("the picture series", p.s.stopRecording())
        val info = p.json("series_info")
        assertEquals("stopped on the phone", info.s("ended_by"))
        assertEquals(1, info["problems"]!!.jsonArray.size, "$info")
        assertTrue("with 20 ms" in info["problems"].toString() && "failed" !in info, "$info")
        assertNull(p.s.stopRecording())
        p.close()
    }

    @Test fun endsByItselfAndGoesOnAfterErrors() = runBlocking<Unit> {
        val p = Phone(store())
        p.src.broken = true
        assertTrue("in use" in assertFailsWith<ActionException> { p.call("series_start") }.message!!)
        assertNull(p.s.running())
        assertTrue(dir.list()!!.isEmpty())
        p.src.broken = false
        p.call("series_start", """{"every_s": 0.5, "max_pictures": 3}""")
        p.src.broken = true
        delay(700)
        p.src.broken = false
        delay(1500)
        var info = p.json("series_info")
        assertEquals("max_pictures", info.s("ended_by"))
        assertEquals(3, info["pictures"]!!.jsonPrimitive.int)
        assertTrue(info["failed"]!!.jsonPrimitive.int >= 1 && "in use" in info["problems"].toString(), "$info")
        assertEquals("series_ended", p.s.takeEvents().single().s("name"))
        p.call("series_start", """{"every_s": 3600, "max_hours": 0.001}""")
        // only one with the light is ended by an emergency stop
        assertTrue("goes on" in p.call("emergency_stop")[0].s("text"))
        delay(4200)
        info = p.json("series_info")
        assertEquals("max_hours", info.s("ended_by"))
        p.call("series_start", """{"light": true}""")
        p.call("emergency_stop")
        assertEquals("emergency stop", p.json("series_info").s("ended_by"))
        p.call("series_start")
        p.close()
        assertEquals("the app's agent stopped", store().let { it.meta(it.ids().last()) }.s("ended_by"))
    }

    @Test fun aCrashLeavesWhatWasTaken() = runBlocking<Unit> {
        val f = File(dir, "20260101-000000").apply { mkdirs() }
        val pic = SimCameraSource.testPicture(32, 32, 1)
        File(f, "series.json").writeText("""{"name": "x", "state": "recording", "duration_s": 1}""")
        File(f, "pictures.mjpeg").writeBytes(pic + pic + pic.copyOf(10))
        File(f, "pictures.csv").writeText("t_s,offset,bytes,width,height,changed_percent\n0,0,${pic.size},32,32,\n10,${pic.size},${pic.size},32,32,\n20,${2 * pic.size},${pic.size},32,32,\n30,1")
        val p = Phone(store())
        val s = p.json("series_list")["series"]!!.jsonArray.single().jsonObject
        assertEquals(2, s["pictures"]!!.jsonPrimitive.int)
        assertEquals(20.0, s["duration_s"]!!.jsonPrimitive.double)
        assertTrue(s.s("ended_by").startsWith("interrupted"))
        assertContentEquals(pic, Base64.getDecoder().decode(p.call("series_picture")[0].s("data")))
        p.close()
    }

    @Test fun detectorKeepsWhatItSaw() {
        val d = SeriesDetector(settle = 2)
        fun g(v: Double, digit: Double = v) = FloatArray(100) { (if (it < 5) digit else v).toFloat() }
        d.feed(g(0.4), true); assertNull(d.feed(g(0.4), true))
        // the picture of the start may show something else: this state gets one as well, once
        assertNull(d.feed(g(0.4), false))
        d.restart(); repeat(2) { assertNull(d.feed(g(0.4), true)) }
        assertEquals(0.0, d.feed(g(0.4), true)!!, 0.01)
        assertNull(d.feed(g(0.45), true))
        assertNull(d.feed(g(0.4, 0.9), false), "too soon after the last picture: it waits")
        assertEquals(5.0, d.feed(g(0.4, 0.9), true)!!, 0.01)
        assertNull(d.feed(g(0.4, 0.9), true), "this is how it looks now")
        // a new round with another exposure: no change; with another digit: one
        d.restart(); repeat(2) { assertNull(d.feed(g(0.6, 0.99), true)) }
        assertNull(d.feed(g(0.6, 0.99), true))
        d.restart(); repeat(2) { assertNull(d.feed(g(0.6, 0.1), true)) }
        assertNotNull(d.feed(g(0.6, 0.1), true))
    }

    @Test fun sheetsUseTheSpace() {
        assertEquals(SheetLayout(1, 1, 1284, 720), SheetLayout.of(1, 1280, 720, 1600))
        for ((n, w, h) in listOf(Triple(20, 1280, 720), Triple(7, 720, 1280), Triple(60, 400, 100), Triple(3, 100, 100))) {
            val l = SheetLayout.of(n, w, h, 1600)
            assertTrue(l.width <= 1600 && l.height <= 1600 && l.columns * l.rows >= n && l.cellW <= w + SheetLayout.GAP, "$n $w x $h: $l")
            assertEquals(w.toDouble() / h, (l.cellW - SheetLayout.GAP).toDouble() / l.pictureH, 0.05)
        }
        // extreme shapes keep to the size asked for too
        for ((w, h) in listOf(1 to 1280, 1280 to 1, 20 to 720)) for (n in listOf(1, 20, 60)) {
            val l = SheetLayout.of(n, w, h, 1600)
            assertTrue(l.width <= 1600 && l.height <= 60 * (8 + SheetLayout.TEXT_H), "$n $w x $h: $l")
        }
        assertEquals(4, SheetLayout.of(20, 1280, 720, 1600).columns)
        val px = ByteArray(5 * 3 * 3) { it.toByte() }
        assertContentEquals(px, Png.decodeRgb(Png.rgb(5, 3, px)).third)
    }

    /** A phone that films: high speed on one camera, up to 30 fps on the other. Its frames are pictures of their number's size. */
    private class Film(val sim: SimCameraSource = SimCameraSource(light = true)) : CameraSource by sim {
        override val features = setOf("crop", "focus", "exposure", "sheet", "video")
        override fun cameras() = listOf(
            CameraInfo("0", "back", video = listOf(VideoMode(1920, 1080, 30), VideoMode(1280, 720, 30), VideoMode(1280, 720, 240, true), VideoMode(1920, 1080, 120, true))),
            CameraInfo("1", "front", video = listOf(VideoMode(640, 480, 30))), CameraInfo("2", "back2"),
        )
        override fun hasLight(camera: CameraInfo) = camera.name == "back"
        var asked: VideoMode? = null
        var broken = false
        var hang = false
        var starting = false
        val waits = kotlinx.coroutines.CompletableDeferred<Unit>()
        var size = 1000
        var lens: JsonObject? = null
        val read = mutableListOf<Triple<List<Int>, Crop?, Int>>()
        override suspend fun video(camera: CameraInfo, rotation: Int, shot: Shot, mode: VideoMode, seconds: Double, light: Boolean, file: File, shouldStop: () -> Boolean): VideoTaken {
            asked = mode
            file.writeBytes(ByteArray(size))
            if (hang) delay(60_000)
            // as the phone does while its camera gets ready
            if (starting) { waits.complete(Unit); while (!shouldStop()) delay(5); throw java.io.IOException("stopped while it started") }
            if (broken) throw java.io.IOException("the camera refused this high-speed video")
            // every frame but one
            return VideoTaken(DoubleArray((seconds * mode.fps).toInt() - 1) { (if (it < 10) it else it + 1) / mode.fps.toDouble() }, mode.h, mode.w, lens)
        }
        override fun videoFrames(file: File, timesS: DoubleArray, n: List<Int>, crop: Crop?, maxSide: Int): List<ByteArray> {
            read += Triple(n, crop, maxSide)
            return n.map { Png.rgb(9, 16, ByteArray(9 * 16 * 3)) }
        }
    }

    @Test fun aNewClipIsNeverWhatMakesRoom() = runBlocking<Unit> {
        val src = Film()
        val opts = buildJsonObject { put("options", buildJsonObject { put("width", 64); put("height", 48) }) }
        val cam = CameraDriver("p", DeviceConfig("p", "k", "camera", opts), src)
        val st = SessionStore(dir, maxBytes = 10_000_000, what = "series")
        val d = SeriesDriver("p", DeviceConfig("p", "k", "series", opts), st, cam)
        suspend fun clip(args: String = """{"seconds": 1}""") = d.handle("clip_record", Json.parseToJsonElement(args)).first { it.s("type") == "json" }["data"]!!.jsonObject.s("series")
        src.size = 5_000_000
        val kept = clip()
        d.handle("series_keep", Json.parseToJsonElement("""{"series": "$kept"}"""))
        src.size = 3_000_000
        val old = clip()
        // larger than expected: the older one goes, the new one stays, also when it does not fit beside the kept one
        src.size = 6_000_000
        val new = clip()
        assertEquals(listOf(kept, new), st.ids())
        assertTrue(old !in st.ids())
        // no room beside the kept one: said before filming, and nothing is deleted for it
        src.asked = null
        src.size = 1000
        assertTrue("leave too little" in assertFailsWith<ActionException> { clip("""{"seconds": 10}""") }.message!!)
        assertEquals(null, src.asked)
        assertTrue(kept in st.ids())
        d.close(); cam.close()
    }

    @Test fun aVideoClipIsReadLikeASeries() = runBlocking<Unit> {
        val src = Film()
        val opts = buildJsonObject { put("options", buildJsonObject { put("width", 64); put("height", 48) }) }
        val cam = CameraDriver("p", DeviceConfig("p", "k", "camera", opts), src)
        val st = store()
        val d = SeriesDriver("p", DeviceConfig("p", "k", "series", opts), st, cam)
        suspend fun call(a: String, args: String = "{}") = d.handle(a, Json.parseToJsonElement(args))
        suspend fun json(a: String, args: String = "{}") = call(a, args).first { it.s("type") == "json" }["data"]!!.jsonObject

        val out = call("clip_record", """{"name": "relay", "seconds": 1}""")
        assertEquals(listOf("image", "json"), out.map { it.s("type") })
        assertEquals(VideoMode(1280, 720, 240, true), src.asked) // the fastest, by itself
        val m = out[1]["data"]!!.jsonObject
        assertEquals(239, m["pictures"]!!.jsonPrimitive.int)
        assertEquals(1, m["missed_frames"]!!.jsonPrimitive.int)
        assertEquals(12, m["shown"]!!.jsonArray.size)
        assertEquals(listOf(720, 1280), listOf(m["width"]!!.jsonPrimitive.int, m["height"]!!.jsonPrimitive.int))
        // a frame's exact time, a part of the clip, a part of its frames
        val some = json("series_sheet", """{"from_s": 0.02, "to_s": 0.03, "crop": {"x": 0.5, "y": 0.5, "w": 0.5, "h": 0.1}}""")
        assertEquals(listOf(6 to 0.02083, 7 to 0.025, 8 to 0.02917), some["shown"]!!.jsonArray.map { it.jsonObject["n"]!!.jsonPrimitive.int to it.jsonObject["t_s"]!!.jsonPrimitive.double })
        assertEquals(listOf(5, 6, 7) to 0.1, src.read.last().let { it.first to it.second!!.h })
        val one = json("series_picture", """{"n": 12}""")
        assertEquals(0.05, one["t_s"]!!.jsonPrimitive.double)
        assertEquals(1280, src.read.last().third)
        val id = m.s("series")
        assertEquals(listOf("frames.csv", "series.json", "video.mp4"), json("series_info")["files"]!!.jsonArray.map { it.jsonObject.s("name") })
        assertEquals("t_s\n0.000000\n0.004167\n", File(dir, "$id/frames.csv").readText().take(22))
        assertEquals("true", json("series_list")["series"]!!.jsonArray.single().jsonObject["video"]!!.jsonPrimitive.content)

        // what is chosen, and what a camera does not have
        call("clip_record", """{"fps": 30, "seconds": 0.5, "focus_m": 0.1}""")
        assertEquals(VideoMode(1920, 1080, 30), src.asked)
        call("clip_record", """{"camera": "front", "seconds": 0.5}""")
        assertEquals(VideoMode(640, 480, 30), src.asked)
        // whose lens filmed it, where a camera is a telephoto one: in the answer and kept with the clip
        assertEquals(null, json("series_info")["lens"])
        src.lens = Json.parseToJsonElement("""{"lens": "back", "lens_by": "zoom", "zoom": 5.1, "lens_note": "the lens found no focus"}""").jsonObject
        val far = json("clip_record", """{"seconds": 0.5}""")
        for (m in listOf(far, json("series_info"))) assertEquals(src.lens, JsonObject(m.filterKeys { it in src.lens!! }))
        src.lens = null
        assertTrue("30 fps or less" in assertFailsWith<ActionException> { call("clip_record", """{"focus_m": 0.1}""") }.message!!)
        assertFailsWith<ActionException> { call("clip_record", """{"camera": "front", "fps": 240}""") }
        assertFailsWith<ActionException> { call("clip_record", """{"fps": 240, "height": 1080}""") }
        assertFailsWith<ActionException> { call("clip_record", """{"camera": "back2"}""") }
        // one that fails, or is cut off, leaves nothing behind
        val before = st.ids()
        src.broken = true
        assertTrue("refused" in assertFailsWith<ActionException> { call("clip_record") }.message!!)
        assertEquals(before, st.ids())
        src.broken = false; src.hang = true
        val filming = async(kotlinx.coroutines.Dispatchers.Default) { runCatching { call("clip_record", """{"light": true}""") } }
        while (st.ids().size == before.size) delay(5)
        assertEquals(before.last(), json("series_info").s("series")) // the one being filmed is not there yet
        delay(50)
        cam.handle("emergency_stop", JsonNull)
        assertTrue("emergency stop" in filming.await().exceptionOrNull()!!.message!!)
        assertEquals(before, st.ids())
        // without the light it ends by itself, and says what ended it
        src.hang = false; src.starting = true
        val begun = async(kotlinx.coroutines.Dispatchers.Default) { runCatching { call("clip_record") } }
        src.waits.await()
        cam.handle("emergency_stop", JsonNull)
        assertEquals("the camera was stopped by an emergency stop", begun.await().exceptionOrNull()!!.message)
        assertEquals(before, st.ids())
        // a picture series has no crop when it is read; a camera that does not film offers no clips
        val p = Phone(SessionStore(File(dir, "other"), what = "series"))
        assertTrue("clip_record" !in p.s.manifest().toString() && "crop" !in p.s.actionSpecs().getValue("series_sheet").inputSchema.toString())
        p.close(); d.close(); cam.close()
    }
}

private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
