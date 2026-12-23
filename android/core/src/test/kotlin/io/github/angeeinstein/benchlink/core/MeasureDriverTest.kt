package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MeasureDriverTest {
    /** A simulated phone sharing everything: sensors, microphone (beeps of 1 kHz), camera (a mark passing 5 times a second). */
    private val phone: PhoneDriver = Drivers.create(DeviceConfig("phone", "k", "phone", Json.parseToJsonElement("""{
        "id": "phone", "key": "k", "driver": "phone",
        "options": {"backend": "sim", "features": ["camera", "sensors", "microphone"]}
    }""").jsonObject)) as PhoneDriver

    @AfterTest fun close() = runBlocking { phone.close() }

    private fun args(s: String) = Json.parseToJsonElement(s)
    private suspend fun call(name: String, a: String = "{}"): JsonObject = phone.handle(name, args(a))[0]["data"]!!.jsonObject
    private fun JsonObject.obj(vararg path: String): JsonObject = path.fold(this) { o, k -> o[k]!!.jsonObject }
    private fun JsonObject.d(k: String) = this[k]!!.jsonPrimitive.double

    @Test fun thePhoneOffersMeasurements() = runBlocking<Unit> {
        phone.start()
        val names = phone.manifest()["actions"]!!.jsonArray.map { it.jsonObject }
        val measure = names.single { it["name"]!!.jsonPrimitive.content == "measure" }
        assertEquals("measure", measure["category"]!!.jsonPrimitive.content)
        assertTrue(measure["mutating"]!!.jsonPrimitive.boolean)
        val info = call("get_info").obj("measure")
        val inputs = info.obj("inputs")
        for (c in listOf("acc", "gyro", "mic", "audio", "cam")) assertTrue(c in inputs, "$c in $inputs")
        assertTrue("flash" !in inputs) // the simulated camera has no light
        val presets = call("measure_presets")["presets"]!!.jsonArray.map { it.jsonObject }
        // all but those with the flashlight
        assertEquals(listOf("rotation_optical", "stroboscope"), presets.filter { !it["available"]!!.jsonPrimitive.boolean }.map { it["name"]!!.jsonPrimitive.content })
        val one = call("measure_presets", """{"name": "pendulum"}""")
        assertTrue("steps" in one.obj("pipeline"))
    }

    @Test fun everyPresetIsAValidPipeline() {
        val inputs = mapOf(
            "acc" to listOf("acc.x", "acc.y", "acc.z", "lin.x", "lin.y", "lin.z"), "gyro" to listOf("gyro.x", "gyro.y", "gyro.z"),
            "pressure" to listOf("pressure"), "mic" to listOf("mic.level", "mic.peak", "mic.freq"), "audio" to listOf("audio"),
            "cam" to listOf("cam.bright", "cam.motion", "cam.r", "cam.g", "cam.b"), "flash" to listOf("flash"),
        )
        for (p in MeasurePresets.all) {
            val e = MeasureEngine(p.pipeline, inputs)
            assertEquals(p.needs.toSet(), e.clocks, p.name)
        }
    }

    @Test fun theSoundsFrequencyAndAStopwatch() = runBlocking<Unit> {
        phone.start()
        val r = call("measure", """{"preset": "sound_frequency", "params": {"seconds": 1.2}}""")
        assertEquals("done", r["state"]!!.jsonPrimitive.content)
        assertEquals(1000.0, r.obj("results").d("hz"), 5.0)
        assertEquals(1000.0, r.obj("results").d("loudest_hz"), 10.0)
        // the simulated beeps start every 0.5 s
        val lap = call("measure", """{"preset": "stopwatch_sound", "params": {"threshold_db": -20}}""")
        assertEquals(0.5, lap.obj("results").d("seconds"), 0.01)
        assertEquals("stop condition", lap["ended_by"]!!.jsonPrimitive.content)
    }

    @Test fun anOpticalTachometer() = runBlocking<Unit> {
        // the phone's light switch on: the simulated camera has a light
        val lit = Drivers.create(DeviceConfig("lit", "k", "phone", Json.parseToJsonElement("""{
            "id": "lit", "key": "k", "driver": "phone",
            "options": {"backend": "sim", "features": ["camera"], "camera": {"light": true}}
        }""").jsonObject)) as PhoneDriver
        lit.start()
        val r = try {
            lit.handle("measure", args("""{"preset": "rotation_optical", "params": {"seconds": 3}, "camera": {"crop": {"x": 0.4, "y": 0.4, "w": 0.2, "h": 0.2}}}"""))[0]["data"]!!.jsonObject
        } finally {
            lit.close()
        }
        assertEquals(300.0, r.obj("results").d("rpm"), 10.0)
        assertTrue(r.obj("curves", "cam.bright")["v"]!!.jsonArray.size > 30)
    }

    @Test fun inTheBackgroundWithStatusAndStop() = runBlocking<Unit> {
        phone.start()
        val pipeline = """{"pipeline": {
            "steps": [{"id": "z", "formula": "acc.z"}, {"id": "s", "type": "stats", "input": "z"},
                      {"id": "beeps", "type": "events", "input": "mic.level", "above": -20, "below": -30}],
            "duration_s": 100, "record": ["z"]
        }}"""
        val started = call("measure_start", pipeline)
        assertEquals("started", started["state"]!!.jsonPrimitive.content)
        assertFailsWith<ActionException> { call("measure_start", pipeline) } // one at a time
        delay(1300)
        val st = call("measure_status")
        assertEquals("running", st["state"]!!.jsonPrimitive.content)
        assertTrue(st.obj("steps", "s").d("count") > 10, st.toString())
        assertEquals(9.8, st.obj("steps", "s").d("mean"), 0.2)
        assertTrue(st.obj("steps", "beeps").d("count") >= 2, st.toString())
        assertTrue("curves" !in st)
        val result = call("measure_stop")
        assertEquals("stopped", result["ended_by"]!!.jsonPrimitive.content)
        assertTrue(result.obj("curves", "z")["t"]!!.jsonArray.isNotEmpty())
        assertEquals("done", call("measure_result")["state"]!!.jsonPrimitive.content)
        // the next one may start
        call("measure_start", pipeline)
        val text = phone.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content
        assertTrue("measure: the measurement was stopped" in text, text)
        assertEquals("emergency stop", call("measure_result")["ended_by"]!!.jsonPrimitive.content)
        // Stop in the phone's notification: one that listens ends, one with the motion sensors only goes on
        call("measure_start", pipeline)
        delay(200)
        assertEquals("the measurement", phone.stopRecording())
        assertEquals("stopped on the phone", call("measure_result")["ended_by"]!!.jsonPrimitive.content)
        call("measure_start", """{"pipeline": {"steps": [{"id": "z", "formula": "acc.z"}], "duration_s": 100, "record": ["z"]}}""")
        delay(200)
        assertEquals(null, phone.stopRecording())
        assertEquals("running", call("measure_status")["state"]!!.jsonPrimitive.content)
        call("measure_stop")
    }

    @Test fun aResultSaysWhichMeasurementItIs() = runBlocking<Unit> {
        phone.start()
        val pipeline = """{"pipeline": {"steps": [{"id": "z", "formula": "acc.z"}], "duration_s": 0.3, "record": ["z"]}}"""
        val run = call("measure_start", pipeline).also { assertTrue("T" in it["started"]!!.jsonPrimitive.content) }.d("run").toInt()
        val r = call("measure_result", """{"wait_s": 5, "run": $run, "max_points": 10}""")
        assertEquals(run, r.d("run").toInt())
        assertTrue(r.d("age_s") >= 0.3)
        assertTrue(r.obj("curves", "z")["v"]!!.jsonArray.size <= 10)
        assertTrue("note" !in r)
        // a refused start, then a result: it says that this is the measurement before
        assertFailsWith<ActionException> { call("measure_start", """{"pipeline": {"steps": [{"id": "height", "formula": "acc.z"}], "duration_s": 1}}""") }
        val old = call("measure_result")
        assertEquals(run, old.d("run").toInt())
        assertTrue("before the last start" in old["note"]!!.jsonPrimitive.content && "formula function" in old["note"]!!.jsonPrimitive.content, old["note"].toString())
        val e = assertFailsWith<ActionException> { call("measure_result", """{"run": ${run + 1}}""") }
        assertTrue("only the latest" in e.message!!, e.message)
        assertTrue("note" !in call("measure", pipeline))
    }

    @Test fun lightForACameraPreset() = runBlocking<Unit> {
        fun msg(a: String) = assertFailsWith<ActionException> { runBlocking { call("measure", a) } }.message!!
        assertTrue("does not share" in msg("""{"preset": "stopwatch_camera", "light": true}""")) // the simulated camera has no light
        assertTrue("does not use the camera" in msg("""{"preset": "pendulum", "light": true}"""))
        assertTrue("pipeline's own light" in msg("""{"pipeline": {"steps": [{"id": "a", "formula": "acc.x"}], "duration_s": 1}, "light": true}"""))
    }

    @Test fun aMicrophoneTakenByAnotherAppIsReported() = runBlocking<Unit> {
        // sound for 0.5 s, then a phone call: zeros
        val taken = object : AudioSource {
            override val backend = "sim"
            override var silenced: Boolean? = false
            override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean) = ShortArray(0)
            override suspend fun stream(rate: Int, shouldStop: () -> Boolean, chunk: (ShortArray, Int) -> Unit) {
                val buf = ShortArray(rate / 50)
                var k = 0
                while (!shouldStop()) {
                    delay(20)
                    silenced = k >= 25
                    for (i in buf.indices) buf[i] = if (k >= 25) 0 else (1000 + i % 7).toShort()
                    k++
                    chunk(buf, buf.size)
                }
            }
        }
        val d = MeasureDriver("m", DeviceConfig("m", "k", "measure", JsonObject(emptyMap())), null, taken, MicrophoneLock(), null)
        val r = d.handle("measure", args("""{"pipeline": {"steps": [{"id": "s", "type": "stats", "input": "mic.level"}], "duration_s": 1.5}}"""))[0]["data"]!!.jsonObject
        assertEquals(true, r["silenced"]!!.jsonPrimitive.boolean)
        val range = r["silent_ranges_s"]!!.jsonArray.single().jsonArray.map { it.jsonPrimitive.double }
        assertEquals(1.0, range[1] - range[0], 0.15)
        assertTrue("another app has the microphone" in r["silenced_note"]!!.jsonPrimitive.content)
        d.close()
    }

    @Test fun mistakesAreRefusedBeforeMeasuring() = runBlocking<Unit> {
        phone.start()
        fun msg(a: String) = assertFailsWith<ActionException> { runBlocking { call("measure", a) } }.message!!
        assertTrue("either preset or pipeline" in msg("{}"))
        assertTrue("no preset" in msg("""{"preset": "warp_drive"}"""))
        assertTrue("no param" in msg("""{"preset": "pendulum", "params": {"mass": 1}}"""))
        assertTrue("measure_start" in msg("""{"pipeline": {"steps": [{"id": "a", "formula": "acc.x"}], "duration_s": 600}}"""))
        assertTrue("unknown name" in msg("""{"pipeline": {"steps": [{"id": "a", "formula": "acc.w"}], "duration_s": 1}}"""))
        assertTrue("at most about 20" in msg("""{"pipeline": {"steps": [{"id": "a", "formula": "acc.x"}], "light": {"mode": "blink", "hz": 50}, "duration_s": 1}}"""))
        assertTrue("does not share" in msg("""{"pipeline": {"steps": [{"id": "a", "formula": "acc.x"}], "light": {"mode": "on"}, "duration_s": 1}}"""))
    }

    @Test fun aPhoneSharingOnlyTheMicrophone() = runBlocking<Unit> {
        val p = Drivers.create(DeviceConfig("p", "k", "phone", Json.parseToJsonElement("""{
            "id": "p", "key": "k", "driver": "phone", "options": {"backend": "sim", "features": ["microphone"]}
        }""").jsonObject)) as PhoneDriver
        try {
            val presets = p.handle("measure_presets", null)[0]["data"]!!.jsonObject["presets"]!!.jsonArray.map { it.jsonObject }
            val pend = presets.single { it["name"]!!.jsonPrimitive.content == "pendulum" }
            assertEquals(false, pend["available"]!!.jsonPrimitive.boolean)
            val e = assertFailsWith<ActionException> { p.handle("measure", args("""{"preset": "pendulum"}""")) }
            assertTrue("does not share" in e.message!!, e.message)
        } finally {
            p.close()
        }
        // nothing to measure with: no measurements
        val none = Drivers.create(DeviceConfig("n", "k", "phone", Json.parseToJsonElement("""{
            "id": "n", "key": "k", "driver": "phone", "options": {"backend": "sim", "features": []}
        }""").jsonObject)) as PhoneDriver
        assertTrue("measure" !in none.actionSpecs())
    }

    @Suppress("unused") private fun list(vararg s: String) = JsonArray(s.map { JsonPrimitive(it) })
}
