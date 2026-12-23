package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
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
import java.util.Base64
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The microphone driver with the simulated sound: WAV, summary, spectrogram, access, level telemetry. */
class MicrophoneDriverTest {
    private fun cfg(vararg opts: Pair<String, Any>) = DeviceConfig("mic", "k", "microphone", buildJsonObject {
        put("options", buildJsonObject {
            for ((k, v) in opts) when (v) { is Boolean -> put(k, v); is Int -> put(k, v); else -> put(k, v.toString()) }
        })
    })
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun recordingGivesWavSummaryAndSpectrogram() = runBlocking<Unit> {
        val drv = MicrophoneDriver("mic", cfg(), SimAudioSource(1000.0))
        val spec = drv.manifest()["actions"]!!.jsonArray.map { it.jsonObject }.first { it["name"]!!.jsonPrimitive.content == "record_audio" }
        assertEquals("explicit", spec["access"]!!.jsonPrimitive.content)
        assertEquals("normal", spec["access_min"]!!.jsonPrimitive.content)
        assertEquals(listOf("audio/1"), drv.manifest()["traits"]!!.jsonArray.map { it.jsonPrimitive.content })

        val out = drv.handle("record_audio", args("""{"seconds": 2}"""))
        assertEquals(listOf("audio", "json", "image"), out.map { it["type"]!!.jsonPrimitive.content })
        val wav = Base64.getDecoder().decode(out[0]["data"]!!.jsonPrimitive.content)
        assertEquals("RIFF", String(wav, 0, 4)); assertEquals("WAVE", String(wav, 8, 4))
        assertEquals(44 + 2 * 32000, wav.size) // 2 s at 16 kHz, 16 bit
        val s = out[1]["data"]!!.jsonObject
        assertEquals(16000, s["sample_rate"]!!.jsonPrimitive.int)
        assertEquals(2.0, s["duration_s"]!!.jsonPrimitive.double, 0.001)
        val loudest = s["loudest"]!!.jsonArray[0].jsonObject
        assertEquals(1000, loudest["hz"]!!.jsonPrimitive.int, "loudest frequency: $loudest")
        // the beeps: 0.2 s of 1 kHz every 0.5 s, four of them in 2 s
        val tones = s["tones"]!!.jsonArray.map { it.jsonObject }
        assertEquals(4, tones.size, "tones: $tones")
        for ((i, t) in tones.withIndex()) {
            assertEquals(i * 0.5, t["start_s"]!!.jsonPrimitive.double, 0.03)
            assertEquals(0.2, t["end_s"]!!.jsonPrimitive.double - t["start_s"]!!.jsonPrimitive.double, 0.04)
            assertEquals(1000.0, t["hz"]!!.jsonPrimitive.double, 20.0)
        }
        assertEquals(s["level_db"]!!.jsonArray.size, s["freq_hz"]!!.jsonArray.size)
        assertTrue(s["level_db"]!!.jsonArray.size in 50..400)
        val png = Base64.getDecoder().decode(out[2]["data"]!!.jsonPrimitive.content)
        assertEquals("image/png", Protocol.sniffImageMime(png))
        val (w, h) = CameraDriver.imageSize(png)!!
        assertTrue(w >= 200 && h == 200, "spectrogram $w x $h")
    }

    /** Only the rates this phone's microphone has are offered; the default is the nearest of them. */
    @Test fun offersThePhonesOwnSampleRates() = runBlocking<Unit> {
        val drv = MicrophoneDriver("mic", cfg(), object : AudioSource by SimAudioSource() { override fun supportsRate(rate: Int) = rate >= 44100 })
        val info = drv.handle("get_info", null)[0]["data"]!!.jsonObject
        assertEquals(listOf(44100, 48000), info["sample_rates"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(44100, info["default_sample_rate"]!!.jsonPrimitive.int)
        assertFailsWith<ActionException> { drv.handle("record_audio", args("""{"sample_rate": 16000}""")) }
        assertTrue("check_stereo" !in drv.manifest()["actions"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
    }

    /** check_stereo tells real stereo from one microphone on both channels, and one input's error hides no other. */
    @Test fun checkStereoComparesTheChannels() = runBlocking<Unit> {
        val noise = java.util.Random(1).let { r -> ShortArray(48100) { (r.nextGaussian() * 3000).toInt().toShort() } }
        val src = object : AudioSource by SimAudioSource() {
            override val stereoInputs = listOf("two", "same", "half", "none", "broken")
            override suspend fun recordStereo(input: String, seconds: Double, rate: Int, shouldStop: () -> Boolean) = ShortArray(2 * 48000) { i ->
                val n = i / 2; val left = i % 2 == 0
                when (input) {
                    "two" -> noise[if (left) n + 20 else n] // the right one hears it 20 samples later
                    "same" -> noise[n]
                    "half" -> if (left) noise[n] else 0
                    "none" -> 0
                    else -> throw IllegalStateException("no such input")
                }
            }
        }
        val drv = MicrophoneDriver("mic", cfg(), src)
        val spec = drv.manifest()["actions"]!!.jsonArray.map { it.jsonObject }.first { it["name"]!!.jsonPrimitive.content == "check_stereo" }
        assertEquals("explicit", spec["access"]!!.jsonPrimitive.content)
        val r = drv.handle("check_stereo", null)[0]["data"]!!.jsonObject["inputs"]!!.jsonObject
        fun verdict(k: String) = r[k]!!.jsonObject["verdict"]!!.jsonPrimitive.content
        assertEquals(listOf("two different channels", "the same sound on both channels", "one channel is silent", "silence"), listOf("two", "same", "half", "none").map(::verdict))
        assertEquals(417, r["two"]!!.jsonObject["delay_us"]!!.jsonPrimitive.int) // 20 / 48000 s
        assertTrue(r["two"]!!.jsonObject["alike"]!!.jsonPrimitive.double > 0.99)
        assertEquals("no such input", r["broken"]!!.jsonObject["error"]!!.jsonPrimitive.content)
    }

    /** Two channels: the input is found by listening, the file is stereo, and the summary says what differs. */
    @Test fun recordsTwoChannelsWhereThePhoneHasThem() = runBlocking<Unit> {
        val noise = java.util.Random(2).let { r -> ShortArray(48100 * 3) { (r.nextGaussian() * 3000).toInt().toShort() } }
        val asked = mutableListOf<String>()
        fun phone(vararg inputs: String) = object : AudioSource by SimAudioSource() {
            override val stereoInputs = inputs.toList()
            override suspend fun recordStereo(input: String, seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray {
                asked += input
                if (input == "broken") throw IllegalStateException("no such input")
                return ShortArray(2 * (seconds * rate).toInt()) { i ->
                    val n = i / 2
                    if (i % 2 == 0) (noise[n + 20] / 2).toShort() else if (input == "two") noise[n] else (noise[n + 20] / 2).toShort()
                }
            }
        }
        val drv = MicrophoneDriver("mic", cfg(), phone("broken", "same", "two"))
        val out = drv.handle("record_audio", args("""{"seconds": 1, "channels": 2, "sample_rate": 48000}"""))
        assertEquals(listOf("broken", "same", "two", "two"), asked)
        val wav = java.util.Base64.getDecoder().decode(out[0]["data"]!!.jsonPrimitive.content)
        fun le(at: Int, n: Int) = (0 until n).sumOf { (wav[at + it].toInt() and 0xff) shl (8 * it) }
        assertEquals(listOf(2, 48000, 192000, 4, 16, 192000), listOf(le(22, 2), le(24, 4), le(28, 4), le(32, 2), le(34, 2), le(40, 4)))
        assertEquals(44 + 192000, wav.size)
        val s = out[1]["data"]!!.jsonObject
        assertEquals("two", s["input"]!!.jsonPrimitive.content)
        assertEquals(1.0, s["duration_s"]!!.jsonPrimitive.double)
        val st = s["stereo"]!!.jsonObject
        assertEquals("two different channels", st["verdict"]!!.jsonPrimitive.content)
        assertEquals(417, st["delay_us"]!!.jsonPrimitive.int)
        // the summary is the louder channel's
        assertEquals(st["right_dbfs"]!!.jsonPrimitive.double, s["rms_dbfs"]!!.jsonPrimitive.double, 0.1)
        // known now: no listening first
        asked.clear()
        drv.handle("record_audio", args("""{"seconds": 0.5, "channels": 2}"""))
        assertEquals(listOf("two"), asked)
        // one microphone on both channels is said
        val same = MicrophoneDriver("mic", cfg(), phone("same")).handle("record_audio", args("""{"seconds": 0.5, "channels": 2}"""))[1]["data"]!!.jsonObject
        assertEquals("the same sound on both channels", same["stereo"]!!.jsonObject["verdict"]!!.jsonPrimitive.content)
        // too large for an AI agent's answer, and an input without two channels
        assertFailsWith<ActionException> { drv.handle("record_audio", args("""{"seconds": 30, "channels": 2, "sample_rate": 48000}""")) }
        assertFailsWith<ActionException> { drv.handle("record_audio", args("""{"input": "two"}""")) }
        // a microphone with one channel does not offer it
        assertTrue("channels" !in MicrophoneDriver("mic", cfg(), SimAudioSource()).manifest().toString())
        assertFailsWith<ActionException> { MicrophoneDriver("mic", cfg(), SimAudioSource()).handle("record_audio", args("""{"channels": 2}""")) }
    }

    @Test fun audioAndPictureCanBeLeftOut() = runBlocking<Unit> {
        val drv = MicrophoneDriver("mic", cfg(), SimAudioSource())
        val out = drv.handle("record_audio", args("""{"seconds": 0.5, "audio": false, "spectrogram": false, "sample_rate": 8000}"""))
        assertEquals(listOf("json"), out.map { it["type"]!!.jsonPrimitive.content })
        assertEquals(8000, out[0]["data"]!!.jsonObject["sample_rate"]!!.jsonPrimitive.int)
        assertFailsWith<ActionException> { drv.handle("record_audio", args("""{"sample_rate": 12345}""")) }
    }

    @Test fun digitalSilenceIsReportedWithItsTimes() = runBlocking<Unit> {
        val rate = 16000
        fun noise(i: Int) = (1 + i % 50).toShort()
        // zeros from 1 to 2.5 s, and 0.1 s at the start, which some phones give and does not count
        val s = ShortArray(3 * rate) { i -> if (i < rate / 10 || i in rate until rate * 5 / 2) 0 else noise(i) }
        val r = MicrophoneDriver.analyze(s, rate)
        assertEquals("[[1.0,2.5]]", r["silent_ranges_s"].toString())
        assertTrue("silenced" !in MicrophoneDriver.analyze(ShortArray(rate) { noise(it) }, rate))
        // Android says so itself, also where the recording is not zeros throughout
        val call = object : AudioSource {
            override val backend = "android"
            override val silenced = true
            override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean) = ShortArray((seconds * rate).toInt())
        }
        val drv = MicrophoneDriver("mic", cfg("level" to true), call)
        val got = drv.handle("record_audio", args("""{"seconds": 1, "audio": false, "spectrogram": false}"""))[0]["data"]!!.jsonObject
        assertTrue("phone call" in got["silenced_note"]!!.jsonPrimitive.content)
        // the level is unknown then, not -120 dBFS
        assertTrue(drv.readTelemetry()!!.values.all { it is kotlinx.serialization.json.JsonNull })
    }

    @Test fun spectrumFindsASine() {
        val rate = 16000
        val s = ShortArray(rate) { (16000 * sin(2 * PI * 440.0 * it / rate)).toInt().toShort() }
        assertEquals(440.0, Spectrum.loudestFrequency(s, rate)!!, 5.0)
        assertEquals(440.0, Spectrum.peaks(s, rate, 1)[0].first, 16.0)
        assertEquals(null, Spectrum.loudestFrequency(ShortArray(2048), rate)) // silence
        val summary = MicrophoneDriver.analyze(ShortArray(1600), rate)
        assertTrue("warning" in summary, "silence is pointed out: $summary")
    }

    @Test fun tonesAreFoundInAMixedSound() {
        // beeps of 1 kHz in the first second, a sweep in the second, a 120 Hz hum (with its 240 Hz harmonic) in the third, over noise
        val rate = 16000
        val rnd = java.util.Random(2)
        var ph = 0.0
        val s = ShortArray(rate * 3) { i ->
            val t = i.toDouble() / rate
            val beep = if (t < 1.0 && (t % 0.25) < 0.1) 0.4 * sin(2 * PI * 1000 * t) else 0.0
            ph += 2 * PI * (300 + 2700 * (t - 1.0).coerceIn(0.0, 1.0)) / rate
            val sweep = if (t in 1.0..2.0) 0.3 * sin(ph) else 0.0
            val hum = if (t > 2.0) 0.2 * sin(2 * PI * 120 * t) + 0.1 * sin(2 * PI * 240 * t) else 0.0
            ((beep + sweep + hum + 0.01 * rnd.nextGaussian()) * 32767).toInt().coerceIn(-32767, 32767).toShort()
        }
        val tones = MicrophoneDriver.analyze(s, rate)["tones"]!!.jsonArray.map { it.jsonObject }
        val beeps = tones.filter { it["hz"]!!.jsonPrimitive.int in 980..1020 }
        assertEquals(4, beeps.size, "tones: $tones")
        for ((i, t) in beeps.withIndex()) assertEquals(i * 0.25, t["start_s"]!!.jsonPrimitive.double, 0.03)
        val hum = tones.filter { it["start_s"]!!.jsonPrimitive.double >= 1.95 }
        assertTrue(hum.isNotEmpty() && hum.all { it["hz"]!!.jsonPrimitive.int in 110..130 } && hum.last()["end_s"]!!.jsonPrimitive.double > 2.9, "hum: $hum")
        // noise alone: no tone
        val noise = ShortArray(rate) { (300 * rnd.nextGaussian()).toInt().toShort() }
        assertEquals(null, Spectrum.tone(noise, rate))
        assertTrue(MicrophoneDriver.analyze(noise, rate)["tones"]!!.jsonArray.isEmpty())
    }

    @Test fun levelTelemetryIsOptIn() = runBlocking<Unit> {
        assertTrue(MicrophoneDriver("mic", cfg(), SimAudioSource()).telemetryChannels.isEmpty())
        val drv = MicrophoneDriver("mic", cfg("level" to true), SimAudioSource())
        assertEquals(listOf("sound.level", "sound.peak", "sound.freq"), drv.telemetryChannels.map { it["name"]!!.jsonPrimitive.content })
        assertTrue("telemetry/1" in drv.traits)
        val t = drv.readTelemetry()!!
        assertTrue(t["sound.peak"]!!.jsonPrimitive.double <= 0.0)
    }

    @Test fun emergencyStopEndsARecording() = runBlocking<Unit> {
        val drv = MicrophoneDriver("mic", cfg(), SimAudioSource())
        assertTrue((drv.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content).startsWith("nothing to stop"))
        // a slow source: the recording takes its time, emergency_stop ends it early
        val slow = object : AudioSource {
            override val backend = "android"
            override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray {
                var n = 0
                while (n < seconds * rate && !shouldStop()) { delay(10); n += rate / 100 }
                return ShortArray(n) { (1000 * sin(it * 0.3)).toInt().toShort() }
            }
        }
        val d2 = MicrophoneDriver("mic", cfg(), slow)
        val rec = async { d2.handle("record_audio", args("""{"seconds": 20, "audio": false, "spectrogram": false}""")) }
        delay(300)
        assertEquals("recording stopped", d2.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content)
        val s = rec.await()[0]["data"]!!.jsonObject
        assertTrue(s["duration_s"]!!.jsonPrimitive.double < 5, "stopped early: $s")
        assertEquals("true", s["stopped"]!!.jsonPrimitive.content)
    }

    @Test fun emergencyStopAlsoEndsARecordingWaitingForTheMicrophone() = runBlocking<Unit> {
        // level telemetry holds the microphone for a moment; a recording waits for it meanwhile
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val src = object : AudioSource {
            override val backend = "android"
            var recorded = 0
            override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray {
                if (seconds == MicrophoneDriver.LEVEL_WINDOW_S) { gate.await(); return ShortArray(1600) }
                recorded++
                return ShortArray((seconds * rate).toInt())
            }
        }
        val drv = MicrophoneDriver("mic", cfg("level" to true), src)
        val level = async { drv.readTelemetry() }
        delay(50)
        val rec = async { runCatching { drv.handle("record_audio", args("""{"seconds": 1, "audio": false, "spectrogram": false}""")) } }
        delay(50)
        assertEquals("recording stopped", drv.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content)
        gate.complete(Unit)
        level.await()
        val e = rec.await().exceptionOrNull()
        assertTrue(e is ActionException && "emergency stop" in e.message!!, e.toString())
        assertEquals(0, src.recorded)
        assertTrue(drv.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content.startsWith("nothing to stop"))
    }

    @Test fun theAppFactoryKnowsTheMicrophone() {
        val d = Drivers.create(DeviceConfig("mic", "k", "microphone", buildJsonObject { put("options", buildJsonObject { put("backend", "sim") }) }))
        assertEquals("microphone", d.kind)
        val e = assertFailsWith<ConfigException> { Drivers.create(DeviceConfig("mic", "k", "microphone", buildJsonObject {})) }
        assertTrue("no microphone" in e.message!!)
    }

    private fun JsonObject.has(k: String) = k in this
}
