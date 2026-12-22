package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The signal output: waveforms, playing in the background, stopping, and a frequency response through a cable. */
class GeneratorDriverTest {
    private fun cfg() = DeviceConfig("gen", "k", "generator", buildJsonObject { put("options", buildJsonObject { put("backend", "sim") }) })
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject
    private val rate = GeneratorDriver.RATE

    private fun mono(stereo: ShortArray, right: Boolean = false) = ShortArray(stereo.size / 2) { stereo[2 * it + if (right) 1 else 0] }

    @Test fun aSineHasItsLevelAtItsFrequencyOnTheChannelAsked() {
        val t = Tone("sine", 0.5, "left", rate, 0.5, { 1000.0 })
        val buf = ShortArray(2 * rate / 2)
        assertEquals(rate / 2, t.fill(buf))
        assertEquals(0.5, Tone.amplitude(mono(buf), 1000, 8000, 1000.0, rate), 0.01)
        assertEquals(0.0, Tone.amplitude(mono(buf), 1000, 8000, 3000.0, rate), 0.01) // nothing elsewhere
        assertTrue(mono(buf, right = true).all { it.toInt() == 0 })
        // the end: no more frames than asked for
        assertEquals(0, t.fill(buf))
    }

    @Test fun aSquareHasOddHarmonicsAndASweepPassesThrough() {
        val sq = ShortArray(2 * rate / 4).also { Tone("square", 0.5, "both", rate, 0.25, { 500.0 }).fill(it) }
        val m = mono(sq)
        assertEquals(4 / Math.PI * 0.5, Tone.amplitude(m, 500, 8000, 500.0, rate), 0.02) // its fundamental
        assertEquals(4 / Math.PI * 0.5 / 3, Tone.amplitude(m, 500, 8000, 1500.0, rate), 0.02) // the third harmonic
        val f = Tone.sweep(100.0, 10000.0, 2.0, log = true)
        assertEquals(1000.0, f(1.0), 1e-6) // half way: the middle on a log scale
        assertEquals(listOf(100.0, 1000.0, 10000.0), Tone.logSpaced(100.0, 10000.0, 3).map { Math.round(it).toDouble() })
    }

    @Test fun playRunsInTheBackgroundUntilStopOrEmergencyStop() = runBlocking<Unit> {
        val sink = SimAudioSink()
        val d = GeneratorDriver("gen", cfg(), sink)
        assertTrue(listOf("play", "sweep", "stop", "get_info", "emergency_stop").all { a -> d.manifest()["actions"]!!.jsonArray.any { it.jsonObject["name"]!!.jsonPrimitive.content == a } })
        assertTrue(d.manifest()["actions"]!!.jsonArray.none { it.jsonObject["name"]!!.jsonPrimitive.content == "frequency_response" }) // no microphone
        val r = d.handle("play", args("""{"frequency_hz": 440, "level": 0.3, "seconds": 30}"""))[0]["data"]!!.jsonObject
        assertTrue(r["playing"]!!.jsonPrimitive.boolean)
        delay(100)
        assertEquals(440.0, d.handle("get_info", null)[0]["data"]!!.jsonObject["playing"]!!.jsonObject["frequency_hz"]!!.jsonPrimitive.double)
        assertEquals("the signal output was stopped", d.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, d.handle("get_info", null)[0]["data"]!!.jsonObject["playing"])
        assertTrue(sink.played.isNotEmpty() && sink.played.size < 2 * rate * 30) // it played, and not to the end
        assertFailsWith<ActionException> { d.handle("play", args("""{"waveform": "sawtooth"}""")) }
        d.handle("sweep", args("""{"from_hz": 100, "to_hz": 1000, "seconds": 5}"""))
        assertTrue(d.handle("stop", null)[0]["data"]!!.jsonObject["stopped"]!!.jsonPrimitive.boolean)
        d.close()
    }

    @Test fun theAnswerSaysWhereTheSoundGoesAndWarns() = runBlocking<Unit> {
        val sink = SimAudioSink()
        val d = GeneratorDriver("gen", cfg(), sink)
        suspend fun play(a: String) = d.handle("play", args(a))[0]["data"]!!.jsonObject
        fun kotlinx.serialization.json.JsonObject.text(k: String) = this[k]!!.jsonPrimitive.content
        sink.connected = "bluetooth"
        play("""{"seconds": 5}""").let { assertEquals("bluetooth", it.text("route")); assertTrue("warning" !in it) }
        assertEquals("bluetooth", d.handle("get_info", null)[0]["data"]!!.jsonObject.text("route"))
        assertEquals("speaker", play("""{"seconds": 5, "output": "speaker"}""").text("route"))
        sink.volume = 0
        assertTrue("volume is 0" in play("""{"seconds": 5}""").text("warning"))
        sink.connected = "remote"; sink.volume = 50
        assertTrue("Android Auto" in play("""{"seconds": 5}""").text("warning"))
        assertFailsWith<ActionException> { play("""{"output": "the moon"}""") }
        d.close()
        // a sound that cannot play is an error now, not only a line in the log
        val broken = object : AudioSink {
            override val backend = "sim"
            override suspend fun play(rate: Int, seconds: Double, output: String, onRoute: (String) -> Unit, fill: (ShortArray) -> Int, shouldStop: () -> Boolean) = throw java.io.IOException("no speaker")
        }
        val e = assertFailsWith<ActionException> { GeneratorDriver("gen", cfg(), broken).handle("play", args("{}")) }
        assertTrue("no speaker" in e.message!!, e.message)
    }

    /** A cable from the output to the microphone input: what was played comes back later and quieter. */
    private class Cable(
        val sink: SimAudioSink,
        val gain: Double,
        val delayS: Double,
        /** Extra gain over the time of the played signal (seconds), e.g. a circuit that blocks the lowest tone. */
        val gainAt: (Double) -> Double = { 1.0 },
        /** White noise added at the input (standard deviation, of full scale). */
        val noise: Double = 0.0,
        seed: Long = 1,
    ) : AudioSource {
        private val rnd = java.util.Random(seed)
        override val backend = "sim"
        override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray {
            val before = sink.played
            while (sink.played === before) delay(20) // the output has finished
            val out = mono(sink.played)
            val shift = (delayS * rate).toInt()
            return ShortArray((seconds * rate).toInt()) { i ->
                val j = i - shift
                val v = (if (j in out.indices) out[j] * gain * gainAt(j.toDouble() / rate) else 0.0) + noise * 32767 * rnd.nextGaussian()
                v.toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        private fun mono(s: ShortArray) = ShortArray(s.size / 2) { s[2 * it] }
    }

    /** A microphone that records until told to stop (and then gives what it has). */
    private class Listening : AudioSource {
        override val backend = "sim"
        override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray {
            val end = System.currentTimeMillis() + (seconds * 1000).toLong()
            while (System.currentTimeMillis() < end && !shouldStop()) delay(10)
            return ShortArray(rate / 10)
        }
    }

    @Test fun anEmergencyStopEndsAFrequencyResponse() = runBlocking<Unit> {
        val d = GeneratorDriver("gen", cfg(), SimAudioSink(), Listening())
        val t0 = System.currentTimeMillis()
        val m = async { runCatching { d.handle("frequency_response", args("""{"points": 40}""")) } }
        delay(300)
        assertEquals("the signal output was stopped", d.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content)
        val r = m.await()
        assertTrue(r.isFailure && "stopped" in (r.exceptionOrNull()?.message ?: ""), r.toString())
        assertTrue(System.currentTimeMillis() - t0 < 5000) // not the whole 13 s
        d.close()
    }

    @Test fun theFrequencyResponseOfAFlatCable() = runBlocking<Unit> {
        val sink = SimAudioSink()
        val d = GeneratorDriver("gen", cfg(), sink, Cable(sink, gain = 0.5, delayS = 0.06))
        val fr = d.manifest()["actions"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "frequency_response" }
        assertEquals("microphone", fr["category"]!!.jsonPrimitive.content) // it records: the microphone's access applies
        assertEquals("explicit", fr["access"]!!.jsonPrimitive.content)
        assertTrue(fr["mutating"]!!.jsonPrimitive.boolean) // it plays: a read-only device refuses it
        val r = d.handle("frequency_response", args("""{"from_hz": 100, "to_hz": 10000, "points": 8, "level": 0.5}"""))[0]["data"]!!.jsonObject
        val pts = r["points"]!!.jsonArray.map { it.jsonObject }
        assertEquals(8, pts.size)
        // flat: every frequency within 1 dB, at 0.5 × 0.5 of full scale (-12 dBFS)
        for (p in pts) {
            assertTrue(abs(p["relative_db"]!!.jsonPrimitive.double) < 1.0, "$p")
            assertEquals(-12.0, p["level_dbfs"]!!.jsonPrimitive.double, 1.0)
        }
        assertEquals(60.0, r["latency_ms"]!!.jsonPrimitive.double, 10.0)
        d.close()
    }

    @Test fun aBlockedFirstToneDoesNotShiftTheOthers() = runBlocking<Unit> {
        val sink = SimAudioSink()
        // the first step (0.75..1.05 s of the signal) comes back 40 dB quieter, as through a high-pass filter
        val d = GeneratorDriver("gen", cfg(), sink, Cable(sink, gain = 0.5, delayS = 0.05, gainAt = { t -> if (t in 0.75..1.05) 0.01 else 1.0 }))
        val r = d.handle("frequency_response", args("""{"from_hz": 100, "to_hz": 10000, "points": 6}"""))[0]["data"]!!.jsonObject
        val levels = r["points"]!!.jsonArray.map { it.jsonObject["level_dbfs"]!!.jsonPrimitive.double }
        assertEquals(-52.0, levels[0], 2.0)
        for (l in levels.drop(1)) assertEquals(-12.0, l, 1.0)
        assertEquals(50.0, r["latency_ms"]!!.jsonPrimitive.double, 10.0)
        d.close()
    }

    @Test fun nothingComingBackIsReportedNotGuessed() = runBlocking<Unit> {
        val sink = SimAudioSink()
        val d = GeneratorDriver("gen", cfg(), sink, Cable(sink, gain = 0.0, delayS = 0.0))
        val r = d.handle("frequency_response", args("""{"points": 3}"""))[0]["data"]!!.jsonObject
        assertEquals(JsonNull, r["latency_ms"])
        assertTrue("not found" in r["warning"]!!.jsonPrimitive.content)
        d.close()
    }

    @Test fun noiseIsNotTakenForTheMarker() = runBlocking<Unit> {
        for (seed in 1L..4L) {
            val sink = SimAudioSink()
            // a quiet signal (-48 dBFS) 15 times above the noise: the latency is found
            val d = GeneratorDriver("gen", cfg(), sink, Cable(sink, gain = 0.25, delayS = 0.05, noise = 0.0003, seed = seed))
            val r = d.handle("frequency_response", args("""{"from_hz": 200, "to_hz": 4000, "points": 3, "level": 0.016}"""))[0]["data"]!!.jsonObject
            assertEquals(50.0, r["latency_ms"]!!.jsonPrimitive.double, 10.0, "seed $seed")
            d.close()
            // only noise: no latency, a warning
            val sink2 = SimAudioSink()
            val d2 = GeneratorDriver("gen", cfg(), sink2, Cable(sink2, gain = 0.0, delayS = 0.0, noise = 0.003, seed = seed))
            val r2 = d2.handle("frequency_response", args("""{"points": 3}"""))[0]["data"]!!.jsonObject
            assertEquals(JsonNull, r2["latency_ms"], "seed $seed")
            d2.close()
        }
    }
}
