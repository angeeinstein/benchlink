package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The sensors driver with readings fed by hand (the math, zero, recordings, watches) and the simulated source. */
class SensorsDriverTest {
    /** A source whose readings the test sends itself. */
    private class Manual(val kinds: Set<SensorKind> = SensorKind.entries.toSet()) : SensorSource {
        override val backend = "android"
        var rate = 0.0
        override fun available() = kinds
        override fun start(rateHz: Double, sink: (SensorKind, Long, FloatArray) -> Unit) { rate = rateHz }
        override fun stop() { rate = 0.0 }
        override fun battery() = 80.0 to 30.0
    }

    private fun cfg() = DeviceConfig("level", "k", "sensors", buildJsonObject { put("options", buildJsonObject {}) })
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun data(out: List<JsonObject>) = out[0]["data"]!!.jsonObject
    private fun d(o: JsonObject, k: String) = o[k]!!.jsonPrimitive.double

    /** Gravity as the accelerometer reads it (upwards) for a phone with its top edge raised [pitch]° and its right edge lowered [roll]°. */
    private fun g(pitch: Double, roll: Double): FloatArray {
        val p = Math.toRadians(pitch); val r = Math.toRadians(roll)
        return floatArrayOf((-9.81 * sin(r)).toFloat(), (9.81 * sin(p) * cos(r)).toFloat(), (9.81 * cos(p) * cos(r)).toFloat())
    }

    @Test fun tiltAndHeadingMath() {
        val t = SensorsDriver.tilt(g(10.0, 0.0), null)
        assertEquals(10.0, t[0], 0.01); assertEquals(0.0, t[1], 0.01); assertEquals(10.0, t[2], 0.01)
        val r = SensorsDriver.tilt(g(0.0, -5.0), null)
        assertEquals(-5.0, r[1], 0.01); assertEquals(5.0, r[2], 0.01)
        // flat, the top edge north (field pointing north and down) or east (north to the phone's left)
        assertEquals(0.0, SensorsDriver.heading(floatArrayOf(0f, 0f, 9.81f), floatArrayOf(0f, 22f, -40f)), 0.5)
        assertEquals(90.0, SensorsDriver.heading(floatArrayOf(0f, 0f, 9.81f), floatArrayOf(-22f, 0f, -40f)), 0.5)
    }

    @Test fun orientationIsRelativeToTheZero() = runBlocking<Unit> {
        val drv = SensorsDriver("level", cfg(), Manual())
        assertFailsWith<ActionException> { drv.handle("get_orientation", args("{}")) }
        drv.onReading(SensorKind.ACCEL, 1, g(3.0, 1.0))
        drv.onReading(SensorKind.MAGNETIC, 1, floatArrayOf(0f, 22f, -40f))
        var o = data(drv.handle("get_orientation", args("{}")))
        assertEquals(3.0, d(o, "tilt.pitch"), 0.05); assertEquals(1.0, d(o, "tilt.roll"), 0.05)
        assertEquals("false", o["zero_set"]!!.jsonPrimitive.content)
        drv.handle("zero", args("{}"))
        o = data(drv.handle("get_orientation", args("{}")))
        assertEquals(0.0, d(o, "tilt.pitch"), 0.01); assertEquals(0.0, d(o, "tilt.angle"), 0.01)
        // the same phone, its top edge 2° further up: 2° from the zero
        for (i in 1..200) drv.onReading(SensorKind.ACCEL, 1_000_000L * 20 * i, g(5.0, 1.0))
        o = data(drv.handle("get_orientation", args("{}")))
        assertEquals(2.0, d(o, "tilt.pitch"), 0.05); assertEquals(2.0, d(o, "tilt.angle"), 0.1)
        drv.handle("clear_zero", args("{}"))
        assertEquals(5.0, d(data(drv.handle("get_orientation", args("{}"))), "tilt.pitch"), 0.05)
        val tele = drv.readTelemetry()!!
        assertEquals(80.0, tele["battery.level"]!!.jsonPrimitive.double)
        assertTrue("heading" in tele && "light" in tele)
    }

    @Test fun recordingAMovement() = runBlocking<Unit> {
        val src = Manual()
        val drv = SensorsDriver("level", cfg(), src)
        drv.handle("record_start", args("""{"rate_hz": 50}"""))
        assertEquals(50.0, src.rate)
        assertFailsWith<ActionException> { drv.handle("record_start", args("{}")) }
        // a 2 s swing from 0 to 20° pitch, read at 100 Hz: the recording keeps 50 per second
        val t0 = System.nanoTime()
        for (i in 0..200) drv.onReading(SensorKind.ACCEL, t0 + i * 10_000_000L, g(i / 10.0, 0.0))
        val rec = data(drv.handle("record_stop", args("""{"max_points": 20}""")))
        assertEquals(SensorsDriver.IDLE_RATE_HZ, src.rate)
        val samples = rec["samples"]!!.jsonPrimitive.int
        assertTrue(samples in 95..105, "samples $samples")
        assertEquals(rec["t_s"]!!.jsonArray.size, rec["channels"]!!.jsonObject["pitch"]!!.jsonArray.size)
        assertTrue(rec["t_s"]!!.jsonArray.size <= 20)
        val pitch = rec["summary"]!!.jsonObject["pitch"]!!.jsonObject
        assertTrue(d(pitch, "max") > 15 && d(pitch, "min") < 1, pitch.toString())
        assertFailsWith<ActionException> { drv.handle("record_stop", args("{}")) }
        assertEquals(50.0, rec["rate_hz_actual"]!!.jsonPrimitive.double, 1.0)
        assertTrue("v" !in rec && "note" !in rec, rec.keys.toString()) // the channels only; it ran to record_stop
    }

    @Test fun aJitteryPhoneStillGivesTheRateAskedFor() = runBlocking<Unit> {
        // a phone that delivers about twice the rate, each reading up to 30 % early or late (a Galaxy S24
        // gave ~60 of 100 Hz when each reading had to be 90 % of a period after the last one kept)
        val drv = SensorsDriver("level", cfg(), Manual())
        drv.handle("record_start", args("""{"rate_hz": 100}"""))
        val rnd = java.util.Random(1)
        val t0 = 1_000_000_000L
        for (i in 0..600) drv.onReading(SensorKind.ACCEL, t0 + i * 5_000_000L + ((rnd.nextDouble() - 0.5) * 3_000_000).toLong(), g(1.0, 0.0))
        val rec = data(drv.handle("record_stop", args("{}")))
        val samples = rec["samples"]!!.jsonPrimitive.int
        assertTrue(samples in 295..305, "samples $samples")
        assertEquals(100.0, rec["rate_hz_actual"]!!.jsonPrimitive.double, 2.0)
        // a phone that cannot go as fast: what it delivered is reported
        drv.handle("record_start", args("""{"rate_hz": 100}"""))
        for (i in 0..180) drv.onReading(SensorKind.ACCEL, t0 + i * 16_666_667L, g(1.0, 0.0))
        val slow = data(drv.handle("record_stop", args("{}")))
        assertEquals(100.0, slow["rate_hz"]!!.jsonPrimitive.double)
        assertEquals(60.0, slow["rate_hz_actual"]!!.jsonPrimitive.double, 1.0)
    }

    @Test fun onlyARecordingThatRanIntoItsMaximumSaysSo() = runBlocking<Unit> {
        val drv = SensorsDriver("level", cfg(), Manual())
        drv.handle("record_start", args("""{"rate_hz": 50, "max_s": 1}"""))
        for (i in 0..200) drv.onReading(SensorKind.ACCEL, 1L + i * 10_000_000L, g(1.0, 0.0))
        val full = data(drv.handle("record_stop", args("{}")))
        assertTrue("maximum length" in full["note"]!!.jsonPrimitive.content)
        assertTrue(full["samples"]!!.jsonPrimitive.int in 49..52, full["samples"].toString())
    }

    @Test fun aWatchReportsLeavingAndReturning() = runBlocking<Unit> {
        val drv = SensorsDriver("level", cfg(), Manual())
        drv.handle("set_watch", args("""{"channel": "tilt.angle", "max": 2}"""))
        assertFailsWith<ActionException> { drv.handle("set_watch", args("""{"channel": "nope", "max": 2}""")) }
        var t = 0L
        fun feed(p: Double, n: Int) { repeat(n) { t += 50_000_000L; drv.onReading(SensorKind.ACCEL, t, g(p, 0.0)) } }
        feed(1.0, 20)
        assertTrue(drv.takeEvents().isEmpty())
        feed(4.0, 40)
        val out = drv.takeEvents()
        assertEquals(listOf("out_of_range:tilt.angle"), out.map { it.str("name") })
        assertEquals("warning", out[0].str("level"))
        feed(0.5, 40)
        val back = drv.takeEvents()
        assertEquals(listOf("in_range:tilt.angle"), back.map { it.str("name") })
        assertEquals("out_of_range:tilt.angle", back[0]["clears"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test fun watchesWorkWithoutAnAccelerometerAndClearOnlyTheirOwnChannel() = runBlocking<Unit> {
        val drv = SensorsDriver("light", cfg(), Manual(setOf(SensorKind.LIGHT, SensorKind.PRESSURE)))
        drv.handle("set_watch", args("""{"channel": "light", "max": 100}"""))
        drv.handle("set_watch", args("""{"channel": "pressure", "min": 1000}"""))
        var t = 0L
        fun read(kind: SensorKind, v: Float) { t += 150_000_000L; drv.onReading(kind, t, floatArrayOf(v)) }
        read(SensorKind.LIGHT, 500f); read(SensorKind.PRESSURE, 990f)
        assertEquals(setOf("out_of_range:light", "out_of_range:pressure"), drv.takeEvents().map { it.str("name") }.toSet())
        read(SensorKind.LIGHT, 50f) // light back, pressure still low
        val back = drv.takeEvents()
        assertEquals(listOf("in_range:light"), back.map { it.str("name") })
        assertEquals(listOf("out_of_range:light"), back[0]["clears"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun removingOrWideningAWatchClearsItsWarning() = runBlocking<Unit> {
        val drv = SensorsDriver("light", cfg(), Manual(setOf(SensorKind.LIGHT)))
        var t = 0L
        fun read(v: Float) { t += 150_000_000L; drv.onReading(SensorKind.LIGHT, t, floatArrayOf(v)) }
        drv.handle("set_watch", args("""{"channel": "light", "max": 100}"""))
        read(500f)
        assertEquals(listOf("out_of_range:light"), drv.takeEvents().map { it.str("name") })
        // wider bounds that contain the value: the recovery is reported at once
        drv.handle("set_watch", args("""{"channel": "light", "max": 1000}"""))
        val wider = drv.takeEvents()
        assertEquals(listOf("in_range:light"), wider.map { it.str("name") })
        // narrower again: checked at once, out again; then the watch removed: its warning is cleared
        drv.handle("set_watch", args("""{"channel": "light", "max": 100}"""))
        assertEquals(listOf("out_of_range:light"), drv.takeEvents().map { it.str("name") })
        drv.handle("set_watch", args("""{"channel": "light"}"""))
        val removed = drv.takeEvents()
        assertEquals(listOf("in_range:light"), removed.map { it.str("name") })
        assertEquals(listOf("out_of_range:light"), removed[0]["clears"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun aCancelledRecordingLeavesNothingBehind() = runBlocking<Unit> {
        val src = Manual()
        val drv = SensorsDriver("level", cfg(), src)
        drv.start()
        val job = launch { drv.handle("record", args("""{"seconds": 10, "rate_hz": 200}""")) }
        delay(100)
        assertEquals(200.0, src.rate)
        job.cancel(); job.join() // the request timed out
        assertEquals(SensorsDriver.IDLE_RATE_HZ, src.rate)
        drv.handle("record_start", args("""{"rate_hz": 50}""")) // not "a recording is running already"
        drv.handle("record_stop", args("{}"))
        assertEquals(SensorsDriver.IDLE_RATE_HZ, src.rate)
        // an emergency stop ends a recording and the fast rate with it
        drv.handle("record_start", args("""{"rate_hz": 150}"""))
        assertEquals(150.0, src.rate)
        assertTrue(drv.handle("emergency_stop", args("{}"))[0]["text"]!!.jsonPrimitive.content.startsWith("the recording was stopped"))
        assertEquals(SensorsDriver.IDLE_RATE_HZ, src.rate)
        assertFailsWith<ActionException> { drv.handle("record_stop", args("{}")) }
    }

    /** Slow sensors (air pressure) come faster while something records or measures, also at the idle rate; not for telemetry. */
    @Test fun theSourceKnowsWhenSomethingMeasures() = runBlocking<Unit> {
        var measuring: Boolean? = null
        val src = object : SensorSource by Manual() {
            override fun start(rateHz: Double, sink: (SensorKind, Long, FloatArray) -> Unit) { measuring = false }
            override fun start(rateHz: Double, busy: Boolean, sink: (SensorKind, Long, FloatArray) -> Unit) { measuring = busy }
        }
        val drv = SensorsDriver("level", cfg(), src)
        val tap = drv.tap(10.0) { _, _, _ -> }
        assertEquals(true, measuring)
        tap.close()
        assertEquals(false, measuring)
        drv.handle("record_start", args("""{"rate_hz": 5}"""))
        assertEquals(true, measuring)
        drv.handle("record_stop", args("{}"))
        assertEquals(false, measuring)
    }

    /** The limit is what this phone's sensors give: a fast phone records faster, a slow one says its own limit. */
    @Test fun theFastestRateIsThePhonesOwn() = runBlocking<Unit> {
        for (max in listOf(50.0, 416.7)) {
            val src = object : SensorSource by Manual() { var rate = 0.0; override val maxRateHz = max
                override fun start(rateHz: Double, busy: Boolean, sink: (SensorKind, Long, FloatArray) -> Unit) { rate = rateHz } }
            val drv = SensorsDriver("level", cfg(), src)
            assertEquals(max, d(data(drv.handle("get_info", null)), "max_rate_hz"))
            val rec = drv.manifest()["actions"]!!.jsonArray.map { it.jsonObject }.first { it["name"]!!.jsonPrimitive.content == "record" }
            assertEquals(max, d(rec["input_schema"]!!.jsonObject["properties"]!!.jsonObject["rate_hz"]!!.jsonObject, "maximum"))
            val e = assertFailsWith<ActionException> { drv.handle("record_start", args("""{"rate_hz": 1000}""")) }
            assertTrue("rate_hz" in e.message!! && max.toInt().toString() in e.message!!, e.message)
            drv.handle("record_start", args("""{"rate_hz": $max}"""))
            assertEquals(max, src.rate)
        }
    }

    @Test fun anImpossibleHeadingIsNoValueNotAnInvalidNumber() = runBlocking<Unit> {
        val drv = SensorsDriver("level", cfg(), Manual())
        drv.onReading(SensorKind.ACCEL, 1L, g(0.0, 0.0))
        drv.onReading(SensorKind.MAGNETIC, 2L, floatArrayOf(0f, 0f, 40f)) // the field along gravity: no heading
        val t = drv.readTelemetry()!!
        assertEquals(kotlinx.serialization.json.JsonNull, t["heading"])
        Protocol.dumps(Protocol.telemetry(listOf(1.0 to t))) // serialises: the batch is not lost
    }

    @Test fun manifestFollowsWhatThePhoneHas() {
        val names = { drv: SensorsDriver -> drv.manifest()["actions"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content } }
        val full = SensorsDriver("level", cfg(), Manual())
        assertTrue(listOf("get_orientation", "zero", "record", "record_start", "record_stop", "set_watch").all { it in names(full) })
        assertTrue("get_location" !in names(full))
        val channels = full.manifest()["telemetry"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("tilt.pitch" in channels && "heading" in channels && "pressure" in channels)
        // a device with only a light sensor: no tilt, no recording
        val dim = SensorsDriver("level", cfg(), Manual(setOf(SensorKind.LIGHT)))
        assertTrue("record" !in names(dim) && "get_orientation" !in names(dim))
        assertEquals(listOf("light", "battery.level", "battery.temp"), dim.manifest()["telemetry"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
    }

    @Test fun theSimulatedSensorsRock() = runBlocking<Unit> {
        val drv = Drivers.create(DeviceConfig("level", "k", "sensors", buildJsonObject { put("options", buildJsonObject { put("backend", "sim") }) }))
        drv.start()
        try {
            var tele: JsonObject? = null
            for (i in 0..100) { tele = drv.readTelemetry(); if (tele != null) break; kotlinx.coroutines.delay(20) }
            val pitch = tele!!["tilt.pitch"]!!.jsonPrimitive.double
            assertTrue(pitch in -2.5..2.5, "pitch $pitch")
            val rec = data(drv.handle("record", args("""{"seconds": 0.5, "rate_hz": 50}""")))
            assertTrue(rec["samples"]!!.jsonPrimitive.int >= 10, rec.toString().take(200))
            assertTrue("note" !in rec, rec.toString().take(300)) // a fixed-length record is no warning
        } finally {
            drv.close()
        }
    }
}
