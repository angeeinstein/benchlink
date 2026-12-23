package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64
import java.util.Date
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Session recordings with simulated sensors, position and sound: files, reading, limits, a crash. */
class SessionDriverTest {
    private val dir = File.createTempFile("sessions", "").let { it.delete(); it.mkdirs(); it }
    @AfterTest fun cleanUp() { dir.deleteRecursively() }

    /** The simulated sensors, with a position every 0.1 s that is 0.05 s old. */
    private class Src(private val sim: SimSensorSource = SimSensorSource(), val allowed: Boolean = true) : SensorSource by sim {
        override val hasLocation = true
        @Volatile var tracking = false
        override fun trackLocation(sink: (Long, JsonObject) -> Unit): AutoCloseable {
            if (!allowed) throw java.io.IOException("no permission for the position")
            tracking = true
            val t = Thread {
                try {
                    var i = 0
                    while (true) { sink(50_000_000L, buildJsonObject { put("lat", 1.0 + i++ / 1000.0); put("lon", 2.0); put("provider", "gps") }); Thread.sleep(100) }
                } catch (_: InterruptedException) {}
            }.apply { isDaemon = true; start() }
            return AutoCloseable { tracking = false; t.interrupt() }
        }
    }

    private class Phone(val store: SessionStore, val src: Src = Src(), mic: AudioSource? = SimAudioSource()) {
        val opts = buildJsonObject { put("options", buildJsonObject { put("location", true) }) }
        val lock = MicrophoneLock()
        val sensors = SensorsDriver("p", DeviceConfig("p", "k", "sensors", opts), src)
        val s = SessionDriver("p", DeviceConfig("p", "k", "sessions", opts), store, sensors, mic, lock)
        suspend fun call(a: String, args: String = "{}") = s.handle(a, Json.parseToJsonElement(args))
        suspend fun json(a: String, args: String = "{}") = call(a, args).first { it["type"]!!.jsonPrimitive.content == "json" }["data"]!!.jsonObject
        suspend fun close() { s.close(); sensors.close() }
    }

    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun JsonObject.d(k: String) = this[k]!!.jsonPrimitive.double

    @Test fun recordsTheSignalOfADevice() = runBlocking<Unit> {
        val bt = SimBluetooth()
        val radio = BluetoothDriver("p", DeviceConfig("p", "k", "bluetooth", buildJsonObject {}), bt)
        val s = SessionDriver("p", DeviceConfig("p", "k", "sessions", buildJsonObject {}), SessionStore(dir), null, null, MicrophoneLock(), radio)
        suspend fun json(a: String, args: String = "{}") = s.handle(a, Json.parseToJsonElement(args)).first { it.s("type") == "json" }["data"]!!.jsonObject
        assertEquals("bluetooth", s.actionSpecs().getValue("session_start").uses.getValue("signal"))
        assertFailsWith<ActionException> { json("session_start") } // nothing to record
        assertFailsWith<ActionException> { json("session_start", """{"signal": "kitchen"}""") }
        assertEquals(null, s.running())
        json("session_start", """{"signal": "${SimBluetooth.THERMO}", "name": "range"}""")
        assertEquals(listOf("signal"), s.running()!!.inputs)
        delay(1200)
        assertTrue(json("session_signal")["samples"]!!.jsonPrimitive.int > 10) // while it runs
        val done = json("session_stop")
        assertEquals(0, bt.tracking)
        assertEquals(SimBluetooth.THERMO, done["signal"]!!.jsonObject.s("device"))
        val n = done["signal"]!!.jsonObject["readings"]!!.jsonPrimitive.int
        val lines = File(dir, "${done.s("session")}/signal.csv").readLines()
        assertEquals("t_s,dbm", lines[0])
        assertEquals(n, lines.size - 1)
        val r = json("session_signal", """{"from_s": 0.5, "max_points": 10}""")
        val v = r["channels"]!!.jsonObject["dbm"]!!.jsonObject
        assertTrue(v["mean"]!!.jsonArray.size in 8..10 && v["min"]!!.jsonArray.all { it.jsonPrimitive.double == -62.0 || it.jsonPrimitive.double > -62 }, "$r")
        s.close()
        // without Bluetooth there is no signal to choose
        val plain = Phone(SessionStore(dir))
        assertTrue("signal" !in plain.s.actionSpecs().getValue("session_start").inputSchema.toString() && "session_signal" !in plain.s.actionSpecs())
        plain.close()
    }

    @Test fun recordsEverythingOnOneClock() = runBlocking<Unit> {
        val p = Phone(SessionStore(dir))
        val started = p.json("session_start", """{"name": "bench run", "audio": true, "location": true, "rate_hz": 50}""")
        val id = started.s("session")
        assertEquals("recording", started.s("state"))
        assertFailsWith<ActionException> { p.call("session_start") }
        delay(1000)
        val mark = p.json("session_mark", """{"text": "throttle, \"open\""}""")
        assertTrue(mark.d("t_s") in 0.9..2.0, "$mark")
        // a running session can be read; its files are not complete yet
        assertTrue(p.json("session_sensors", """{"sensor": "acceleration"}""")["samples"]!!.jsonPrimitive.int > 20)
        assertTrue("still being recorded" in assertFailsWith<ActionException> { p.call("session_read", """{"session": "$id", "file": "audio.wav"}""") }.message!!)
        assertFailsWith<ActionException> { p.call("session_delete", """{"session": "$id"}""") }
        delay(1500)
        val done = p.json("session_stop")
        assertEquals(listOf("done", "stopped", "bench run"), listOf(done.s("state"), done.s("ended_by"), done.s("name")))
        val dur = done.d("duration_s")
        assertTrue(dur in 2.4..4.0, "$dur")
        assertTrue(!p.src.tracking && !p.lock.busy, "everything is released")
        assertEquals(listOf("sensors", "audio", "location"), done["inputs"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("acceleration.csv", "audio.wav", "light.csv", "location.csv", "magnetic.csv", "pressure.csv", "rotation.csv", "session.json"),
            done["files"]!!.jsonArray.map { it.jsonObject.s("name") })
        // as many readings as asked for, although the source gives twice that
        assertEquals(50.0, done["sensors"]!!.jsonObject["acceleration"]!!.jsonObject.d("rate_hz"), 8.0)
        assertTrue("problems" !in done && "silenced" !in done, "$done")
        assertTrue(abs(done.d("audio_s") - dur) < 0.4, "sound ${done["audio_s"]} of $dur s")
        val lines = File(dir, "$id/acceleration.csv").readLines()
        assertEquals("t_s,x_m_s2,y_m_s2,z_m_s2", lines[0])
        val times = lines.drop(1).map { it.substringBefore(',').toDouble() }
        assertTrue(times == times.sorted() && times.first() in 0.0..0.5 && times.last() <= dur + 0.05, "${times.first()} ${times.last()} $dur")

        // reading: an overview with stretches, or the readings themselves
        val all = p.json("session_sensors", """{"sensor": "acceleration", "max_points": 10}""")
        val z = all["channels"]!!.jsonObject["z_m_s2"]!!.jsonObject
        assertTrue(z["mean"]!!.jsonArray.size in 8..10 && z["min"]!!.jsonArray[0].jsonPrimitive.double <= z["max"]!!.jsonArray[0].jsonPrimitive.double)
        val part = p.json("session_sensors", """{"sensor": "acceleration", "from_s": 1, "to_s": 1.2}""")
        assertTrue(part["t_s"]!!.jsonArray.all { it.jsonPrimitive.double in 1.0..1.2 } && part["samples"]!!.jsonPrimitive.int == part["t_s"]!!.jsonArray.size, "$part")
        val track = p.json("session_location")["track"]!!.jsonArray
        assertTrue(track.size > 10 && track[0].jsonObject.s("provider") == "gps" && track[0].jsonObject.d("t_s") >= 0)
        assertFailsWith<ActionException> { p.call("session_sensors", """{"sensor": "acceleration", "from_s": 100}""") }

        val sound = p.call("session_audio", """{"from_s": 1, "to_s": 2}""")
        assertEquals(listOf("audio", "json", "image"), sound.map { it.s("type") })
        val sum = sound[1]["data"]!!.jsonObject
        assertEquals(1.0, sum.d("duration_s"), 0.01); assertEquals(1.0, sum.d("from_s"), 0.01)
        assertEquals(1000, sum["loudest"]!!.jsonArray[0].jsonObject["hz"]!!.jsonPrimitive.int)

        // the whole file, piece by piece, is the file
        val f = File(dir, "$id/audio.wav").readBytes()
        val got = java.io.ByteArrayOutputStream()
        while (got.size() < f.size) {
            val r = p.call("session_read", """{"session": "$id", "file": "audio.wav", "offset": ${got.size()}, "length": 40000}""")
            assertEquals(f.size.toLong(), r[1]["data"]!!.jsonObject["size"]!!.jsonPrimitive.long)
            got.write(Base64.getDecoder().decode(r[0].s("data")))
        }
        assertContentEquals(f, got.toByteArray())
        assertEquals(f.size - 44, java.nio.ByteBuffer.wrap(f, 40, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
        for (bad in listOf("../$id/audio.wav", "nothing.txt", "session.json.tmp")) assertFailsWith<ActionException> { p.call("session_read", """{"session": "$id", "file": "$bad"}""") }
        assertFailsWith<ActionException> { p.call("session_read", """{"session": "../x", "file": "session.json"}""") }

        p.call("session_keep", """{"session": "$id"}""")
        assertTrue(p.json("session_list")["sessions"]!!.jsonArray[0].jsonObject["kept"]!!.jsonPrimitive.boolean)
        p.call("session_delete", """{"session": "$id"}""")
        assertTrue(!File(dir, id).exists() && p.json("session_list")["sessions"]!!.jsonArray.isEmpty())
        p.close()
    }

    /** Stop in the phone's notification ends what emergency_stop leaves running. */
    @Test fun somebodyAtThePhoneEndsIt() = runBlocking<Unit> {
        val p = Phone(SessionStore(dir))
        assertEquals(null, p.s.stopRecording())
        p.json("session_start", """{"max_minutes": 5}""")
        delay(300)
        assertEquals("the session recording", p.s.stopRecording())
        assertEquals(null, p.s.running())
        assertEquals("stopped on the phone", p.json("session_info").s("ended_by"))
        p.close()
    }

    @Test fun endsByItselfAndWithTheAgent() = runBlocking<Unit> {
        val p = Phone(SessionStore(dir))
        p.json("session_start", """{"max_minutes": 0.05}""")
        assertTrue("goes on" in p.call("emergency_stop")[0].s("text"))
        delay(3600)
        assertEquals("max_minutes", p.json("session_info").s("ended_by"))
        assertEquals("session_ended", p.s.takeEvents().single().s("name"))
        assertFailsWith<ActionException> { p.call("session_stop") }
        val id = p.json("session_start").s("session")
        p.close()
        val m = SessionStore(dir).meta(id)
        assertEquals(listOf("done", "the app's agent stopped"), listOf(m.s("state"), m.s("ended_by")))
    }

    /** Long sound: only its level over time, which shows where it was loud. */
    @Test fun aLongRangeOfSoundIsAnOverview() = runBlocking<Unit> {
        val store = SessionStore(dir)
        val id = store.create()
        val rate = 8000
        File(dir, "$id/audio.wav").outputStream().buffered().use { o ->
            o.write(SessionStore.wavHeader(0, rate))
            for (i in 0 until 60 * rate) { val v = if (i / rate in 30..34) (if (i % 8 < 4) 8000 else -8000) else 8; o.write(v and 0xff); o.write((v shr 8) and 0xff) }
        }
        SessionStore.finishWav(File(dir, "$id/audio.wav"), rate)
        // the sound began 2 s after the session
        store.writeMeta(id, buildJsonObject { put("state", "done"); put("duration_s", 62.0); put("sample_rate", rate); put("audio_sync", Json.parseToJsonElement("[[8000, 3.0], [480000, 62.0]]")) })
        val p = Phone(store)
        val o = p.call("session_audio")
        assertEquals(1, o.size)
        val d = o[0]["data"]!!.jsonObject
        val level = d["level_db"]!!.jsonArray.map { it.jsonPrimitive.double }
        val loud = level.indices.filter { level[it] > -20 }.map { d.d("from_s") + it * d.d("step_s") }
        assertTrue(loud.first() in 31.7..32.1 && loud.last() in 36.5..37.1, "$loud")
        assertEquals(-12.2, p.json("session_audio", """{"from_s": 32.5, "to_s": 36, "audio": false, "spectrogram": false}""").d("rms_dbfs"), 0.2)
        p.close()
    }

    /** The phone went off in the middle: what was written is kept, complete lines and whole samples only. */
    @Test fun anInterruptedSessionIsRepaired() {
        val store = SessionStore(dir)
        val id = store.create()
        store.writeMeta(id, buildJsonObject { put("state", "recording"); put("sample_rate", 8000); put("duration_s", 1.0) })
        File(dir, "$id/audio.wav").writeBytes(SessionStore.wavHeader(0, 8000) + ByteArray(8001))
        File(dir, "$id/light.csv").writeText("t_s,lx\n0.500000,3.0\n2.250000,4.0\n2.4500")
        File(dir, store.create(Date(0))).resolve("session.json.tmp").writeText("{") // not even begun
        val again = SessionStore(dir)
        assertEquals(listOf(id), again.ids())
        val m = again.meta(id)
        assertTrue(m.s("state") == "done" && m.s("ended_by").startsWith("interrupted") && m.d("duration_s") == 2.25, "$m")
        assertEquals("t_s,lx\n0.500000,3.0\n2.250000,4.0\n", File(dir, "$id/light.csv").readText())
        val wav = File(dir, "$id/audio.wav").readBytes()
        assertEquals(44 + 8000, wav.size)
        assertEquals(8000, java.nio.ByteBuffer.wrap(wav, 40, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int)
    }

    /** The sound began at second 20 (the microphone was busy): its end is where it is on the session's clock. */
    @Test fun repairKeepsWhereTheSoundWas() {
        val store = SessionStore(dir)
        val id = store.create()
        store.writeMeta(id, buildJsonObject { put("state", "recording"); put("sample_rate", 8000); put("duration_s", 58.0); put("audio_sync", Json.parseToJsonElement("[[8000, 21.0], [240000, 50.0]]")) })
        File(dir, "$id/audio.wav").writeBytes(SessionStore.wavHeader(0, 8000) + ByteArray(40 * 8000 * 2))
        assertEquals(60.0, SessionStore(dir).meta(id).d("duration_s"), 0.001)
    }

    @Test fun theSoundsClockRunsEvenlyBetweenItsPoints() {
        // a microphone 1 % slow, then a point that would run backwards (ignored)
        val c = SessionDriver.AudioClock(listOf(1000L to 2.0, 11_000L to 12.1, 11_010L to 12.0, 21_000L to 22.2), 1000)
        assertEquals(listOf(1.0, 2.0, 7.05, 12.1, 23.2), listOf(0L, 1000L, 6000L, 11_000L, 22_000L).map { Math.round(c.time(it) * 1000) / 1000.0 })
        assertEquals(listOf(0L, 6000L, 11_000L, 22_000L), listOf(0.5, 7.05, 12.1, 23.2).map { c.sample(it) })
        val s = (0..2400).map { c.sample(it / 100.0) }
        assertEquals(s.sorted(), s)
        for (n in 0L..22_000L step 777) assertEquals(n, c.sample(c.time(n)))
    }

    @Test fun theOldestGoFirstButNotTheKept() = runBlocking<Unit> {
        var free = 1L shl 40
        val store = SessionStore(dir, maxBytes = 2500) { free }
        val ids = (1..3).map { n -> store.create(Date(n * 100_000L)).also { id -> store.writeMeta(id, buildJsonObject { put("state", "done"); put("kept", n == 1) }); File(dir, "$id/light.csv").writeBytes(ByteArray(1000)) } }
        assertTrue(store.makeRoom())
        assertEquals(listOf(ids[0], ids[2]), store.ids())
        free = 100 // a full phone: sessions may have only half of what is there
        assertTrue(!store.makeRoom())
        assertEquals(listOf(ids[0]), store.ids())
        val p = Phone(store)
        assertTrue("kept" in assertFailsWith<ActionException> { p.call("session_start") }.message!!)
        store.update(ids[0], "kept" to JsonPrimitive(false))
        assertTrue("free storage" in assertFailsWith<ActionException> { p.call("session_start") }.message!!)
        p.close()
    }

    @Test fun offersOnlyWhatThePhoneShares() = runBlocking<Unit> {
        val p = Phone(SessionStore(dir), mic = null)
        val acts = p.s.manifest()["actions"]!!.jsonArray.map { it.jsonObject }.associateBy { it.s("name") }
        assertTrue("session_audio" !in acts && "session_sensors" in acts)
        assertEquals(Json.parseToJsonElement("""{"sensors": "sensors", "location": "location"}"""), acts["session_start"]!!["uses"])
        assertEquals("location", acts["session_location"]!!.s("category"))
        assertEquals(listOf("dashboard", "dashboard"), listOf("session_read", "session_delete").map { acts[it]!!.s("access") })
        assertFailsWith<ActionException> { p.call("session_start", """{"audio": true}""") }
        assertTrue("nothing to record" in assertFailsWith<ActionException> { p.call("session_start", """{"sensors": false}""") }.message!!)
        p.close()
        // a start that fails leaves nothing behind
        val q = Phone(SessionStore(dir), Src(allowed = false))
        assertTrue("permission" in assertFailsWith<ActionException> { q.call("session_start", """{"location": true}""") }.message!!)
        val l = q.json("session_list")
        assertTrue(l["sessions"]!!.jsonArray.isEmpty() && l["recording"] is JsonNull && dir.list()!!.isEmpty())
        q.json("session_start"); q.json("session_stop")
        q.close()
    }

    @Test fun aMicrophoneThatFailsLeavesTheRest() = runBlocking<Unit> {
        val broken = object : AudioSource by SimAudioSource() {
            override suspend fun stream(rate: Int, shouldStop: () -> Boolean, chunk: (ShortArray, Int) -> Unit) { throw ActionException("the microphone is not available") }
        }
        val p = Phone(SessionStore(dir), mic = broken)
        p.json("session_start", """{"audio": true}""")
        delay(300)
        val m = p.json("session_stop")
        assertTrue("not available" in m["problems"]!!.jsonArray[0].jsonPrimitive.content && m["sensors"]!!.jsonObject.isNotEmpty(), "$m")
        p.json("session_start", """{"audio": true, "sensors": false}""")
        delay(300)
        assertTrue(p.json("session_info").s("ended_by").startsWith("error: microphone"))
        p.close()
    }
}
