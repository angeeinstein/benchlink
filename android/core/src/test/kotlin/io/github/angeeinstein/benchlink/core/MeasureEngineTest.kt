package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MeasureEngineTest {
    private fun f(text: String, vars: Map<String, Double> = emptyMap()) = Formula.compile(text) { n -> vars[n]?.let { v -> { v } } }.eval()
    private fun spec(s: String) = Json.parseToJsonElement(s).jsonObject
    private val inputs = mapOf(
        "acc" to listOf("acc.x", "acc.y", "acc.z"),
        "mic" to listOf("mic.level", "mic.peak"),
        "light" to listOf("light"),
        "pressure" to listOf("pressure"),
    )

    @Test fun formulasCompute() {
        assertEquals(7.0, f("1 + 2 * 3"))
        assertEquals(9.0, f("(1 + 2) * 3"))
        assertEquals(-4.0, f("-2^2"))
        assertEquals(512.0, f("2^3^2"))
        assertEquals(0.5, f("2^-1"))
        assertEquals(5.0, f("hypot(3, 4)"))
        assertEquals(1.0, f("x > 2 && x <= 3", mapOf("x" to 3.0)))
        assertEquals(0.0, f("x != x", mapOf("x" to 1.0)))
        assertEquals(10.0, f("x > 2 ? 10 : 20", mapOf("x" to 3.0)))
        assertEquals(1.0, f("!(1 > 2)"))
        assertEquals(1.5e3, f("1.5e3"))
        assertEquals(PI, f("pi"))
        assertEquals(3.14, f("round(pi, 2)"))
        assertEquals(2.0, f("or_else(nan, 2)"))
        assertEquals(0.0, f("nan > 1"))
        assertEquals(6.5, f("acc.x + 0.5", mapOf("acc.x" to 6.0)))
        // the barometric formula: about 8.3 m per hPa near sea level
        assertEquals(8.3, f("height(1012, 1013)"), 0.1)
    }

    @Test fun formulaMistakesSayWhere() {
        for ((text, part) in listOf(
            "1 +" to "missing", "foo + 1" to "unknown name 'foo'", "sqrt(1, 2)" to "sqrt takes 1",
            "wobble(1)" to "unknown function", "(1 + 2" to "')' expected", "1 2" to "unexpected", "1 ? 2" to "':' expected",
        )) {
            val e = assertFailsWith<FormulaException>(text) { f(text) }
            assertTrue(part in (e.message ?: ""), "$text: ${e.message}")
        }
        assertFailsWith<FormulaException> { f("1+".repeat(600) + "1") }
        assertFailsWith<FormulaException> { f("(".repeat(100) + "1" + ")".repeat(100)) }
    }

    @Test fun aStopwatchBetweenTwoClaps() {
        val e = MeasureEngine(spec("""{
            "steps": [
              {"id": "clap", "type": "events", "input": "mic.level", "above": -20, "below": -30, "min_gap_s": 0.1},
              {"id": "lap", "type": "timer", "start": "clap", "stop": "clap"}
            ],
            "stop": "lap.count >= 1", "timeout_s": 30
        }"""), inputs)
        assertEquals(setOf("mic"), e.clocks)
        var t = 0.0
        fun level(db: Double, s: Double) { val end = t + s; while (t < end) { e.feed("mic", t, doubleArrayOf(db, 0.0)); t += 0.001 } }
        level(-60.0, 1.0); level(-10.0, 0.05); level(-60.0, 1.0)
        assertEquals(MeasureEngine.State.RUNNING, e.state)
        level(-10.0, 0.05); level(-60.0, 0.2)
        assertEquals(MeasureEngine.State.DONE, e.state)
        assertEquals("stop condition", e.reason)
        val r = e.report(false)["steps"]!!.jsonObject
        assertEquals(1.05, r["lap"]!!.jsonObject["last"]!!.jsonPrimitive.double, 0.003)
        assertEquals(2, r["clap"]!!.jsonObject["count"]!!.jsonPrimitive.double.toInt())
    }

    @Test fun aPendulumsPeriodAndG() {
        // L = 0.5 m: T = 2π√(L/g) = 1.4185 s; the phone at the bob feels it swing in y
        val period = 2 * PI * kotlin.math.sqrt(0.5 / 9.80665)
        val e = MeasureEngine(spec("""{
            "params": {"L": 0.5},
            "steps": [
              {"id": "a", "formula": "acc.y"},
              {"id": "swing", "type": "frequency", "input": "a", "min_hz": 0.2, "max_hz": 5},
              {"id": "s", "type": "stats", "input": "a"}
            ],
            "duration_s": 20,
            "results": {"period": "swing.period_s", "g": "4 * pi^2 * L / swing.period_s^2"},
            "record": ["a"], "max_points": 100
        }"""), inputs)
        val rnd = java.util.Random(3)
        var t = 0.0
        while (e.state != MeasureEngine.State.DONE) {
            val jitter = rnd.nextGaussian() * 0.001
            e.feed("acc", t + jitter, doubleArrayOf(0.0, 2 * sin(2 * PI * t / period) + 0.05 * rnd.nextGaussian(), 9.8))
            t += 0.01
        }
        val r = e.report(true)
        val res = r["results"]!!.jsonObject
        assertEquals(period, res["period"]!!.jsonPrimitive.double, 0.01)
        assertEquals(9.81, res["g"]!!.jsonPrimitive.double, 0.15)
        assertEquals(2.0, r["steps"]!!.jsonObject["s"]!!.jsonObject["max"]!!.jsonPrimitive.double, 0.2)
        val curve = r["curves"]!!.jsonObject["a"]!!.jsonObject
        assertTrue(curve["t"]!!.jsonArray.size in 50..100)
        assertEquals(100.0, r["inputs"]!!.jsonObject["acc"]!!.jsonObject["rate_hz"]!!.jsonPrimitive.double, 1.0)
        assertEquals("duration", e.reason)
    }

    @Test fun anElevatorRideFromThePressure() {
        // 1013 hPa at the bottom, rising at 1.5 m/s for 10 s after 2 s waiting
        val e = MeasureEngine(spec("""{
            "steps": [
              {"id": "p0", "type": "baseline", "input": "pressure", "seconds": 1},
              {"id": "h", "formula": "height(pressure, p0)"},
              {"id": "hs", "type": "smooth", "input": "h", "tau_s": 0.3},
              {"id": "top", "type": "stats", "input": "hs"},
              {"id": "speed", "type": "slope", "input": "h", "window_s": 3}
            ],
            "duration_s": 14
        }"""), inputs)
        var t = 0.0
        while (e.state != MeasureEngine.State.DONE) {
            val hTrue = ((t - 2).coerceIn(0.0, 10.0)) * 1.5
            e.feed("pressure", t, doubleArrayOf(1013.0 * Math.pow(1 - hTrue / 44330.0, 5.255)))
            if (t in 6.0..6.05) assertEquals(1.5, e.step("speed")!!.value(), 0.05)
            t += 0.04
        }
        val steps = e.report(false)["steps"]!!.jsonObject
        assertEquals(15.0, steps["top"]!!.jsonObject["max"]!!.jsonPrimitive.double, 0.3)
    }

    @Test fun aStartConditionAndTheTimeout() {
        val e = MeasureEngine(spec("""{
            "steps": [{"id": "n", "type": "stats", "input": "light"}],
            "start": "light > 100", "duration_s": 1, "timeout_s": 5
        }"""), inputs)
        var t = 0.0
        while (t < 2) { e.feed("light", t, doubleArrayOf(50.0)); t += 0.1 }
        assertEquals(MeasureEngine.State.WAITING, e.state)
        assertEquals(0.0, e.step("n")!!.output("count")!!())
        e.feed("light", t, doubleArrayOf(500.0))
        assertEquals(MeasureEngine.State.RUNNING, e.state)
        // the input falls silent: the time limit still ends it
        e.checkTime(t + 1.5)
        assertEquals(MeasureEngine.State.DONE, e.state)
        assertEquals("duration", e.reason)

        val never = MeasureEngine(spec("""{"steps": [{"id": "n", "type": "stats", "input": "light"}], "start": "light > 100", "timeout_s": 3}"""), inputs)
        never.checkTime(3.1)
        assertTrue(never.reason!!.startsWith("timeout"))
        assertEquals(JsonNull, never.report(false)["steps"]!!.jsonObject["n"]!!.jsonObject["mean"])
    }

    @Test fun aSpectrumFindsTwoTones() {
        val e = MeasureEngine(spec("""{
            "steps": [{"id": "sp", "type": "spectrum", "input": "acc.z", "peaks": 2}],
            "duration_s": 10
        }"""), inputs)
        var t = 0.0
        while (e.state != MeasureEngine.State.DONE) {
            e.feed("acc", t, doubleArrayOf(0.0, 0.0, 1.0 * sin(2 * PI * 12 * t) + 0.3 * sin(2 * PI * 31 * t)))
            t += 0.005
        }
        val sp = e.report(false)["steps"]!!.jsonObject["sp"]!!.jsonObject
        val peaks = sp["peaks"]!!.jsonArray.map { it.jsonObject }
        assertEquals(12.0, peaks[0]["hz"]!!.jsonPrimitive.double, 0.1)
        assertEquals(1.0, peaks[0]["amplitude"]!!.jsonPrimitive.double, 0.1)
        assertEquals(31.0, peaks[1]["hz"]!!.jsonPrimitive.double, 0.1)
    }

    @Test fun mistakesInAMeasurementAreExplained() {
        fun err(s: String) = assertFailsWith<MeasureException> { MeasureEngine(spec(s), inputs) }.message!!
        assertTrue("unknown type" in err("""{"steps": [{"id": "x", "type": "magic", "input": "light"}]}"""))
        assertTrue("unknown name 'camera.bright'" in err("""{"steps": [{"id": "x", "formula": "camera.bright"}]}"""))
        assertTrue("reads no input" in err("""{"steps": [{"id": "x", "formula": "1 + 1"}]}"""))
        assertTrue("not usable" in err("""{"steps": [{"id": "acc", "formula": "light"}]}"""))
        assertTrue("earlier events step" in err("""{"steps": [{"id": "x", "type": "timer", "start": "y", "stop": "y"}]}"""))
        assertTrue("no output 'speed'" in err("""{"steps": [{"id": "s", "type": "stats", "input": "light"}], "stop": "s.speed > 1"}"""))
        assertTrue("reads no input" in err("""{"duration_s": 3}"""))
    }

    @Test fun anUnusableStepIdSaysWhy() {
        fun err(id: String) = assertFailsWith<MeasureException> { MeasureEngine(spec("""{"params": {"L": 1}, "steps": [{"id": "$id", "formula": "light"}]}"""), inputs) }.message!!
        assertTrue("name of a formula function" in err("height"), err("height"))
        assertTrue("name of a constant" in err("pi"))
        assertTrue("name of a time" in err("elapsed"))
        assertTrue("a param has this name" in err("L"))
        assertTrue("an input has this name" in err("acc"))
        assertTrue("only letters" in err("my step"))
    }

    @Test fun aThinnedCurveSaysSoAndMorePointsCanBeAskedFor() {
        // 380 s at 100 a second, with a pothole of 0.1 s
        val e = MeasureEngine(spec("""{"steps": [{"id": "a", "formula": "acc.z"}], "duration_s": 380, "record": ["a"]}"""), inputs)
        for (i in 0 until 38000) e.feed("acc", i / 100.0, doubleArrayOf(0.0, 0.0, if (i in 20000 until 20010) 30.0 else 10.0))
        fun curve(points: Int?) = (if (points == null) e.report(true) else e.report(true, points))["curves"]!!.jsonObject["a"]!!.jsonObject
        fun max(c: JsonObject) = c["v"]!!.jsonArray.maxOf { it.jsonPrimitive.double }
        val few = curve(null)
        assertTrue(few["v"]!!.jsonArray.size in 200..400)
        assertEquals(38000, few["samples"]!!.jsonPrimitive.double.toInt())
        val per = few["averaged_over"]!!.jsonPrimitive.double
        assertEquals(38000.0, per * few["v"]!!.jsonArray.size, 2 * per)
        assertTrue(max(few) < 14)
        val many = curve(5000)
        assertTrue(many["v"]!!.jsonArray.size in 2500..5000)
        assertTrue(max(many) > 20, "the pothole shows: ${max(many)}")
        // every sample counts in the means, none is dropped
        assertEquals(10 + 20 * 10 / 38000.0, many["v"]!!.jsonArray.map { it.jsonPrimitive.double }.average(), 0.002)
        // not thinned: nothing said
        val short = MeasureEngine(spec("""{"steps": [{"id": "a", "formula": "acc.z"}], "duration_s": 1, "record": ["a"]}"""), inputs)
        for (i in 0..100) short.feed("acc", i / 100.0, doubleArrayOf(0.0, 0.0, 9.8))
        assertTrue("averaged_over" !in short.report(true)["curves"]!!.jsonObject["a"]!!.jsonObject)
    }

    @Test fun theCameraStopwatchAlsoWorksInDimLight() {
        fun run(level: Double, noise: Double, dip: Double): MeasureEngine {
            val e = MeasureEngine(MeasurePresets.get("stopwatch_camera")!!.withParams(spec("""{"max_wait_s": 15}""")), mapOf("cam" to listOf("cam.bright", "cam.motion", "cam.r", "cam.g", "cam.b")))
            val rnd = java.util.Random(4)
            for (i in 0 until 600) {
                val t = i / 30.0
                val hand = t in 5.0..5.4 || t in 8.0..8.4
                e.feed("cam", t, doubleArrayOf(level + noise * rnd.nextGaussian() - if (hand) dip else 0.0, 0.0, 0.0, 0.0, 0.0))
                if (e.state == MeasureEngine.State.DONE) break
            }
            return e
        }
        // a hand in dim light: only 0.04 darker (the user's test on the phone)
        for ((level, noise) in listOf(0.4 to 0.002, 0.15 to 0.001)) {
            val r = run(level, noise, 0.04).report(false)["results"]!!.jsonObject
            assertEquals(3.0, r["seconds"]!!.jsonPrimitive.double, 0.05, "at $level")
        }
        // noise alone starts nothing
        assertEquals("timeout", run(0.05, 0.004, 0.0).reason)
    }

    @Test fun formulasMixClocksBySampleAndHold() {
        // a formula on the accelerometer's clock reads the newest light value
        val e = MeasureEngine(spec("""{
            "steps": [{"id": "m", "formula": "acc.z * light"}, {"id": "s", "type": "stats", "input": "m"}],
            "duration_s": 1
        }"""), inputs)
        e.feed("light", 0.0, doubleArrayOf(2.0))
        e.feed("acc", 0.1, doubleArrayOf(0.0, 0.0, 3.0))
        e.feed("light", 0.2, doubleArrayOf(4.0))
        e.feed("acc", 0.3, doubleArrayOf(0.0, 0.0, 3.0))
        val s = e.report(false)["steps"]!!.jsonObject["s"]!!.jsonObject
        assertEquals(9.0, s["mean"]!!.jsonPrimitive.double)
        assertEquals(2, s["count"]!!.jsonPrimitive.double.toInt())
    }

    @Test fun aSourceClockThatJumpsBackNeverMovesTimeBack() {
        val e = MeasureEngine(spec("""{
            "steps": [{"id": "hit", "type": "events", "input": "light", "above": 100, "below": 50}],
            "record": ["light"], "duration_s": 10
        }"""), inputs)
        e.feed("light", 1.00, doubleArrayOf(10.0))
        e.feed("light", 0.98, doubleArrayOf(500.0)) // earlier than the sample before: held at 1.00
        val r = e.report(true)
        assertEquals(1.0, r["steps"]!!.jsonObject["hit"]!!.jsonObject["first"]!!.jsonPrimitive.double)
        val t = r["curves"]!!.jsonObject["light"]!!.jsonObject["t"]!!.jsonArray.map { it.jsonPrimitive.double }
        assertEquals(t.sorted(), t)
    }

    @Test fun longRunsKeepTheirStatistics() {
        val e = MeasureEngine(spec("""{
            "steps": [{"id": "z", "type": "events", "input": "acc.z", "above": 0.5, "below": -0.5},
                      {"id": "lap", "type": "timer", "start": "z", "stop": "z"}],
            "duration_s": 100000
        }"""), inputs)
        // 120000 events, one every 0.02 s: more than are kept
        var t = 0.0
        for (i in 0 until 240_000) { e.feed("acc", t, doubleArrayOf(0.0, 0.0, if (i % 2 == 0) -1.0 else 1.0)); t += 0.01 }
        val z = e.report(false)["steps"]!!.jsonObject["z"]!!.jsonObject
        assertEquals(120_000.0, z["count"]!!.jsonPrimitive.double)
        assertEquals(0.02, z["interval_mean"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(t - 0.01, z["last"]!!.jsonPrimitive.double, 0.011)
        assertEquals(0.02, z["interval_median"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(50.0, z["rate_hz"]!!.jsonPrimitive.double, 0.01)
        assertTrue("median_note" in z)
    }

    @Test fun aBadRateOrAHugeWindowIsHandled() {
        fun rate(r: String, max: Double) = MeasureEngine(spec("""{"rate_hz": $r, "steps": [{"id": "a", "formula": "acc.x"}], "duration_s": 1}"""), inputs).sensorRate(max)
        assertEquals(listOf(416.0, 200.0, 50.0), listOf(rate("\"max\"", 416.0), rate("200", 416.0), rate("200", 50.0)))
        assertFailsWith<MeasureException> { MeasureEngine(spec("""{"rate_hz": "fast", "steps": [{"id": "a", "formula": "acc.x"}], "duration_s": 1}"""), inputs) }
        assertFailsWith<MeasureException> { MeasureEngine(spec("""{"rate_hz": -5, "steps": [{"id": "a", "formula": "acc.x"}], "duration_s": 1}"""), inputs) }
        // a window of an hour keeps at most 65536 samples
        val e = MeasureEngine(spec("""{"steps": [{"id": "m", "type": "smooth", "input": "acc.x", "window_s": 3600}], "duration_s": 10000}"""), inputs)
        for (i in 0 until 100_000) e.feed("acc", i * 0.001, doubleArrayOf(if (i < 50_000) 0.0 else 1.0, 0.0, 0.0))
        // the newest 65536: 50000 ones and 15536 zeros
        assertEquals(50_000.0 / 65_536, e.step("m")!!.value(), 1e-9)
    }

    @Test fun aBaselineCountsFromItsFirstSample() {
        // the camera's input begins 2 s after the measurement: its reference is its own first second
        val e = MeasureEngine(spec("""{"steps": [{"id": "ref", "type": "baseline", "input": "light", "seconds": 1}], "duration_s": 10}"""), inputs)
        e.feed("acc", 0.0, doubleArrayOf(0.0, 0.0, 0.0))
        for (i in 0..20) e.feed("light", 2.0 + i * 0.1, doubleArrayOf(if (i <= 10) 100.0 else 300.0))
        assertEquals(100.0, e.step("ref")!!.value())
        assertEquals(1.0, e.step("ref")!!.output("ready")!!())
    }

    @Test fun aSignalAtTheThresholdIsNoCrossing() {
        val e = MeasureEngine(spec("""{"steps": [{"id": "z", "type": "events", "input": "light", "above": 0}], "duration_s": 10}"""), inputs)
        for (i in 0 until 50) e.feed("light", i * 0.1, doubleArrayOf(0.0))
        assertEquals(0.0, e.step("z")!!.value())
        e.feed("light", 5.0, doubleArrayOf(-1.0)); e.feed("light", 5.1, doubleArrayOf(0.0))
        assertEquals(1.0, e.step("z")!!.value())
    }

    @Test fun conditionsOnTheSoundHoldToTheSample() {
        // a pulse of one sample in the middle of a block starts the measurement there
        val e = MeasureEngine(spec("""{
            "steps": [{"id": "n", "type": "stats", "input": "audio"}],
            "start": "audio > 0.5", "stop": "n.count >= 10", "timeout_s": 10
        }"""), mapOf("audio" to listOf("audio")))
        val block = FloatArray(160) { if (it == 40) 0.9f else 0.1f }
        e.feedBlock("audio", 0.0, 1.0 / 16000, block, block.size)
        assertEquals(40 / 16000.0, e.startedAt, 1e-9)
        assertEquals(MeasureEngine.State.DONE, e.state)
        // stopped at the tenth sample: nothing after it counted
        assertEquals(10.0, e.step("n")!!.output("count")!!())
    }

    @Test fun theSoundItselfNeverLeavesThePhone() {
        val mic = mapOf("mic" to listOf("mic.level", "mic.peak", "mic.freq"), "audio" to listOf("audio"))
        val priv = setOf("audio")
        fun refused(s: String) = assertFailsWith<MeasureException> { MeasureEngine(spec(s), mic, priv) }.message!!
        assertTrue("recording" in refused("""{"record": ["audio"], "duration_s": 1}"""))
        assertTrue("recording" in refused("""{"steps": [{"id": "x", "formula": "audio * 2"}], "record": ["x"], "duration_s": 1}"""))
        // copied onto another clock (sample and hold): still the sound
        assertTrue("recording" in refused("""{"steps": [{"id": "x", "formula": "audio", "on": "mic.level"}], "record": ["x"], "duration_s": 1}"""))
        // what is computed from it is fine: a frequency, a level
        MeasureEngine(spec("""{"steps": [{"id": "f", "type": "frequency", "input": "audio"},
            {"id": "hz", "formula": "f.hz", "on": "mic.level"}], "record": ["hz", "mic.level"], "duration_s": 1}"""), mic, priv)
        // events on the sound: counts and intervals, no times
        val e = MeasureEngine(spec("""{"steps": [{"id": "z", "type": "events", "input": "audio", "above": 0.5, "below": -0.5}], "duration_s": 1}"""), mic, priv)
        val block = FloatArray(1600) { if ((it / 8) % 2 == 0) 1f else -1f }
        e.feedBlock("audio", 0.0, 1.0 / 16000, block, block.size)
        val z = e.report(false)["steps"]!!.jsonObject["z"]!!.jsonObject
        assertTrue(z["count"]!!.jsonPrimitive.double > 50)
        assertTrue("times" !in z)
    }

    @Test fun aTimerKeepsItsPairsPastTheKeptHistory() {
        val e = MeasureEngine(spec("""{
            "steps": [{"id": "z", "type": "events", "input": "acc.z", "above": 0.5, "below": -0.5},
                      {"id": "lap", "type": "timer", "start": "z", "stop": "z"}],
            "duration_s": 100000
        }"""), inputs)
        // events every 0.02 s alternately 0.005 s and 0.015 s apart: laps of 0.005 s, gaps of 0.015 s
        var t = 0.0
        var n = 0
        while (n < 240_000) {
            e.feed("acc", t, doubleArrayOf(0.0, 0.0, -1.0)); e.feed("acc", t + 0.001, doubleArrayOf(0.0, 0.0, 1.0)) // an event at t + 0.001
            t += if (n % 2 == 0) 0.005 else 0.015
            n++
        }
        val lap = e.report(false)["steps"]!!.jsonObject["lap"]!!.jsonObject
        assertEquals(120_000.0, lap["count"]!!.jsonPrimitive.double)
        assertEquals(0.005, lap["mean"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(0.005, lap["last"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(0.005, lap["max"]!!.jsonPrimitive.double, 1e-6)
    }

    @Suppress("unused")
    private fun JsonObject.d(k: String) = this[k]!!.jsonPrimitive.double
}