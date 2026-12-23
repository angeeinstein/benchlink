package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** One phone device with camera, sensors and microphone (simulated sources). */
class PhoneDriverTest {
    private fun phone(features: List<String>? = null, extra: JsonObject.() -> JsonObject = { this }) =
        DeviceConfig("phone", "k", "phone", buildJsonObject {
            put("options", buildJsonObject {
                put("backend", "sim")
                if (features != null) put("features", JsonArray(features.map { JsonPrimitive(it) }))
                put("microphone", buildJsonObject { put("level", true) })
                put("sensors", buildJsonObject { put("location", false) })
            }.extra())
        })

    private fun names(d: Driver) = d.manifest()["actions"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun everyFeatureInOneManifest() = runBlocking<Unit> {
        val d = Drivers.create(phone())
        val m = d.manifest()
        assertEquals("phone", m["kind"]!!.jsonPrimitive.content)
        val traits = m["traits"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(traits.containsAll(listOf("camera/1", "telemetry/1", "audio/1")), "traits: $traits")
        val n = names(d)
        assertTrue(n.containsAll(listOf("capture", "get_orientation", "zero", "set_watch", "record_audio", "get_info", "emergency_stop")), "actions: $n")
        assertEquals(1, n.count { it == "get_info" }); assertEquals(1, n.count { it == "emergency_stop" })
        // the parts' access levels stay: a picture and a recording only on explicit request
        val acts = m["actions"]!!.jsonArray.associate { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject }
        assertEquals("explicit", acts["capture"]!!["access"]!!.jsonPrimitive.content)
        assertEquals("explicit", acts["record_audio"]!!["access"]!!.jsonPrimitive.content)
        // each feature's actions carry its category (the owner sets access per category); the phone's own don't
        val cat = { n: String -> acts[n]!!["category"]?.jsonPrimitive?.content }
        assertEquals(listOf("camera", "sensors", "microphone", null, null), listOf(cat("capture"), cat("zero"), cat("record_audio"), cat("get_info"), cat("emergency_stop")))
        val channels = m["telemetry"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("sound.level" in channels && channels.any { it.startsWith("tilt") }, "channels: $channels")
        d.close()
    }

    @Test fun getInfoHasASectionPerFeatureAndActionsReachTheirPart() = runBlocking<Unit> {
        val d = Drivers.create(phone())
        d.start()
        val info = d.handle("get_info", null)[0]["data"]!!.jsonObject
        assertEquals(listOf("camera", "sensors", "microphone", "measure"), info["features"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("cameras" in info["camera"]!!.jsonObject && "sample_rates" in info["microphone"]!!.jsonObject, "$info")
        val pic = d.handle("capture", args("{}"))
        assertTrue(pic.any { it["type"]!!.jsonPrimitive.content == "image" })
        delay(300)
        val t = d.readTelemetry()
        assertTrue(t != null && "sound.level" in t && t.keys.any { it.startsWith("tilt") }, "telemetry: $t")
        val stop = d.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content
        assertTrue(stop.startsWith("camera:") && "sensors:" in stop && "microphone:" in stop, stop)
        d.close()
    }

    /** Stop in the phone's notification: what listens ends, with who stopped it; what lights or plays does not. */
    @Test fun somebodyAtThePhoneStopsWhatRecords() = runBlocking<Unit> {
        // a microphone that records until it is stopped, as a real one: the simulated one is done with 20 s in a few ms
        val began = kotlinx.coroutines.CompletableDeferred<Unit>()
        val listening = object : AudioSource by SimAudioSource() {
            override suspend fun record(seconds: Double, rate: Int, shouldStop: () -> Boolean): ShortArray {
                began.complete(Unit)
                val until = System.nanoTime() + (seconds * 1e9).toLong()
                while (!shouldStop() && System.nanoTime() < until) delay(10)
                return ShortArray(rate / 10)
            }
        }
        val whole = Drivers.create(phone()) as PhoneDriver
        val parts = LinkedHashMap(whole.parts).apply { put("microphone", MicrophoneDriver("phone", phone(), listening)) }
        val d = PhoneDriver("phone", phone(), parts, "Some Phone")
        d.start()
        assertEquals(null, d.stopRecording())
        val sound = async(kotlinx.coroutines.Dispatchers.Default) { runCatching { d.handle("record_audio", args("""{"seconds": 20}""")) } }
        kotlinx.coroutines.withTimeout(8000) { began.await() }
        val said = d.stopRecording()
        assertTrue("sound" in said.orEmpty(), said)
        val t = System.nanoTime()
        sound.await().exceptionOrNull()?.let { assertTrue("somebody at the phone" in it.message!!, it.message) }
        assertTrue(System.nanoTime() - t < 5e9, "the recording ends at once")
        d.close()
    }

    /** get_hardware: one section per feature that tells something; an error in one hides no other. */
    @Test fun hardwareOfEveryFeature() = runBlocking<Unit> {
        fun part(name: String, answer: () -> JsonObject?) = object : Driver(name, DeviceConfig(name, "k", name, JsonObject(emptyMap()))) {
            override val vendor = "x"; override val model = "x"; override val kind = name
            override suspend fun hardware() = answer()
        }
        val d = PhoneDriver("phone", phone(), linkedMapOf(
            "camera" to part("camera") { throw IllegalStateException("camera service gone") },
            "sensors" to part("sensors") { args("""{"accel": {"max_rate_hz": 416.7}}""") },
            "microphone" to part("microphone") { null },
        ), "Some Phone")
        val h = d.handle("get_hardware", null)[0]["data"]!!.jsonObject
        assertEquals(args("""{"model": "Some Phone", "camera": {"error": "camera service gone"}, "sensors": {"accel": {"max_rate_hz": 416.7}}}"""), h)
    }

    @Test fun onlyTheListedFeatures() = runBlocking<Unit> {
        val d = Drivers.create(phone(listOf("camera")))
        val n = names(d)
        assertTrue("capture" in n && "record_audio" !in n && "get_orientation" !in n, "actions: $n")
        assertEquals(listOf("camera/1", "measure/1"), d.manifest()["traits"]!!.jsonArray.map { it.jsonPrimitive.content })
        d.close()
    }

    @Test fun eventsOfAFeatureGoOutAsThePhones() = runBlocking<Unit> {
        val d = Drivers.create(phone()) as PhoneDriver
        d.parts.getValue("sensors").emitEvent("out_of_range:tilt.angle", JsonPrimitive(5), "warning")
        assertEquals(listOf("out_of_range:tilt.angle"), d.takeEvents().map { it["name"]!!.jsonPrimitive.content })
        d.close()
    }

    /** STOP only where a shared feature switches something (docs/DEVICE_MODEL.md section 5). */
    @Test fun stopOnlyWithOutputs() = runBlocking<Unit> {
        val quiet = Drivers.create(phone(listOf("sensors", "microphone")))
        assertEquals(JsonPrimitive(false), quiet.manifest()["outputs"], "sensors and a microphone switch nothing")
        assertEquals(false, quiet.outputs)
        quiet.close()
        val loud = Drivers.create(phone(listOf("sensors", "generator")))
        assertEquals(null, loud.manifest()["outputs"], "the sound output switches something: no outputs key, STOP shown")
        assertTrue(loud.outputs)
        loud.close()
    }

    /** A feature whose telemetry fails (here: a microphone without permission). */
    private class Failing(cfg: DeviceConfig) : Driver("phone", cfg) {
        override val vendor = "t"; override val model = "t"; override val kind = "microphone"
        override val telemetryChannels = listOf(buildJsonObject { put("name", "sound.level") })
        init { action(ActionSpec("emergency_stop", "stop", mutating = true)) { "ok" } }
        override suspend fun readTelemetry(): JsonObject? = throw IllegalStateException("no microphone permission")
    }

    @Test fun oneFeatureFailingKeepsTheOthersTelemetry() = runBlocking<Unit> {
        val cfg = phone(listOf("sensors"))
        val sensors = (Drivers.create(cfg) as PhoneDriver).parts.getValue("sensors")
        val d = PhoneDriver("phone", cfg, linkedMapOf("sensors" to sensors, "microphone" to Failing(cfg)))
        d.start()
        delay(300)
        val t = d.readTelemetry()
        assertTrue(t != null && t.keys.any { it.startsWith("tilt") } && "sound.level" !in t, "telemetry: $t")
        d.close()
    }

    @Test fun sensorGroupsAndTheLightFollowTheSwitches() = runBlocking<Unit> {
        val d = Drivers.create(DeviceConfig("p", "k", "phone", buildJsonObject {
            put("options", buildJsonObject {
                put("backend", "sim"); put("features", JsonArray(listOf(JsonPrimitive("sensors"))))
                put("sensors", buildJsonObject { put("sensors", JsonArray(listOf(JsonPrimitive("light"), JsonPrimitive("battery")))) })
            })
        }))
        val ch = d.manifest()["telemetry"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("light", "battery.level", "battery.temp"), ch)
        assertTrue("get_orientation" !in names(d) && "zero" !in names(d))
        d.start(); delay(200)
        assertEquals(setOf("light", "battery.level", "battery.temp"), d.readTelemetry()!!.keys)
        d.close()
        assertFailsWith<ConfigException> {
            Drivers.create(DeviceConfig("p", "k", "sensors", buildJsonObject { put("options", buildJsonObject { put("backend", "sim"); put("sensors", JsonArray(listOf(JsonPrimitive("smell")))) }) }))
        }
    }

    @Test fun theAppsSwitchesMakeTheDevice() = runBlocking<Unit> {
        val file = DeviceConfig("phone", "k", "phone", buildJsonObject { put("options", buildJsonObject { put("backend", "sim") }) })
        // nothing until switched on
        assertEquals(emptySet(), PhoneDriver.initialShare(file))
        assertEquals(listOf("get_info", "emergency_stop"), names(Drivers.create(PhoneDriver.withShare(file, emptySet()))))
        // camera without its light, two sensor groups, the position
        val d = Drivers.create(PhoneDriver.withShare(file, setOf("camera", "sensors.light", "sensors.battery", "location")))
        val m = d.manifest()
        assertEquals(listOf("camera/1", "telemetry/1", "measure/1"), m["traits"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("light", "battery.level", "battery.temp"), m["telemetry"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        d.close()
        // a file from before the switches: its features list is their first state
        assertEquals(setOf("camera", "camera.light", "microphone"), PhoneDriver.initialShare(phone(listOf("camera", "microphone"))))
        assertTrue(PhoneDriver.SHARE_KEYS.filter { it.startsWith("sensors.") }.all { it in PhoneDriver.initialShare(phone(listOf("sensors"))) })
    }

    @Test fun badFeaturesAreRefused() {
        assertFailsWith<ConfigException> { Drivers.create(phone(listOf("camera", "laser"))) }
        // nothing switched on yet (the app's default): online, with only get_info and emergency_stop
        val none = Drivers.create(phone(emptyList()))
        assertEquals(listOf("get_info", "emergency_stop"), names(none))
        assertTrue("shares nothing" in none.manifest()["description"]!!.jsonPrimitive.content)
        // without sources (this JVM) and without backend = "sim": a phone has nothing to offer
        val e = assertFailsWith<ConfigException> {
            Drivers.create(DeviceConfig("p", "k", "phone", buildJsonObject { put("options", buildJsonObject {}) }))
        }
        assertTrue("none of a phone's features" in e.message!!, e.message)
    }

    /** A phone device written by hand with its options (as the setup script takes it), with backend = "sim" added. */
    @Test fun theDashboardsPhoneFileRuns() = runBlocking<Unit> {
        val text = """
            [hub]
            url = "wss://hub.example/device/connect"

            [[device]]
            id = "s24"
            driver = "phone"
            key = "bl_dev_x"

            [device.options]
            features = ["camera", "sensors"]   # what this phone offers: camera, sensors, microphone
            backend = "sim"

            [device.options.camera]
            device = "back"       # back, front, back2, ...: or choose it in the app (Camera section)
            width = 1280
            height = 720

            [device.options.sensors]
            location = true       # true: Claude may ask for the phone's position (GPS), like a picture
        """.trimIndent()
        val dev = Config.parse(text).devices.single()
        assertEquals(mapOf("camera" to "back", "sensors" to "true"),
            PhoneDriver.featuresOf(dev).mapValues { (f, o) -> (o[if (f == "camera") "device" else "location"] as JsonPrimitive).content })
        val d = Drivers.create(dev)
        assertEquals(listOf("camera/1", "telemetry/1", "measure/1"), d.manifest()["traits"]!!.jsonArray.map { it.jsonPrimitive.content })
        d.close()
    }

    @Test fun featuresOfOldAndNewDrivers() {
        assertEquals(setOf("camera", "sensors", "microphone"), PhoneDriver.featuresOf(phone()).keys)
        assertEquals(listOf("sensors"), PhoneDriver.featuresOf(phone(listOf("sensors"))).keys.toList())
        assertEquals("false", PhoneDriver.featuresOf(phone())["sensors"]!!["location"]!!.jsonPrimitive.content)
        val cam = DeviceConfig("c", "k", "camera", buildJsonObject { put("options", buildJsonObject { put("width", 640) }) })
        assertEquals(setOf("camera"), PhoneDriver.featuresOf(cam).keys)
        assertTrue(PhoneDriver.featuresOf(DeviceConfig("s", "k", "rigol_mho", buildJsonObject {})).isEmpty())
    }
}
