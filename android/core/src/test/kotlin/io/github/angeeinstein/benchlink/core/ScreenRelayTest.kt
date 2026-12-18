package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The remote screen relay against a stand-in for the instrument's web control (MockWebServer). */
class ScreenRelayTest {
    private val server = MockWebServer()
    private val taps = CopyOnWriteArrayList<String>()
    private val paths = CopyOnWriteArrayList<String>()
    private var pictures: List<ByteArray> = emptyList()
    private var refuseDisplay = false

    private fun nal(type: Int, body: String) = byteArrayOf(0, 0, 0, 1, (0x60 or type).toByte()) + body.toByteArray()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths += request.path ?: ""
                return when (request.path) {
                    "/ws/display" -> if (refuseDisplay) MockResponse().setResponseCode(403) else MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (!text.contains("SET_ENCODER")) return
                            thread {
                                webSocket.send("""{"action":"init","width":1024,"height":600}""")
                                for (p in pictures) { webSocket.send(p.toByteString()); Thread.sleep(150) }
                            }
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    })
                    "/ws/control" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) { taps += text }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    @AfterTest fun tearDown() {
        runCatching { server.shutdown() } // a cancelled display socket may still be draining
    }

    private class Hub {
        val texts = CopyOnWriteArrayList<JsonObject>()
        val frames = CopyOnWriteArrayList<ByteArray>()
        fun data() = frames.fold(ByteArray(0)) { a, f -> a + f.copyOfRange(3, f.size) }
    }

    private suspend fun until(ms: Long = 5000, cond: () -> Boolean) = withTimeout(ms) { while (!cond()) delay(20) }

    @Test fun streamsPicturesAndTapsThenStops() = runBlocking(Dispatchers.Default) {
        pictures = listOf(nal(7, "sps") + nal(8, "pps") + nal(5, "KEY"), nal(1, "D1"), nal(1, "D2"))
        val hub = Hub()
        val relay = ScreenRelay("ws://${server.hostName}:${server.port}/", this, { hub.texts += it }, { hub.frames += it }, 262144)
        relay.open(0x1234)
        until { String(hub.data()).contains("D2") }
        assertEquals(0x01, hub.frames[0][0].toInt())
        assertEquals(0x12, hub.frames[0][1].toInt())
        assertEquals(0x34, hub.frames[0][2].toInt())
        assertTrue(hub.texts.any { it.str("type") == "screen_info" && it.num("width") == 1024.0 })
        for (e in listOf("down", "move", "up")) relay.input(0x1234, e, 100.0, 200.0)
        relay.input(0x9999, "down", 1.0, 1.0) // another stream: ignored
        relay.input(0x1234, "hover", 1.0, 1.0) // not an event: ignored
        until { taps.size == 3 }
        assertEquals(listOf("onmousedown", "onmousemove", "onmouseup"), taps.map { Protocol.parse(it).str("type") })
        assertEquals("""{"type":"onmousedown","downDelta":null,"clientX":100,"clientY":200}""", taps[0])
        relay.close(0x1234)
        val n = hub.frames.size
        delay(400)
        assertEquals(n, hub.frames.size)
        assertEquals(null, relay.sid)
        assertEquals(setOf("/ws/display", "/ws/control"), paths.toSet()) // nothing else of the instrument
    }

    @Test fun findsTheWebControlAmongSeveralAddresses() = runBlocking(Dispatchers.Default) {
        // nothing listens on the first address; the second is the web control: it is found and kept
        pictures = listOf(nal(7, "sps") + nal(5, "KEY"), nal(1, "D1"))
        val hub = Hub()
        val good = "ws://${server.hostName}:${server.port}"
        val relay = ScreenRelay(listOf("ws://127.0.0.1:9", good), this, { hub.texts += it }, { hub.frames += it }, 262144)
        relay.open(7)
        until { String(hub.data()).contains("D1") }
        assertEquals(good, relay.base)
        relay.input(7, "down", 1.0, 1.0)
        until { taps.size == 1 }
        relay.close(null)
    }

    @Test fun afterADroppedPictureWaitsForAKeyPicture() = runBlocking(Dispatchers.Default) {
        pictures = listOf(nal(1, "A"), nal(1, "B".repeat(6000)), nal(1, "C"), nal(7, "sps") + nal(5, "KEY"), nal(1, "D"))
        val hub = Hub()
        val relay = ScreenRelay("ws://${server.hostName}:${server.port}", this, { hub.texts += it }, { hub.frames += it }, 5000)
        relay.open(3)
        until { String(hub.data()).contains("D") && String(hub.data()).contains("KEY") }
        relay.close(null)
        val data = String(hub.data(), Charsets.ISO_8859_1)
        assertTrue(data.contains("A"))
        assertFalse(data.contains("BBBB"))
        assertFalse(data.contains(String(nal(1, "C"), Charsets.ISO_8859_1)), "a picture after the dropped one must not be relayed")
        assertTrue(ScreenRelay.hasKeyPicture(nal(5, "x")) && !ScreenRelay.hasKeyPicture(nal(1, "x")))
    }

    @Test fun aFullInputQueueKeepsPressesAndReleases() = runBlocking(Dispatchers.Default) {
        refuseDisplay = true
        val relay = ScreenRelay("ws://127.0.0.1:9", this, {}, {}, 262144) // nothing answers: the queue fills
        relay.open(5)
        relay.input(5, "down", 1.0, 1.0)
        repeat(ScreenRelay.MAX_TAPS + 50) { relay.input(5, "move", it.toDouble(), 1.0) }
        relay.input(5, "up", 2.0, 2.0)
        val events = relay.pendingInput().map { Protocol.parse(it).str("type") }
        relay.close(null)
        assertTrue(events.size >= ScreenRelay.MAX_TAPS - 1, "${events.size}")
        assertEquals("onmouseup", events.last())
        assertTrue(events.count { it == "onmousedown" } <= 1)
    }

    @Test fun givingUpEndsInputToo() = runBlocking(Dispatchers.Default) {
        refuseDisplay = true
        val old = ScreenRelay.retries
        ScreenRelay.retries = 1
        try {
            val hub = Hub()
            val relay = ScreenRelay("ws://127.0.0.1:9", this, { hub.texts += it }, { hub.frames += it }, 262144)
            relay.open(4)
            relay.input(4, "down", 1.0, 1.0)
            until(15000) { hub.texts.any { it.str("type") == "screen_closed" } }
            assertEquals(emptyList(), relay.pendingInput())
            assertEquals(null, relay.sid)
            relay.close(null)
        } finally {
            ScreenRelay.retries = old
        }
    }

    @Test fun refusedUpgradeEndsTheStreamAndTapsGoOn() = runBlocking(Dispatchers.Default) {
        refuseDisplay = true
        val old = ScreenRelay.retries
        ScreenRelay.retries = 2
        try {
            val hub = Hub()
            val relay = ScreenRelay("ws://${server.hostName}:${server.port}", this, { hub.texts += it }, { hub.frames += it }, 262144)
            relay.open(8)
            relay.input(8, "down", 1.0, 1.0)
            relay.input(8, "up", 1.0, 1.0)
            until { taps.size == 2 }
            until { hub.texts.any { it.str("type") == "screen_closed" } }
            val closed = hub.texts.first { it.str("type") == "screen_closed" }
            assertEquals(8.0, closed.num("sid"))
            assertTrue("403" in closed.str("reason"), closed.str("reason"))
            relay.close(null)
        } finally {
            ScreenRelay.retries = old
        }
    }
}
