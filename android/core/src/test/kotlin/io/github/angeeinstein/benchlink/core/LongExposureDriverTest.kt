package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** long_exposure: asked back before a long one, in the background, looked at meanwhile, stopped early. */
class LongExposureDriverTest {
    private val dir = File.createTempFile("long", "").let { it.delete(); it.mkdirs(); it }
    @AfterTest fun cleanUp() { dir.deleteRecursively() }

    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    /** A camera that says it exposes for at most 100 ms; each frame of a long exposure takes 50 ms here. */
    private class Night(private val fails: Boolean = false, private val end: String = "complete") : CameraSource by SimCameraSource() {
        @Volatile var shot: Shot? = null
        val stills = ArrayList<Shot>()
        override val features = setOf("sheet", "crop", "focus", "long")
        override fun cameras() = listOf(CameraInfo("", "main", manual = CameraManual(0.1..100.0, 50..3200, tryMs = 30_000.0)))
        private fun jpeg(n: Int) = SimCameraSource.testPicture(64, 48, n)
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray { stills += Shot(); return jpeg(0) }
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean, shot: Shot): ByteArray { stills += shot; return jpeg(0) }
        override suspend fun longExposure(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, ask: LongAsk, shouldStop: () -> Boolean, note: (String) -> Unit, picture: (LongPicture) -> Unit) {
            this.shot = shot
            if (fails) throw java.io.IOException("the camera is in use by another app")
            var n = 0
            note("lost for a while")
            while (n * 50 < ask.totalS * 1000 && !shouldStop()) { delay(50); n++; if (n % 5 == 0) picture(LongPicture(jpeg(n), n, n * 0.05, 50.0, 800, n * 0.05)) }
            picture(LongPicture(jpeg(n), n, n * 0.05, 50.0, 800, n * 0.05, end))
            delay(300) // it takes a while to close
        }
    }

    private inner class Sky(val src: Night = Night()) {
        val cam = CameraDriver("p", DeviceConfig("p", "k", "camera", buildJsonObject {}), src)
        val s = SeriesDriver("p", DeviceConfig("p", "k", "series", buildJsonObject {}), SessionStore(dir, what = "series"), cam)
        suspend fun json(a: String, args: String = "{}") = s.handle(a, Json.parseToJsonElement(args)).first { it.s("type") == "json" }["data"]!!.jsonObject
        suspend fun ended() { while (s.running() != null) delay(20); delay(400) }
        suspend fun close() { s.close(); cam.close() }
    }

    @Test fun `collects light in the background`() = runBlocking<Unit> {
        val p = Sky()
        val got = p.json("long_exposure", """{"seconds": 1, "exposure_ms": 20000, "iso": 800, "focus_m": 100, "name": "stars"}""")
        assertTrue(got.s("until").isNotEmpty() && got.s("started").startsWith("20"), "$got")
        assertTrue(p.src.stills.single().let { !it.byHand && it.focusM == 100.0 }, "the first one is an ordinary picture")
        // nobody else gets the camera meanwhile, and is told why at once
        val why = assertFailsWith<ActionException> { p.cam.handle("capture", JsonNull) }.message!!
        assertTrue("long exposure until" in why && "series_stop" in why, why)
        assertFailsWith<ActionException> { p.json("long_exposure", """{"seconds": 1}""") }
        delay(500)
        assertTrue(p.json("series_picture")["n"]!!.jsonPrimitive.int >= 2, "how it looks so far")
        p.ended()
        assertEquals(20_000.0, p.src.shot!!.exposureMs)
        val info = p.json("series_info")
        assertEquals(listOf("done", "complete", "stars"), listOf(info.s("state"), info.s("ended_by"), info.s("name")))
        val long = info["long"]!!.jsonObject
        assertEquals(listOf("sum", "20", "800"), listOf(long.s("combine"), long.s("frames"), long.s("frame_iso")))
        assertTrue("lost for a while" in info["problems"].toString())
        assertEquals("sum", p.json("series_list")["series"]!!.jsonArray[0].jsonObject["long"]!!.jsonObject.s("combine"))
        p.cam.handle("capture", JsonNull)
        p.close()
    }

    @Test fun `asks back before it takes long, and keeps what it has when stopped`() = runBlocking<Unit> {
        val p = Sky()
        val no = p.json("long_exposure", """{"seconds": 4800}""")
        assertEquals(listOf("false", "1 h 20 min"), listOf(no.s("started"), no.s("would_take")))
        assertTrue(Regex("\\d\\d:\\d\\d").matches(no.s("until")) && "confirm_seconds: 4800" in no.s("note"), "$no")
        assertEquals("false", p.json("long_exposure", """{"seconds": 4800, "confirm_seconds": 480}""").s("started"))
        assertTrue(p.src.stills.isEmpty() && p.s.running() == null)
        assertTrue("until" in p.json("long_exposure", """{"seconds": 4800, "confirm_seconds": 4800, "combine": "brightest"}"""))
        delay(400)
        val done = p.json("series_stop")
        assertEquals("stopped", done.s("ended_by"))
        val frames = done["long"]!!.jsonObject["frames"]!!.jsonPrimitive.int
        assertTrue(frames in 3..20, "$done")
        assertContentEquals(SimCameraSource.testPicture(64, 48, frames), Base64.getDecoder().decode(p.s.handle("series_picture", JsonNull)[0].s("data")), "with all frames up to then")
        p.close()
    }

    @Test fun `the next one waits until the camera has closed`() = runBlocking<Unit> {
        val p = Sky()
        p.json("long_exposure", """{"seconds": 1}""")
        while (p.s.running() != null) delay(5)
        // its last picture is there, but the camera takes 300 ms more
        assertEquals("image", p.cam.handle("capture", JsonNull)[0].s("type"))
        assertTrue("until" in p.json("long_exposure", """{"seconds": 1}"""), "and so does another one")
        p.ended()
        assertEquals("complete", p.json("series_info").s("ended_by"))
        p.close()
    }

    @Test fun `one that ends early does not count as complete`() = runBlocking<Unit> {
        val p = Sky(Night(end = "error: the camera gives no more frames"))
        p.json("long_exposure", """{"seconds": 1}""")
        p.ended()
        val info = p.json("series_info")
        assertEquals("error: the camera gives no more frames", info.s("ended_by"))
        assertEquals("20", info["long"]!!.jsonObject.s("frames"), "with what it has")
        p.close()
    }

    @Test fun `one that fails says so, and a picture may be exposed longer than the camera states`() = runBlocking<Unit> {
        val p = Sky(Night(fails = true))
        p.json("long_exposure", """{"seconds": 5}""")
        p.ended()
        assertTrue("in use by another app" in p.json("series_info").s("ended_by"))
        assertEquals(30_000.0, p.cam.actionSpecs().getValue("capture").inputSchema["properties"]!!.jsonObject["exposure_ms"]!!.jsonObject.s("maximum").toDouble())
        p.cam.handle("capture", Json.parseToJsonElement("""{"exposure_ms": 15000}"""))
        val last = p.src.stills.last()
        val can = p.src.cameras()[0].manual
        assertEquals(15_000.0, last.exposureMs)
        assertEquals(15_000.0, ByHand.of(last.copy(iso = 3200), can, null, null)!!.ms)
        assertEquals(100.0, ByHand.of(Shot(iso = 50), can, 100.0, 3200.0)!!.ms, "the ISO alone does not make it longer")
        assertFailsWith<ActionException> { p.cam.handle("capture", Json.parseToJsonElement("""{"exposure_ms": 40000}""")) }
        p.close()
    }
}
