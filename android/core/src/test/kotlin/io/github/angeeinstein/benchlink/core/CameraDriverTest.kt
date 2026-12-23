package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The camera driver (camera/1) with a stand-in for the phone's cameras, and against the PC agent's. */
class CameraDriverTest {
    /** A phone with a back, a front and a second back camera; remembers what was asked for. */
    private class FakePhone(var chosen: String? = null, var rot: Int? = null, val fail: Exception? = null) : CameraSource {
        override val backend = "android"
        override val model = "Test phone"
        val calls = mutableListOf<String>()
        override val chosenCamera get() = chosen
        override val chosenRotation get() = rot
        override fun cameras() = listOf(
            CameraInfo("0", "back", buildJsonObject { put("facing", "back") }),
            CameraInfo("1", "front", buildJsonObject { put("facing", "front") }),
            CameraInfo("2", "back2", buildJsonObject { put("facing", "back") }),
        )
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray {
            calls += "${camera.id} ${maxW}x$maxH q$quality r$rotation"
            fail?.let { throw it }
            return jpeg(minOf(maxW, 640), minOf(maxH, 480))
        }
    }

    /** A phone whose back camera has a light (flash LED). */
    private class LitPhone(val tele: Boolean = false) : CameraSource {
        override val backend = "android"
        val calls = mutableListOf<String>()
        override fun cameras() = listOfNotNull(CameraInfo("0", "back"), CameraInfo("1", "front"), if (tele) CameraInfo("0", "back_5x", zoom = 5.1) else null)
        override fun hasLight(camera: CameraInfo) = camera.id == "0"
        val on = mutableMapOf<String, Boolean>() // the phone's torch state: outlives a driver, as PhoneCamera's
        override suspend fun setLight(camera: CameraInfo, on: Boolean) { calls += "light ${camera.id} $on"; this.on[camera.id] = on }
        override fun isLightOn(camera: CameraInfo) = on[camera.id] == true
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray {
            calls += "take ${camera.id}"
            return jpeg(64, 48)
        }
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int, light: Boolean): ByteArray {
            calls += "take ${camera.id} light=$light"
            return jpeg(64, 48)
        }
    }

    @AfterTest fun tearDown() { Drivers.cameraSource = null }

    @Test fun theLightSwitchedOffInTheAppIsNotOffered() {
        val d = CameraDriver("cam", cfg(buildJsonObject { put("light", false) }), LitPhone())
        val names = d.manifest()["actions"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("set_light" !in names && "capture" in names, names.toString())
    }

    /** A telephoto lens is a camera of its own by name, but the phone's one light belongs to both. */
    @Test fun aTelephotoLensSharesTheLightOfItsCamera() = runBlocking<Unit> {
        val phone = LitPhone(tele = true)
        val d = CameraDriver("cam", cfg(), phone)
        val spec = d.manifest()["actions"]!!.jsonArray.first { it.jsonObject["name"]!!.jsonPrimitive.content == "capture" }.jsonObject
        val cam = spec["input_schema"]!!.jsonObject["properties"]!!.jsonObject["camera"]!!.jsonObject
        assertEquals(listOf("back", "front", "back_5x"), cam["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("back_5x: telephoto" in cam["description"]!!.jsonPrimitive.content)
        d.handle("set_light", buildJsonObject { put("on", true); put("camera", "back") })
        d.handle("set_light", buildJsonObject { put("on", false); put("camera", "back_5x") })
        phone.calls.clear()
        d.handle("emergency_stop", JsonObject(emptyMap()))
        assertEquals(emptyList(), phone.calls.toList(), "the light is off already")
        d.handle("set_light", buildJsonObject { put("on", true); put("camera", "back_5x") })
        phone.calls.clear()
        d.handle("emergency_stop", JsonObject(emptyMap()))
        assertEquals(listOf("light 0 false"), phone.calls.toList(), "one light, switched off once")
    }

    @Test fun aCameraWithALightOffersItAndSwitchesItOffOnEmergencyStop() = runBlocking<Unit> {
        val phone = LitPhone()
        val d = CameraDriver("cam", cfg(buildJsonObject { put("warmup_s", 0) }), phone)
        val actions = d.manifest()["actions"]!!.jsonArray.map { it.jsonObject }
        val light = actions.single { it["name"]!!.jsonPrimitive.content == "set_light" }
        assertEquals(listOf("back"), light["input_schema"]!!.jsonObject["properties"]!!.jsonObject["camera"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(light["mutating"]!!.jsonPrimitive.content == "true")
        val cap = actions.single { it["name"]!!.jsonPrimitive.content == "capture" }
        assertTrue("light" in cap["input_schema"]!!.jsonObject["properties"]!!.jsonObject)
        val info = d.handle("get_info", args("{}"))[0]["data"]!!.jsonObject
        assertEquals("true", info["light"]!!.jsonPrimitive.content)

        d.handle("capture", args("""{"light": true}"""))
        assertFailsWith<ActionException> { d.handle("capture", args("""{"camera": "front", "light": true}""")) }
        d.handle("capture", args("""{"camera": "front"}"""))
        d.handle("set_light", args("""{"on": true}"""))
        assertEquals("light switched off", d.handle("emergency_stop", args("{}"))[0]["text"]!!.jsonPrimitive.content)
        assertEquals("the light is off", d.handle("emergency_stop", args("{}"))[0]["text"]!!.jsonPrimitive.content)
        assertEquals(listOf("take 0 light=true", "take 1", "light 0 true", "light 0 false"), phone.calls)
    }

    @Test fun aLightLeftOnByAnEarlierDriverIsSwitchedOff() = runBlocking<Unit> {
        // the agent restarts in the same app: a new driver, the torch still on
        val phone = LitPhone()
        CameraDriver("cam", cfg(), phone).handle("set_light", args("""{"on": true}"""))
        val d2 = CameraDriver("cam", cfg(), phone)
        assertEquals("light switched off", d2.handle("emergency_stop", args("{}"))[0]["text"]!!.jsonPrimitive.content)
        assertEquals(false, phone.on["0"])
        // and a driver that stops switches its light off
        d2.handle("set_light", args("""{"on": true}"""))
        d2.close()
        assertEquals(false, phone.on["0"])
    }

    @Test fun emergencyStopEndsAPictureWithLightAtOnce() = runBlocking<Unit> {
        // a slow picture (20 s) with the torch on: the stop must not wait for it
        val phone = object : CameraSource {
            override val backend = "android"
            var torch = false
            override fun cameras() = listOf(CameraInfo("0", "back"))
            override fun hasLight(camera: CameraInfo) = true
            override fun isLightOn(camera: CameraInfo) = torch
            override suspend fun setLight(camera: CameraInfo, on: Boolean) { torch = on }
            override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int): ByteArray {
                try { delay(20_000) } finally { if (torch) torch = true } // as PhoneCamera: the torch back on afterwards
                return jpeg(64, 48)
            }
        }
        val d = CameraDriver("cam", cfg(), phone)
        d.handle("set_light", args("""{"on": true}"""))
        val shot = async { runCatching { d.handle("capture", args("{}")) } }
        delay(200)
        val t0 = System.nanoTime()
        assertEquals("light switched off", d.handle("emergency_stop", args("{}"))[0]["text"]!!.jsonPrimitive.content)
        assertTrue((System.nanoTime() - t0) / 1e9 < 3, "the stop waited for the picture")
        assertEquals(false, phone.torch)
        val e = shot.await().exceptionOrNull()
        assertTrue(e is ActionException && "emergency stop" in e.message!!, e.toString())
    }

    @Test fun emergencyStopEndsAPictureWithLightStillInItsDelay() = runBlocking<Unit> {
        val phone = LitPhone()
        val d = CameraDriver("cam", cfg(buildJsonObject { put("warmup_s", 0) }), phone)
        val shot = async { runCatching { d.handle("capture", args("""{"light": true, "delay_s": 2}""")) } }
        delay(200)
        assertEquals("the picture with light was stopped; the light is off", d.handle("emergency_stop", args("{}"))[0]["text"]!!.jsonPrimitive.content)
        val e = shot.await().exceptionOrNull()
        assertTrue(e is ActionException && "emergency stop" in e.message!!, e.toString())
        assertTrue(phone.calls.none { it.startsWith("take") }, "no picture with light after the stop: ${phone.calls}")
    }

    @Test fun aCameraWithoutALightHasNoLightAction() {
        val names = CameraDriver("cam", cfg(), FakePhone()).manifest()["actions"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("set_light" !in names, names.toString())
    }

    private fun cfg(options: JsonObject = JsonObject(emptyMap())) =
        DeviceConfig("cam", "k", "camera", buildJsonObject { put("options", options) })

    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun manifestFollowsCamera1AndListsThePhonesCameras() {
        val d = CameraDriver("cam", cfg(), FakePhone())
        val m = d.manifest()
        assertEquals(listOf("camera/1"), m["traits"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Test phone", m["model"]!!.jsonPrimitive.content)
        val cap = m["actions"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "capture" }
        assertEquals(listOf("explicit", "normal"), listOf(cap["access"]!!.jsonPrimitive.content, cap["access_min"]!!.jsonPrimitive.content))
        val cams = cap["input_schema"]!!.jsonObject["properties"]!!.jsonObject["camera"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("back", "front", "back2"), cams)
    }

    @Test fun takesThePictureWithTheRightCameraAndSize() = runBlocking<Unit> {
        val phone = FakePhone()
        val d = CameraDriver("cam", cfg(buildJsonObject { put("width", 800); put("height", 600); put("quality", 70); put("warmup_s", 0) }), phone)
        val out = d.handle("capture", args("{}"))
        assertEquals("image/jpeg", out[0]["mime_type"]!!.jsonPrimitive.content)
        val meta = out[1]["data"]!!.jsonObject
        assertEquals(listOf(640, 480), listOf(meta["width"]!!.jsonPrimitive.int, meta["height"]!!.jsonPrimitive.int))
        assertEquals("back", meta["camera"]!!.jsonPrimitive.content)
        d.handle("capture", args("""{"camera":"front","width":320,"height":240,"quality":50}"""))
        assertEquals(listOf("0 800x600 q70 r0", "1 320x240 q50 r0"), phone.calls)
        assertFailsWith<ActionException> { d.handle("capture", args("""{"camera":"side"}""")) }
    }

    @Test fun onlyOneSideKeepsTheDefaultAspectRatio() = runBlocking<Unit> {
        val phone = FakePhone()
        val d = CameraDriver("cam", cfg(buildJsonObject { put("warmup_s", 0) }), phone) // default 1280 x 720
        d.handle("capture", args("""{"width": 960}"""))
        d.handle("capture", args("""{"height": 360}"""))
        assertEquals(listOf("0 960x540 q80 r0", "0 640x360 q80 r0"), phone.calls)
    }

    @Test fun theCameraChosenInTheAppWinsOverTheConfiguration() = runBlocking<Unit> {
        val phone = FakePhone(chosen = "back2", rot = 270)
        val d = CameraDriver("cam", cfg(buildJsonObject { put("device", "front"); put("warmup_s", 0) }), phone)
        assertEquals("back2", d.defaultCamera())
        d.handle("capture", args("{}"))
        assertEquals("2 1280x720 q80 r270", phone.calls.single())
        phone.chosen = null
        assertEquals("front", d.defaultCamera()) // the configuration's device, by name
        assertEquals("front", CameraDriver("cam", cfg(buildJsonObject { put("device", "1") }), FakePhone()).defaultCamera()) // or Android's id
        // configured names of their own: the app's choice (the phone's name) still finds its camera
        val named = CameraDriver("cam", cfg(buildJsonObject {
            putJsonObject("cameras") { put("desk", "back"); put("door", "front") }; put("warmup_s", 0)
        }), FakePhone(chosen = "front"))
        assertEquals("door", named.defaultCamera())
        val info = d.handle("get_info", null)[0]["data"]!!.jsonObject
        assertEquals("android", info["backend"]!!.jsonPrimitive.content)
        assertEquals(3, info["cameras"]!!.jsonArray.size)
    }

    @Test fun cameraErrorsAreReportedNotThrown() = runBlocking<Unit> {
        val d = CameraDriver("cam", cfg(), FakePhone(fail = SecurityException("no permission to use the camera")))
        val e = assertFailsWith<ActionException> { d.handle("capture", args("{}")) }
        assertTrue("no permission" in e.message!!, e.message)
        assertFailsWith<ConfigException> { CameraDriver("cam", cfg(buildJsonObject { put("rotation", 45) }), FakePhone()) }
        assertFailsWith<ConfigException> { Drivers.create(cfg()) } // no camera in a plain JVM
        Drivers.cameraSource = { FakePhone() }
        assertEquals("Test phone", Drivers.create(cfg()).manifest()["model"]!!.jsonPrimitive.content)
    }

    @Test fun theSimulatedCameraGivesATestPicture() = runBlocking<Unit> {
        val d = Drivers.create(cfg(buildJsonObject { put("backend", "sim") }))
        val out = d.handle("capture", args("""{"width":100,"height":60}"""))
        assertEquals("image/png", out[0]["mime_type"]!!.jsonPrimitive.content)
        val meta = out[1]["data"]!!.jsonObject
        assertEquals(listOf(100, 60), listOf(meta["width"]!!.jsonPrimitive.int, meta["height"]!!.jsonPrimitive.int))
    }

    @Test fun readsTheSizeOfPngAndJpeg() {
        assertEquals(33 to 17, CameraDriver.imageSize(SimCameraSource.testPicture(33, 17, 1)))
        assertEquals(1280 to 720, CameraDriver.imageSize(jpeg(1280, 720)))
        assertEquals(null, CameraDriver.imageSize(byteArrayOf(1, 2, 3)))
    }

    /** Manifest and get_info of the simulated camera, against the PC agent's camera driver (needs Python; CI has it). */
    @Test fun sameAsThePcAgent() = runBlocking<Unit> {
        val repo = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "agent/benchlink_agent").isDirectory }
        for (opts in listOf(
            buildJsonObject { put("backend", "sim") },
            buildJsonObject { put("backend", "sim"); putJsonObject("cameras") { put("desk", "x"); put("door", "y") }; put("quality", 60) },
        )) {
            val script = "import asyncio,json,sys; from benchlink_agent.drivers import create_driver\n" +
                "d=create_driver('camera','cam',{'options':json.loads(sys.argv[1])})\n" +
                "print(json.dumps({'manifest':d.manifest(),'info':asyncio.run(d.handle('get_info',{}))[0]['data']}))"
            val p = try {
                ProcessBuilder("python3", "-c", script, opts.toString()).also { it.environment()["PYTHONPATH"] = File(repo, "agent").path }.start()
            } catch (_: Exception) {
                null
            }
            val out = p?.inputStream?.bufferedReader()?.readText()
            assumeTrue(p != null && p.waitFor() == 0 && !out.isNullOrBlank(), "Python with the benchlink agent is not available")
            val py = Json.parseToJsonElement(out!!).jsonObject
            val d = Drivers.create(DeviceConfig("cam", "k", "camera", buildJsonObject { put("options", opts) }))
            assertEquals(norm(py["manifest"]!!), norm(d.manifest()), "manifest for $opts")
            assertEquals(norm(py["info"]!!), norm(d.handle("get_info", null)[0]["data"]!!), "get_info for $opts")
        }
    }

    private fun norm(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { norm(it.value) })
        is JsonArray -> JsonArray(e.map { norm(it) })
        is JsonPrimitive -> if (!e.isString && e.content.toDoubleOrNull() != null) JsonPrimitive(e.content.toDouble()) else e
    }

    companion object {
        /** The smallest JPEG header that names a size (SOI, SOF0). */
        fun jpeg(w: Int, h: Int) = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xC0.toByte(), 0, 17, 8,
            (h shr 8).toByte(), h.toByte(), (w shr 8).toByte(), w.toByte(), 3, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        )
    }
}
