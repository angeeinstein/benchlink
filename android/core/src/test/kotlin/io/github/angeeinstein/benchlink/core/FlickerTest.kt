package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The frequency of a flickering light from a camera that reads its rows one after the other. */
class FlickerTest {
    private val rows = 1080
    private val line = 15e-6

    /** Frames of a lamp: [light] over time (s), seen through [exposure] seconds, brighter in the middle, with noise. */
    private fun frames(exposure: Double = 100e-6, n: Int = 40, uneven: Boolean = true, noise: Double = 0.01, light: (Double) -> Double): List<RowFrame> {
        val r = Random(4)
        var t = 0.0123
        return List(n) { k ->
            val at = t
            t += if (uneven) Flicker.frameMs(k, 33.4) / 1000 else 0.0333333
            RowFrame((at * 1e9).toLong(), FloatArray(rows) { y ->
                val shade = 0.5 * (1 - 0.6 * ((y - 500.0) / rows).let { it * it })
                val v = (0 until 8).sumOf { light(at + y * line + (it + 0.5) / 8 * exposure) } / 8
                (shade * v + noise * (r.nextDouble() - 0.5)).coerceIn(0.0, 1.0).toFloat()
            })
        }
    }

    private fun pwm(hz: Double, duty: Double, low: Double = 0.0) = { t: Double -> (t * hz).let { if (it - Math.floor(it) < duty) 1.0 else low } }

    @Test fun pwmFromMainsToKilohertz() {
        for ((hz, duty) in listOf(244.14 to 0.3, 490.2 to 0.5, 976.6 to 0.25, 1000.0 to 0.1, 5000.0 to 0.5, 12345.0 to 0.5)) {
            val r = Flicker.analyse(frames(exposure = minOf(100e-6, 0.2 / hz), light = pwm(hz, duty)), line)
            assertEquals(hz, r.hz!!, 0.2, "$hz Hz: ${r.hz}")
            assertTrue(r.exact && r.errorHz < 0.2, "$hz Hz: ${r.exact} ${r.errorHz}")
            assertEquals(duty, r.duty, 0.1, "$hz Hz")
            assertTrue(r.percent > 80, "$hz Hz: ${r.percent} %")
        }
    }

    @Test fun aLampOnTheMainsAndASlowLight() {
        val lamp = { t: Double -> 0.7 + 0.1 * abs(sin(2 * PI * 50 * t)) }
        val r = Flicker.analyse(frames(light = lamp), line)
        assertEquals(100.0, r.hz!!, 0.1)
        assertEquals(6.7, r.percent, 1.5)
        for (hz in listOf(7.3, 60.0)) assertEquals(hz, Flicker.analyse(frames(light = pwm(hz, 0.5)), line).hz!!, 0.1)
    }

    @Test fun aCameraThatSaysItsRowTimeAlmostRight() {
        val r = Flicker.analyse(frames(light = pwm(1000.0, 0.5)), line * 1.02)
        assertEquals(1000.0, r.hz!!, 0.2)
        assertTrue(r.exact)
    }

    @Test fun evenFramesLeaveItToTheStripes() {
        val r = Flicker.analyse(frames(uneven = false, light = pwm(5010.0, 0.5)), line)
        assertNotNull(r.hz)
        // several frequencies fit frames that come at an even rate: said, not guessed
        assertFalse(r.exact)
        assertEquals(5010.0, r.hz!!, 30.0)
        assertTrue(r.errorHz > 100)
    }

    /** A camera that does not tell its row time: worked out from a light of known frequency, and from no other. */
    @Test fun theRowTimeFromALightOfKnownFrequency() {
        for ((hz, duty) in listOf(500.0 to 0.5, 1000.0 to 0.5, 1000.0 to 0.1, 2000.0 to 0.3, 5000.0 to 0.5)) {
            val f = frames(exposure = minOf(100e-6, 0.2 / hz), light = pwm(hz * 1.0002, duty)) // the light's clock is a little fast
            assertEquals(line, Flicker.calibrate(f, hz) ?: 0.0, line * 0.004, "$hz Hz, duty $duty")
        }
        val f = frames(light = pwm(1000.0, 0.5))
        for (wrong in listOf(700.0, 900.0, 1010.0, 1500.0)) assertNull(Flicker.calibrate(f, wrong), "$wrong Hz")
        // fewer than three of its periods in a frame: too few to tell their width
        for (few in listOf(1.0, 1.7, 2.5)) { val hz = few / (rows * line); assertNull(Flicker.calibrate(frames(light = pwm(hz, 0.5)), hz), "$hz Hz") }
        assertNull(Flicker.calibrate(frames { 0.8 }, 1000.0), "a steady light")
        assertNull(Flicker.calibrate(frames { 0.0 }, 1000.0), "darkness")
    }

    /** A camera that does not tell its row time: it says how to calibrate it, and then measures. */
    @Test fun aCameraIsCalibratedOnce() = runBlocking<Unit> {
        val cfg = DeviceConfig("cam", "k", "camera", buildJsonObject {})
        fun args(s: String) = Json.parseToJsonElement(s).jsonObject
        val phone = Phone(pwm(1000.0, 0.5), tells = false)
        val d = CameraDriver("cam", cfg, phone)
        suspend fun flicker() = d.handle("get_info", JsonNull).single()["data"]!!.jsonObject["cameras"]!!.jsonArray.associate { it.jsonObject["id"]!!.jsonPrimitive.content to it.jsonObject["flicker"]!!.jsonPrimitive.content }
        assertTrue("known_hz" in flicker()["back"]!!, flicker().toString())
        assertTrue("known_hz" in assertFailsWith<ActionException> { d.handle("measure_flicker", args("""{"camera": "back"}""")) }.message!!)
        assertTrue("not calibrated" in assertFailsWith<ActionException> { d.handle("measure_flicker", args("""{"camera": "back", "known_hz": 800}""")) }.message!!)
        assertNull(phone.kept, "a failed calibration keeps nothing")
        val r = d.handle("measure_flicker", args("""{"camera": "back", "known_hz": 1000}""")).single()["data"]!!.jsonObject
        assertEquals(line * 1e6, r["row_time_us"]!!.jsonPrimitive.double, 0.1)
        assertEquals("ready (calibrated)", flicker()["back"])
        val m = d.handle("measure_flicker", args("""{"camera": "back"}""")).single()["data"]!!.jsonObject
        assertEquals(1000.0, m["frequency_hz"]!!.jsonPrimitive.double, 0.2)
        assertEquals("true", m["calibrated"]!!.jsonPrimitive.content)
        // one that tells it itself has nothing to calibrate
        assertFailsWith<ActionException> { CameraDriver("cam", cfg, Phone(pwm(1000.0, 0.5))).handle("measure_flicker", args("""{"known_hz": 1000}""")) }
    }

    /** The action on a phone whose back camera [tells] its row time, looking at [light]. */
    private inner class Phone(val light: (Double) -> Double, val tells: Boolean = true) : CameraSource {
        var kept: Double? = null
        override fun keepRowTime(camera: CameraInfo, lineS: Double) { kept = lineS }
        override fun hasRowTime(camera: CameraInfo) = kept != null
        override val backend = "android"
        override val features = setOf("crop", "exposure", "rows")
        var asked: Shot? = null
        override fun cameras() = listOf(CameraInfo("1", "front"), CameraInfo("0", "back", manual = CameraManual(0.01..100.0, 50..3200, rowTime = tells)))
        override suspend fun take(camera: CameraInfo, maxW: Int, maxH: Int, quality: Int, warmupS: Double, rotation: Int) = CameraDriverTest.jpeg(320, 160)
        override suspend fun rows(camera: CameraInfo, rotation: Int, shot: Shot, count: Int): RowFrames {
            assertEquals("back", camera.name)
            asked = shot
            return RowFrames(frames(n = count, light = light), if (tells) line else kept, shot.exposureMs ?: 0.1, 800, true, !tells && kept != null)
        }
    }

    @Test fun theActionAsFarAsTheCamerasGo() = runBlocking<Unit> {
        val cfg = DeviceConfig("cam", "k", "camera", buildJsonObject {})
        fun args(s: String) = Json.parseToJsonElement(s).jsonObject
        val phone = Phone(pwm(1000.0, 0.25))
        val d = CameraDriver("cam", cfg, phone)
        val r = d.handle("measure_flicker", args("""{"crop": {"x": 0.2, "y": 0.2, "w": 0.5, "h": 0.5}}""")).single()["data"]!!.jsonObject
        assertEquals(1000.0, r["frequency_hz"]!!.jsonPrimitive.double, 0.2)
        assertEquals(25.0, r["duty_percent"]!!.jsonPrimitive.double, 10.0)
        assertEquals(40, r["period"]!!.jsonArray.size)
        assertEquals(0.5, phone.asked!!.crop!!.w)
        assertFailsWith<ActionException> { d.handle("measure_flicker", args("""{"camera": "front"}""")) }
        val dark = CameraDriver("cam", cfg, Phone({ 0.0 })).handle("measure_flicker", JsonNull).single()["data"]!!.jsonObject
        assertEquals("false", dark["flicker"]!!.jsonPrimitive.content)
        assertTrue("too dark" in dark["notes"].toString() && "frequency_hz" !in dark)
        // a camera without exposure by hand offers no such thing
        assertTrue("measure_flicker" !in CameraDriver("cam", cfg, SimCameraSource()).manifest().toString())
    }

    @Test fun aSteadyLightDoesNotFlicker() {
        assertNull(Flicker.analyse(frames { 0.8 }, line).hz)
        assertNull(Flicker.analyse(frames(noise = 0.08) { 0.5 }, line).hz)
        assertNull(Flicker.analyse(frames { 0.0 }, line).hz)
    }
}
