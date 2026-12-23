package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Watching a display: the crop in the sensor's frame, noticing a change, and the camera's actions for it. */
class CameraWatchTest {
    private fun near(a: Crop, b: Crop) = listOf(a.x - b.x, a.y - b.y, a.w - b.w, a.h - b.h).all { kotlin.math.abs(it) < 1e-9 }

    @Test fun aCropOfThePictureAsShownIsFoundOnTheSensor() {
        val c = Crop(0.1, 0.2, 0.3, 0.4) // left part, a bit down, of the upright picture
        assertTrue(near(c, c.toSensor(0)))
        // turned 90° clockwise to be upright (a phone held upright, sensor at 90°): the sensor's x is the picture's y
        assertTrue(near(Crop(0.2, 0.6, 0.4, 0.3), c.toSensor(90)), c.toSensor(90).toString())
        assertTrue(near(Crop(0.6, 0.4, 0.3, 0.4), c.toSensor(180)), c.toSensor(180).toString())
        assertTrue(near(Crop(0.4, 0.1, 0.4, 0.3), c.toSensor(270)), c.toSensor(270).toString())
        assertFailsWith<IllegalArgumentException> { Crop(0.8, 0.0, 0.3, 0.5) }
        assertFailsWith<ActionException> { Crop.parse(buildJsonObject { put("x", 0.1) }) }
        assertNull(Crop.parse(null))
    }

    @Test fun aChangeOfADigitIsNoticedButNotNoise() {
        val d = ChangeDetector(level = 0.12, percent = 2.0, settle = 3)
        val still = FloatArray(32 * 24) { 0.5f }
        repeat(3) { assertNull(d.feed(still)) }
        assertTrue(d.ready)
        // sensor noise: every cell a little brighter or darker
        assertNull(d.feed(FloatArray(still.size) { if (it % 2 == 0) 0.55f else 0.45f }))
        // a few cells (one digit segment): 20 of 768 cells darker
        val digit = still.copyOf().also { g -> for (i in 0 until 20) g[100 + i] = 0.1f }
        val share = assertNotNull(d.feed(digit))
        assertEquals(100.0 * 20 / 768, share, 1e-9)
    }

    /** A phone camera that can crop and watch: the grids it hands out change after [changeAfter] frames. */
    private class WatchingPhone(val changeAfter: Int = 8, val frameMs: Long = 0) : CameraSource {
        override val backend = "android"
        override val features = setOf("crop", "focus", "exposure", "series", "watch")
        val calls = mutableListOf<String>()
        override fun cameras() = listOf(CameraInfo("0", "back"))
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int) =
            CameraDriverTest.jpeg(minOf(maxW, 640), minOf(maxH, 480)).also { calls += "take ${maxW}x$maxH" }
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean, shot: Shot) =
            CameraDriverTest.jpeg(320, 160).also { calls += "shot ${maxW}x$maxH $shot" }
        override suspend fun watch(camera: CameraInfo, rotation: Int, shot: Shot, maxW: Int, maxH: Int, timeoutMs: Long, frame: (FloatArray) -> Boolean): Watched {
            calls += "watch $timeoutMs $shot"
            for (n in 0 until 40) {
                if (frameMs > 0) kotlinx.coroutines.delay(frameMs)
                val g = FloatArray(32 * 24) { 0.5f }
                if (n >= changeAfter) for (i in 0 until 50) g[i] = 0.9f
                if (frame(g)) return Watched(true, CameraDriverTest.jpeg(111, 77)) // the frame of the change
            }
            return Watched(false)
        }
    }

    private fun cfg() = DeviceConfig("cam", "k", "camera", buildJsonObject { put("options", buildJsonObject { put("warmup_s", 0) }) })
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun aPhonesCameraOffersCropFocusExposureSeriesAndWatching() = runBlocking<Unit> {
        val phone = WatchingPhone()
        val d = CameraDriver("cam", cfg(), phone)
        val actions = d.manifest()["actions"]!!.jsonArray.map { it.jsonObject }
        val cap = actions.single { it["name"]!!.jsonPrimitive.content == "capture" }
        val props = cap["input_schema"]!!.jsonObject["properties"]!!.jsonObject
        assertTrue(listOf("crop", "focus_m", "exposure_ev", "count", "interval_s").all { it in props }, props.keys.toString())
        assertTrue(actions.any { it["name"]!!.jsonPrimitive.content == "wait_for_change" })

        // a cropped picture with a fixed focus and darker exposure
        d.handle("capture", args("""{"crop": {"x": 0.25, "y": 0.4, "w": 0.5, "h": 0.2}, "focus_m": 0.15, "exposure_ev": -1}"""))
        assertEquals("shot 1280x720 Shot(crop=Crop(x=0.25, y=0.4, w=0.5, h=0.2), focusM=0.15, exposureEv=-1.0, exposureMs=null, iso=null, whiteBalance=null)", phone.calls.last())
        assertFailsWith<ActionException> { d.handle("capture", args("""{"crop": {"x": 0.9, "y": 0, "w": 0.5, "h": 0.5}}""")) }

        // a series: three pictures, then when each was taken
        val series = d.handle("capture", args("""{"count": 3, "interval_s": 0}"""))
        assertEquals(3, series.count { it["type"]!!.jsonPrimitive.content == "image" })
        val meta = series.last()["data"]!!.jsonObject
        assertEquals(listOf(1, 2, 3), meta["pictures"]!!.jsonArray.map { it.jsonObject["n"]!!.jsonPrimitive.int })

        // watching: the change after the first frames, with a picture of that moment
        val w = d.handle("wait_for_change", args("""{"timeout_s": 30, "crop": {"x": 0, "y": 0, "w": 1, "h": 0.5}}"""))
        val r = w.last()["data"]!!.jsonObject
        assertTrue(r["changed"]!!.jsonPrimitive.boolean, r.toString())
        assertTrue(phone.calls.any { it.startsWith("watch 30000 Shot(crop=Crop(x=0.0") })
        assertEquals("image", w.first()["type"]!!.jsonPrimitive.content)
        // the picture is the frame that changed, not one taken later
        assertEquals(111, r["width"]!!.jsonPrimitive.int)

        // nothing changes: changed false and the picture of the end
        val calm = CameraDriver("cam", cfg(), WatchingPhone(changeAfter = 1000)).handle("wait_for_change", args("""{"timeout_s": 5}"""))
        assertEquals(false, calm.last()["data"]!!.jsonObject["changed"]!!.jsonPrimitive.boolean)
    }

    /** The back cameras by hand, each as far as it goes, the front one only with a fixed white balance. */
    private class HandPhone : CameraSource {
        override val backend = "android"
        override val features = setOf("crop", "focus", "exposure", "series")
        var shot: Shot? = null
        override fun cameras() = listOf(
            CameraInfo("0", "back", manual = CameraManual(0.01..100.0, 50..3200, listOf("daylight", "cloudy"))),
            CameraInfo("1", "front", manual = CameraManual(whiteBalance = listOf("daylight"))),
            CameraInfo("2", "back2", manual = CameraManual(0.1..30.0, 100..800)),
        )
        override val exposed get() = buildJsonObject { put("exposure_ms", 20.0); put("iso", 400) }
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int) = CameraDriverTest.jpeg(320, 160)
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean, shot: Shot): ByteArray {
            this.shot = shot
            return CameraDriverTest.jpeg(320, 160)
        }
    }

    @Test fun theCameraByHandAsFarAsEachCameraGoes() = runBlocking<Unit> {
        val phone = HandPhone()
        val d = CameraDriver("cam", cfg(), phone)
        val props = d.manifest()["actions"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "capture" }["input_schema"]!!.jsonObject["properties"]!!.jsonObject
        assertEquals(3200, props["iso"]!!.jsonObject["maximum"]!!.jsonPrimitive.int)
        assertTrue("only back, back2" in props["exposure_ms"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        assertEquals(listOf("daylight", "cloudy"), props["white_balance"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        val meta = d.handle("capture", args("""{"exposure_ms": 20, "iso": 400, "white_balance": "cloudy"}""")).last()["data"]!!.jsonObject
        assertEquals(Shot(exposureMs = 20.0, iso = 400, whiteBalance = "cloudy"), phone.shot)
        assertEquals(400, meta["iso"]!!.jsonPrimitive.int)
        // what a camera cannot do is said, not left out
        suspend fun refused(json: String) = assertFailsWith<ActionException> { d.handle("capture", args(json)) }.message!!
        assertTrue("cameras with it: back, back2" in refused("""{"camera": "front", "iso": 100}"""))
        assertTrue("0.1 to 30.0 ms" in refused("""{"camera": "back2", "exposure_ms": 50}"""))
        assertTrue("ISO 100 to 800" in refused("""{"camera": "back2", "iso": 50}"""))
        assertTrue("it has daylight" in refused("""{"camera": "front", "white_balance": "cloudy"}"""))
        // get_info says it per camera; a camera without any of it offers none
        val back = d.handle("get_info", args("{}")).last()["data"]!!.jsonObject["cameras"]!!.jsonArray[0].jsonObject
        assertEquals(listOf(50, 3200), back["iso"]!!.jsonArray.map { it.jsonPrimitive.int })
        val plain = CameraDriver("cam", cfg(), WatchingPhone()).manifest().toString()
        assertTrue("exposure_ms" !in plain && "white_balance" !in plain)
    }

    @Test fun onlyTheTimeOrTheIsoKeepsTheBrightness() {
        val can = CameraManual(0.01..100.0, 50..3200)
        // automatic: 10 ms at ISO 400
        assertEquals(ByHand(20.0, 200, 0.0), ByHand.of(Shot(exposureMs = 20.0), can, 10.0, 400.0))
        assertEquals(ByHand(40.0, 100, 0.0), ByHand.of(Shot(iso = 100), can, 10.0, 400.0))
        // as far as the camera goes: 1 ms would need ISO 4000, ISO 25 is not there
        val short = ByHand.of(Shot(exposureMs = 1.0), can, 10.0, 400.0)!!
        assertEquals(3200, short.iso)
        assertEquals(-0.32, short.offEv!!, 0.01)
        assertEquals(100.0, ByHand.of(Shot(iso = 50), can, 50.0, 400.0)!!.ms)
        // both given: as asked; nothing asked, or a camera that cannot: none
        assertEquals(100, ByHand.of(Shot(exposureMs = 5.0, iso = 100), can, null, null)!!.iso)
        assertNotNull(ByHand.of(Shot(exposureMs = 5.0), can, null, null))
        assertNull(ByHand.of(Shot(exposureEv = 1.0), can, 10.0, 400.0))
        assertNull(ByHand.of(Shot(iso = 100), CameraManual(), 10.0, 400.0))
    }

    @Test fun anEmergencyStopEndsASeriesBeforeItsNextPicture() = runBlocking<Unit> {
        val phone = WatchingPhone()
        val d = CameraDriver("cam", cfg(), phone)
        val series = async { runCatching { d.handle("capture", args("""{"count": 5, "interval_s": 0.5}""")) } }
        kotlinx.coroutines.delay(200)
        d.handle("emergency_stop", null)
        val r = series.await()
        assertTrue(r.isFailure && "emergency stop" in (r.exceptionOrNull()?.message ?: ""), r.toString())
        assertTrue(phone.calls.count { it.startsWith("take") } < 5)
    }

    @Test fun anEmergencyStopEndsWatching() = runBlocking<Unit> {
        val d = CameraDriver("cam", cfg(), WatchingPhone(changeAfter = 1000, frameMs = 20))
        val w = async { runCatching { d.handle("wait_for_change", args("""{"timeout_s": 30}""")) } }
        kotlinx.coroutines.delay(100)
        d.handle("emergency_stop", null)
        val r = w.await()
        assertTrue(r.isFailure && "emergency stop" in (r.exceptionOrNull()?.message ?: ""), r.toString())
    }

    @Test fun aCameraWithoutTheseHasNeither() {
        val d = CameraDriver("cam", cfg(), SimCameraSource())
        val actions = d.manifest()["actions"]!!.jsonArray.map { it.jsonObject }
        val props = actions.single { it["name"]!!.jsonPrimitive.content == "capture" }["input_schema"]!!.jsonObject["properties"]!!.jsonObject
        assertTrue("crop" !in props && "count" !in props)
        assertTrue(actions.none { it["name"]!!.jsonPrimitive.content == "wait_for_change" })
    }

    /** A camera that takes the picture otherwise than asked: said with what it did, and its brightness as it really came. */
    @Test fun aPictureNotExposedAsAskedIsSaid() {
        val h = ByHand(0.1, 50, -6.0)
        assertNull(h.warning(0.099, 50))
        assertNull(h.warning(null, null), "a camera that reports nothing")
        val w = h.warning(19.98, 19)!!
        assertTrue("19.98" in w || "20" in w, w)
        assertTrue("ISO 19" in w && "0.1 ms and ISO 50" in w, w)
        assertEquals(-6 + Math.log(19.98 * 19 / 5) / Math.log(2.0), h.offEv(19.98, 19)!!, 0.001)
        assertEquals(-6.0, h.offEv(null, null))
        assertNull(ByHand(0.1, 50, null).offEv(1.0, 50))
    }
}
