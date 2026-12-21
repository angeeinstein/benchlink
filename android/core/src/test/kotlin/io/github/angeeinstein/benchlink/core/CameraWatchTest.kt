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
        assertEquals("shot 1280x720 Shot(crop=Crop(x=0.25, y=0.4, w=0.5, h=0.2), focusM=0.15, exposureEv=-1.0)", phone.calls.last())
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
}
