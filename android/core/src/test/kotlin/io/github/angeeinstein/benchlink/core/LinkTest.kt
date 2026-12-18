package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** DeviceLink against a scripted hub (MockWebServer). */
class LinkTest {
    private class TestDriver(cfg: DeviceConfig) : Driver(cfg.id, cfg) {
        override val vendor = "test"
        override val model = "test"
        override val kind = "generic"
        override val telemetryChannels = listOf(buildJsonObject { put("name", "v"); put("unit", "V") })
        override val defaultTelemetryPeriodS = 0.1
        var stopped = false

        init {
            action(ActionSpec("echo", "echo", Protocol.parse("""{"type":"object","properties":{"s":{"type":"string"}},"required":["s"]}"""))) { it.str("s") }
            action(ActionSpec("big", "big")) { "y".repeat(300_000) }
            action(ActionSpec("slow", "slow")) { delay(10_000); "never" }
            action(ActionSpec("crash", "crash")) { error("boom") }
            // an Error, as on the MHO934 with an API its Android lacked: must not end the agent
            action(ActionSpec("crash_error", "crash_error")) { throw NoSuchMethodError("Matcher.start(String)") }
            action(ActionSpec("emergency_stop", "stop", mutating = true)) { stopped = true; "stopped" }
        }

        override suspend fun readTelemetry() = buildJsonObject { put("v", 1.5) }
    }

    /** The hub side: frames from the device arrive in [rx]. */
    private class Hub : WebSocketListener() {
        val rx = LinkedBlockingQueue<String>()
        @Volatile lateinit var ws: WebSocket
        @Volatile var auth: String? = null

        override fun onOpen(webSocket: WebSocket, response: Response) { ws = webSocket }
        override fun onMessage(webSocket: WebSocket, text: String) { rx += text }

        fun next(type: String? = null, timeoutS: Long = 5): JsonObject {
            while (true) {
                val f = rx.poll(timeoutS, TimeUnit.SECONDS) ?: error("no ${type ?: "frame"} from the device")
                val m = Protocol.parse(f)
                if (m.str("type") == "ping" && type != "ping") continue
                if (m.str("type") == "telemetry" && type != "telemetry") continue
                if (type == null || m.str("type") == type) return m
            }
        }

        fun send(json: String) = ws.send(json)
    }

    private val server = MockWebServer()

    @AfterTest fun tearDown() = server.shutdown()

    private fun config() = Config.parse("""
        [hub]
        url = "ws://${server.hostName}:${server.port}"
        [[device]]
        id = "dev1"
        driver = "test"
        key = "secret"
    """.trimIndent())

    @Test fun servesRequestsAndReconnectsAfterReplaced() = runBlocking(Dispatchers.Default) {
        val hub = Hub()
        val hub2 = Hub()
        server.enqueue(MockResponse().withWebSocketUpgrade(hub))
        server.enqueue(MockResponse().withWebSocketUpgrade(hub2))
        val cfg = config()
        val driver = TestDriver(cfg.devices[0])
        val link = DeviceLink(cfg, cfg.devices[0], driver)
        val job = launch { link.run() }
        try {
            val hello = hub.next("hello")
            assertEquals("Bearer secret", server.takeRequest().getHeader("Authorization"))
            assertEquals("dev1", hello.str("device_id"))
            assertEquals(listOf("echo", "big", "slow", "crash", "crash_error", "emergency_stop"),
                hello["manifest"]!!.jsonObject["actions"]!!.jsonArray.map { it.jsonObject.str("name") })
            hub.send("""{"type":"welcome","features":["telemetry"],"telemetry_interval_s":0.5,"ping_interval_s":0.3,"chunk_bytes":49152,"max_frame_bytes":262144}""")
            withTimeout(5000) { while (!link.connected) delay(10) }

            hub.send("""{"type":"request","id":"r1","action":"echo","args":{"s":"hi"}}""")
            var r = hub.next("response")
            assertEquals("r1", r.str("id")); assertEquals(true, r.bool("ok"))
            assertEquals("hi", r["content"]!!.jsonArray[0].jsonObject.str("text"))

            hub.send("""{"type":"request","id":"r2","action":"echo","args":{}}""")
            r = hub.next("response")
            assertEquals(false, r.bool("ok")); assertTrue(r.str("error").contains("missing required argument"))

            hub.send("""{"type":"request","id":"r3","action":"crash"}""")
            assertTrue(hub.next("response").str("error").startsWith("internal error"))
            hub.send("""{"type":"request","id":"r3b","action":"crash_error"}""")
            val err = hub.next("response")
            assertEquals("r3b", err.str("id"))
            assertTrue(err.str("error").startsWith("internal error: NoSuchMethodError"), err.str("error"))

            hub.send("""{"type":"request","id":"r4","action":"big"}""")
            r = hub.next("response")
            val n = r["chunks"]!!.jsonPrimitive.int
            val chunks = (0 until n).map { hub.next("chunk") }
            assertEquals((0 until n).toList(), chunks.map { it["seq"]!!.jsonPrimitive.int })

            // a cancelled request sends nothing; the queue goes on
            hub.send("""{"type":"request","id":"r5","action":"slow"}""")
            hub.send("""{"type":"request","id":"r6","action":"slow"}""")
            hub.send("""{"type":"request","id":"r7","action":"echo","args":{"s":"after"}}""")
            delay(100)
            hub.send("""{"type":"cancel","id":"r6","reason":"test"}""") // still queued
            hub.send("""{"type":"cancel","id":"r5","reason":"test"}""") // running
            // emergency stop bypasses the queue
            hub.send("""{"type":"request","id":"r8","action":"emergency_stop"}""")
            val got = listOf(hub.next("response"), hub.next("response")).map { it.str("id") }.toSet()
            assertEquals(setOf("r7", "r8"), got)
            assertTrue(driver.stopped)

            hub.send("""{"type":"ping"}""")
            hub.next("pong")
            hub.send("""{"type":"what"}""")
            assertEquals("unknown_type", hub.next("error").str("code"))
            hub.send("""{"type":"screen_open","sid":7}""")
            assertEquals(7, hub.next("screen_closed")["sid"]!!.jsonPrimitive.int)

            driver.emitEvent("hello", JsonPrimitive(1), "warning")
            assertEquals("warning", hub.next("event").str("level"))
            val t = hub.next("telemetry")
            assertTrue("samples" in t || "values" in t)
            hub.next("ping")

            // replaced: the link reconnects (slowly, after 4409) and connects to the second hub
            hub.ws.close(Protocol.CLOSE_REPLACED, "replaced")
            // the close code is recorded just before the status: wait for both
            withTimeout(5000) { while (link.lastCloseCode != Protocol.CLOSE_REPLACED || !link.status.startsWith("offline: ")) delay(10) }
            assertTrue("replaced" in link.status, link.status)
        } finally {
            link.stop()
            job.cancel()
        }
    }

    @Test fun liveValuesWhileAPageWatches() = runBlocking(Dispatchers.Default) {
        val hub = Hub()
        server.enqueue(MockResponse().withWebSocketUpgrade(hub))
        val cfg = config()
        val link = DeviceLink(cfg, cfg.devices[0], TestDriver(cfg.devices[0]))
        val job = launch { link.run() }
        try {
            val hello = hub.next("hello")
            assertEquals(listOf("telemetry_live"), hello["features"]!!.jsonArray.map { it.jsonPrimitive.content })
            hub.send("""{"type":"welcome","features":["telemetry","telemetry_live"],"telemetry_interval_s":5,"ping_interval_s":5,"chunk_bytes":49152,"max_frame_bytes":262144}""")
            withTimeout(5000) { while (!link.connected) delay(10) }
            hub.send("""{"type":"telemetry_live","on":true,"period_s":0.1,"for_s":60}""")
            // each sample on its own, not one batch per 5 s (the first message takes the samples so far)
            hub.next("telemetry", 2)
            repeat(4) { assertTrue("values" in hub.next("telemetry", 2)) }
            hub.send("""{"type":"telemetry_live","on":false}""")
            delay(300)
            hub.rx.clear()
            delay(1000)
            assertTrue(hub.rx.none { Protocol.parse(it).str("type") == "telemetry" }, "telemetry after live values ended: ${hub.rx}")
        } finally {
            hub.ws.close(1000, "bye")
            link.stop(); job.cancel()
        }
    }

    @Test fun refusedUpgradeIsReportedAsUnauthorized() = runBlocking(Dispatchers.Default) {
        server.enqueue(MockResponse().setResponseCode(401))
        val cfg = config()
        val link = DeviceLink(cfg, cfg.devices[0], TestDriver(cfg.devices[0]))
        val job = launch { link.run() }
        try {
            withTimeout(5000) { while (!link.status.startsWith("offline")) delay(10) }
            assertEquals(Protocol.CLOSE_UNAUTHORIZED, link.lastCloseCode)
            assertTrue("key rejected" in link.status && "New key" in link.status, link.status)
        } finally {
            link.stop(); job.cancel()
        }
    }

    @Test fun refusalsSayWhatToDo() {
        assertTrue("does not match the key" in DeviceLink.helloRefused("unauthorized", "device_id does not match the key or URL", "device1"))
        assertEquals(DeviceLink.KEY_REJECTED, DeviceLink.helloRefused("unauthorized", "unknown or revoked key", "x"))
        assertEquals("hub refused the device: too many", DeviceLink.helloRefused("busy", "too many", "x"))
        assertTrue("cannot find the hub 'nowhere.invalid'" in DeviceLink.connectFailure(java.net.UnknownHostException("nowhere.invalid"), "wss://nowhere.invalid/device/connect"))
    }
}
