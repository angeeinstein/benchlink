package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CameraLabTest {
    private fun o(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun refused(s: String) = assertFailsWith<ActionException> { CameraPlan.parse(o(s), "7") }.message!!

    @Test fun limitsAreChangedOneByOne() {
        val t = CameraTuning().with(o("""{"blur_below": 0.3, "direct": "always", "near": false, "from_near": false, "keys": {"android.control.afMode": 1}}"""))
        assertEquals(CameraTuning(blurBelow = 0.3, direct = "always", near = false, fromNear = false, keys = o("""{"android.control.afMode": 1}""")), t)
        assertEquals(t, CameraTuning().with(t.json()))
        for (bad in listOf("""{"blur": 1}""", """{"blur_below": 2}""", """{"search_ms": "3000"}""", """{"direct": "yes"}""", """{"from_near": 1}""", """{"keys": 1}""")) assertFailsWith<ActionException>(bad) { t.with(o(bad)) }
    }

    @Test fun aPlanIsReadAndChecked() {
        val p = CameraPlan.parse(o("""{"camera": "back_5x", "zoom": 5.1, "steps": [{"set": {"android.control.afMode": 1}, "for_ms": 300},
            {"once": {"android.control.afTrigger": 1}, "for_ms": 3000, "until": {"key": "android.control.afState", "in": [4, 5], "lens": true}, "picture": true}]}"""), "7")
        assertEquals(listOf("7"), p.lenses)
        assertEquals(listOf(300L, 3000L), p.steps.map { it.forMs })
        assertEquals(listOf("4", "5"), p.steps[1].until!!.values)
        assertTrue(p.steps[1].until!!.lens && p.steps[1].picture && !p.usesLensSettings)
        assertEquals(listOf("", "7", "6"), CameraPlan.parse(o("""{"lenses": ["none", "own", "6"], "steps": []}"""), "7").lenses)
        assertEquals(listOf(""), CameraPlan.parse(o("""{"facts": true}"""), null).lenses)
        assertTrue("no 'stesp'" in refused("""{"stesp": []}"""))
        assertTrue("steps" in refused("{}"))
        assertTrue("step 1: no 'wait'" in refused("""{"steps": [{"wait": 1}]}"""))
        assertTrue("until needs" in refused("""{"steps": [{"until": {"key": "a"}}]}"""))
        assertTrue("120 s" in refused("""{"steps": [{"for_ms": 60000}, {"for_ms": 60000}, {"for_ms": 1}]}"""))
        assertTrue("pictures" in refused("""{"lenses": ["5", "6", "7"], "steps": [{"picture": true}, {"picture": true}, {"picture": true}, {"picture": true}]}"""))
    }

    private class Source : CameraSource {
        override val backend = "sim"
        override val features = setOf("lab")
        var clock = 0L
        val kept = TuningFor { clock }
        val limits get() = kept.now
        var asked: CameraPlan? = null
        override fun cameras() = listOf(
            CameraInfo("0", "back"),
            CameraInfo("0", "back_5x", kotlinx.serialization.json.buildJsonObject { put("lens_id", kotlinx.serialization.json.JsonPrimitive("7")) }, zoom = 5.1),
        )
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int) = SimCameraSource().take(camera, 64, 48, quality, 0.0, rotation)
        val runs = kotlinx.coroutines.CompletableDeferred<Unit>()
        override suspend fun lab(camera: CameraInfo, rotation: Int, plan: CameraPlan): LabResult {
            asked = plan
            runs.complete(Unit)
            kotlinx.coroutines.delay(plan.steps.sumOf { it.forMs })
            return LabResult(plan.steps.filter { it.picture }.map { take(camera, 64, 48, 80, 0.0, 0) }, o("""{"timeline": []}"""))
        }
        override fun tune(new: CameraTuning?): TuningFor { new?.let(kept::set); return kept }
        private fun o(s: String) = Json.parseToJsonElement(s).jsonObject
    }

    @Test fun theDriverOffersBoth() = kotlinx.coroutines.runBlocking<Unit> {
        val src = Source()
        val d = CameraDriver("cam", DeviceConfig("cam", "k", "camera", JsonObject(emptyMap())), src)
        val specs = d.actionSpecs()
        assertEquals("explicit", specs.getValue("camera_test").access)
        for (n in listOf("camera_test", "camera_tuning")) assertEquals("true", specs.getValue(n).manifestEntry()["advanced"].toString())
        assertEquals(null, specs.getValue("capture").manifestEntry()["advanced"])
        val got = d.handle("camera_test", o("""{"camera": "back_5x", "steps": [{"for_ms": 1, "picture": true}]}"""))
        assertEquals(listOf("image", "json"), got.map { it.str("type") })
        assertEquals(listOf("7"), src.asked!!.lenses)
        // no light here: refused before the camera starts
        src.asked = null
        assertTrue("no light" in assertFailsWith<ActionException> { d.handle("camera_test", o("""{"camera": "back_5x", "light": true, "steps": [{}]}""")) }.message!!)
        assertEquals(null, src.asked)
        d.handle("camera_tuning", o("""{"set": {"search_ms": 0}}"""))
        assertEquals(CameraTuning(searchMs = 0), src.limits)
        // asking does not prolong them, and they end by themselves
        src.clock = TuningFor.KEEP_MS - 60_000
        assertEquals("1", (d.handle("camera_tuning", o("{}")).first()["data"]!!.jsonObject)["normal_again_in_min"].toString())
        d.handle("camera_tuning", o("""{"set": {}, "reset": false}"""))
        assertEquals(CameraTuning(searchMs = 0), src.limits)
        src.clock = TuningFor.KEEP_MS
        assertEquals(CameraTuning(), src.limits)
        d.handle("camera_tuning", o("""{"set": {"near": false}}"""))
        assertEquals(CameraTuning(near = false), src.limits)
        d.handle("camera_tuning", o("""{"reset": true}"""))
        assertEquals(CameraTuning(), src.limits)
    }

    @Test fun aStopEndsATestAlsoWithoutLight() = kotlinx.coroutines.runBlocking<Unit> {
        val src = Source()
        val d = CameraDriver("cam", DeviceConfig("cam", "k", "camera", JsonObject(emptyMap())), src)
        val t0 = System.nanoTime()
        val test = async { runCatching { d.handle("camera_test", o("""{"steps": [{"for_ms": 60000}]}""")) } }
        src.runs.await()
        d.handle("emergency_stop", o("{}"))
        assertTrue("stopped" in test.await().exceptionOrNull()!!.message!!)
        assertTrue(System.nanoTime() - t0 < 20_000_000_000L)
    }

    @Test fun noSettingSwitchesTheFlash() = kotlinx.coroutines.runBlocking<Unit> {
        fun ok(name: String, v: Int, maker: Boolean = false) = runCatching { CameraSettings.check(name, kotlinx.serialization.json.JsonPrimitive(v), maker) }.isSuccess
        assertTrue(ok("android.control.afMode", 1) && ok("android.control.aeMode", 0) && ok("android.control.mode", 1) && ok("com.maker.focus", 1, maker = true))
        for ((k, v) in listOf("android.flash.mode" to 2, "android.flash.strengthLevel" to 1, "android.control.aeMode" to 3, "android.control.mode" to 2, "android.control.sceneMode" to 5, "com.maker.TorchLevel" to 1)) {
            assertTrue(!ok(k, v) && !ok(k, v, maker = true), k)
        }
        assertTrue(!ok("com.maker.focus", 1))
        // both actions ask
        val src = Source()
        val d = CameraDriver("cam", DeviceConfig("cam", "k", "camera", JsonObject(emptyMap())), src)
        for (where in listOf("set", "set_lens", "once")) assertFailsWith<ActionException>(where) { d.handle("camera_test", o("""{"steps": [{"$where": {"android.flash.mode": 2}}]}""")) }
        assertFailsWith<ActionException> { d.handle("camera_tuning", o("""{"set": {"keys": {"android.flash.mode": 2}}}""")) }
        assertFailsWith<ActionException> { d.handle("camera_tuning", o("""{"set": 3}""")) }
        assertEquals(null to CameraTuning(), src.asked to src.limits)
    }
}
