package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Remote screen (PROTOCOL.md section 3.11): relays the instrument's web-control screen and taps
 * between the hub and the instrument, for one device link. A port of
 * agent/benchlink_agent/remote_screen.py.
 *
 * Only two addresses are ever opened, both on the instrument: <base>/ws/display (the screen as
 * H.264) and <base>/ws/control (taps). Nothing else of the instrument's web interface is reachable
 * through benchlink. The owner switches it on in the configuration (`remote_screen = true`).
 */
class ScreenRelay(
    /** Candidates for the web control's address, tried in order; the one that serves is kept. */
    baseUrls: List<String>,
    private val scope: CoroutineScope,
    private val sendText: suspend (JsonObject) -> Unit,
    private val sendBytes: suspend (ByteArray) -> Unit,
    maxFrameBytes: Int,
    private val tag: String = "benchlink.screen",
    private val http: OkHttpClient = localClient,
) {
    constructor(
        baseUrl: String, scope: CoroutineScope, sendText: suspend (JsonObject) -> Unit, sendBytes: suspend (ByteArray) -> Unit,
        maxFrameBytes: Int, tag: String = "benchlink.screen", http: OkHttpClient = localClient,
    ) : this(listOf(baseUrl), scope, sendText, sendBytes, maxFrameBytes, tag, http)

    private val bases = baseUrls.map { it.trimEnd('/') }.also { require(it.isNotEmpty()) { "no address for the web control" } }
    /** The address that worked last (first: the preferred one). */
    @Volatile var base = bases[0]; private set
    val maxPayload = maxOf(4096, maxFrameBytes - 1024)
    @Volatile var sid: Int? = null; private set
    private var job: Job? = null
    private var tapJob: Job? = null
    private val taps = ArrayDeque<Pair<String, String>>() // (event, message); guarded by itself
    private val tapSignal = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var control: Conn? = null
    @Volatile private var pictureSince: Long? = null // when the current stream sent its first picture

    // -- from the hub ---------------------------------------------------------------------------
    suspend fun open(sid: Int) {
        close(null)
        this.sid = sid
        job = scope.launch { run(sid) }
        tapJob = scope.launch { sendTaps() }
        Log.i(tag, "remote screen $sid opened")
    }

    suspend fun close(sid: Int?) {
        if (sid != null && sid != this.sid) return
        job?.cancelAndJoin()
        tapJob?.cancelAndJoin()
        job = null
        tapJob = null
        dropInput()
        this.sid?.let { Log.i(tag, "remote screen $it closed") }
        this.sid = null
    }

    /** No input may reach the instrument once a session is over: pending taps go, and the control connection. */
    private fun dropInput() {
        synchronized(taps) { taps.clear() }
        control?.close()
        control = null
    }

    /** Queues a tap; taps reach the instrument one after the other, in order. */
    fun input(sid: Int, event: String, x: Double, y: Double) {
        if (sid != this.sid) return
        val type = EVENT_TYPES[event] ?: return
        val msg = buildJsonObject {
            put("type", type); put("downDelta", null as String?)
            put("clientX", num(x)); put("clientY", num(y))
        }
        synchronized(taps) {
            if (taps.size >= MAX_TAPS) {
                // a press or release must not be lost (the instrument would be left mid-gesture):
                // moves give way, a new move is dropped
                val move = taps.indexOfFirst { it.first == "move" }
                if (event == "move" || move < 0) {
                    Log.w(tag, "remote screen: too many taps waiting; one dropped")
                    return
                }
                taps.removeAt(move)
            }
            taps.addLast(event to Protocol.dumps(msg))
        }
        tapSignal.trySend(Unit)
    }

    /** Input events waiting for the instrument (for tests). */
    fun pendingInput(): List<String> = synchronized(taps) { taps.map { it.second } }

    private fun num(v: Double) = if (v == Math.floor(v) && kotlin.math.abs(v) < 1e15) JsonPrimitive(v.toLong()) else JsonPrimitive(v)

    private suspend fun sendTaps() {
        while (true) {
            val msg = synchronized(taps) { taps.removeFirstOrNull()?.second }
            if (msg == null) {
                tapSignal.receive()
                continue
            }
            Log.d(tag, "remote screen: tap $msg")
            for (attempt in 1..2) {
                try {
                    val c = control ?: open("/ws/control").also { control = it }
                    if (!c.ws.send(msg)) throw IOException("control connection closed")
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) { // refused upgrade, network error, ...: this loop must go on
                    control?.close()
                    control = null
                    if (attempt == 2) Log.w(tag, "remote screen: tap not delivered: ${ScpiClient.reason(e)}")
                }
            }
        }
    }

    // -- the stream -----------------------------------------------------------------------------
    private suspend fun run(sid: Int) {
        var failures = 0
        var reason = "the instrument's screen stream ended"
        while (failures < retries) {
            pictureSince = null
            try {
                stream(sid)
                reason = "the instrument closed its screen stream"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // also a refused upgrade (HTTP error): retry, then tell the hub
                reason = "no connection to the instrument's screen: ${ScpiClient.reason(e)}"
                Log.w(tag, "remote screen: $reason")
            }
            // a stream that delivered pictures for a while starts the count again; time spent on a
            // handshake or waiting for a first picture does not
            val since = pictureSince
            failures = if (since != null && (System.nanoTime() - since) / 1e9 > stableS) 0 else failures + 1
            delay(500L * failures)
        }
        // given up: end the session here as well (the hub sends no screen_close after screen_closed)
        tapJob?.cancelAndJoin()
        tapJob = null
        dropInput()
        this.sid = null
        sendText(buildJsonObject { put("type", "screen_closed"); put("sid", sid); put("reason", reason) })
    }

    private suspend fun stream(sid: Int) {
        val header = byteArrayOf(Protocol.SCREEN_DATA.toByte(), (sid shr 8).toByte(), (sid and 0xFF).toByte())
        val disp = open("/ws/display")
        try {
            disp.ws.send("""{"type":"SET_ENCODER","size":null,"rate":null}""")
            val buf = java.io.ByteArrayOutputStream()
            var last = System.nanoTime()
            var resync = false
            suspend fun flush() {
                if (buf.size() > 0) {
                    sendBytes(header + buf.toByteArray())
                    buf.reset()
                }
                last = System.nanoTime()
            }
            while (true) {
                val waitMs = if (buf.size() > 0) maxOf(10L, FLUSH_MS - (System.nanoTime() - last) / 1_000_000) else 30_000L
                val msg = withTimeoutOrNull(waitMs) { disp.receive() }
                if (msg == null) {
                    if (buf.size() == 0) throw IOException("no picture for 30 s")
                    flush()
                    continue
                }
                when (msg) {
                    is String -> {
                        val info = try { Protocol.json.parseToJsonElement(msg) as? JsonObject } catch (_: Exception) { null }
                        if (info?.str("action") == "init") {
                            flush()
                            sendText(buildJsonObject {
                                put("type", "screen_info"); put("sid", sid)
                                put("width", (info["width"] as? JsonPrimitive)?.intOrNull); put("height", (info["height"] as? JsonPrimitive)?.intOrNull)
                            })
                        }
                    }
                    is ByteArray -> {
                        if (pictureSince == null) pictureSince = System.nanoTime()
                        if (buf.size() + msg.size > maxPayload) flush()
                        if (msg.size > maxPayload) {
                            // dropped: the pictures after it build on it, so wait for the next key picture
                            Log.w(tag, "remote screen: ${msg.size}-byte frame from the instrument is too large to relay; skipped until the next key picture")
                            resync = true
                            continue
                        }
                        if (resync) {
                            if (!hasKeyPicture(msg)) continue
                            resync = false
                        }
                        buf.write(msg)
                        if ((System.nanoTime() - last) / 1_000_000 >= FLUSH_MS) flush()
                    }
                }
            }
        } finally {
            disp.close()
        }
    }

    /** A WebSocket to the instrument; messages (String or ByteArray) arrive in [receive]. */
    private class Conn(val ws: WebSocket, private val rx: Channel<Any>) {
        /** Ends the socket and the channel: a reader thread blocked on a full channel is released too. */
        fun close() {
            ws.cancel()
            rx.cancel()
        }

        suspend fun receive(): Any = try {
            val m = rx.receive()
            if (m is Throwable) throw IOException(ScpiClient.reason(m))
            m
        } catch (_: ClosedReceiveChannelException) {
            throw IOException("the instrument closed the connection")
        }
    }

    /** A WebSocket to [path] on the web control: the address that worked last first, then the others. */
    private suspend fun open(path: String): Conn {
        val errors = mutableListOf<Pair<String, String>>()
        for (b in listOf(base) + bases.filter { it != base }) {
            val c = try {
                connect(b + path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // refused, no WebSocket there, unreachable: try the next one
                errors += b to ScpiClient.reason(e)
                continue
            }
            if (b != base) {
                Log.i(tag, "remote screen: the web control answers at $b")
                base = b
            }
            return c
        }
        throw IOException(if (errors.size == 1) errors[0].second else errors.joinToString("; ") { (b, r) -> "$b: $r" })
    }

    private suspend fun connect(url: String): Conn {
        val opened = CompletableDeferred<Unit>()
        // bounded: a slow hub slows down reading from the instrument instead of filling memory
        val rx = Channel<Any>(64)
        val ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
            override fun onMessage(webSocket: WebSocket, text: String) { rx.trySendBlocking(text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { rx.trySendBlocking(bytes.toByteArray()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { rx.close() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val e = if (response != null && response.code != 101) IOException("the instrument refused: HTTP ${response.code}") else t
                opened.completeExceptionally(e)
                rx.trySend(e)
                rx.close()
            }
        })
        try {
            withTimeout(OPEN_TIMEOUT_MS) { opened.await() }
        } catch (e: TimeoutCancellationException) {
            ws.cancel()
            throw IOException("timed out")
        } catch (e: CancellationException) {
            ws.cancel()
            throw e
        }
        return Conn(ws, rx)
    }

    companion object {
        const val FLUSH_MS = 100L // screen data is sent at most 10 times a second (fewer hub requests)
        @Volatile var retries = 5 // display connections that may fail in a row before the stream is given up
        const val OPEN_TIMEOUT_MS = 10_000L
        const val MAX_TAPS = 200 // input events waiting for the instrument
        @Volatile var stableS = 10.0 // a stream that delivered pictures this long starts the count again
        val EVENT_TYPES = mapOf("down" to "onmousedown", "move" to "onmousemove", "up" to "onmouseup")

        /** The instrument is on this device or the local network: never through a proxy. */
        val localClient: OkHttpClient by lazy {
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .connectTimeout(10, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS).build()
        }

        /** True if H.264 Annex B data holds a key picture (IDR, NAL type 5) or an SPS (type 7). */
        fun hasKeyPicture(data: ByteArray): Boolean {
            var i = 0
            while (i + 3 < data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                    val t = data[i + 3].toInt() and 0x1F
                    if (t == 5 || t == 7) return true
                    i += 3
                } else i++
            }
            return false
        }
    }
}
