package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** The core's own version string (the CLI on a PC); the app passes its release version instead. */
const val AGENT_VERSION = "benchlink-core/0.1.0"

/**
 * One WebSocket connection to the hub for one device (protocol v1): a port of
 * agent/benchlink_agent/link.py on OkHttp. [run] reconnects with backoff until [stop].
 */
class DeviceLink(
    private val cfg: Config,
    private val dev: DeviceConfig,
    val driver: Driver,
    private val http: OkHttpClient = defaultClient,
    private val agentVersion: String = AGENT_VERSION,
    /** Where requests are listed for the device's own activity page. */
    private val activity: ActivityLog = ActivityLog.shared,
) {
    private val tag = "benchlink.${dev.id}.link"
    private val stopSignal = CompletableDeferred<Unit>()
    @Volatile private var ws: WebSocket? = null

    var chunkBytes = Protocol.DEFAULT_CHUNK_BYTES; private set
    var maxFrameBytes = Protocol.DEFAULT_MAX_FRAME_BYTES; private set
    var pingIntervalS = Protocol.DEFAULT_PING_INTERVAL_S; private set
    var offlineAfterS = Protocol.DEFAULT_OFFLINE_AFTER_S; private set
    var telemetryIntervalS = DEFAULT_TELEMETRY_INTERVAL_S; private set
    var features: Set<String> = emptySet(); private set
    @Volatile var lastCloseCode: Int? = null; private set
    /** Human-readable state for user interfaces. */
    @Volatile var status = "starting"; private set
    @Volatile var connected = false; private set
    /** Called whenever [status] changes (from the link's coroutine). */
    var onStatus: (DeviceLink) -> Unit = {}

    val deviceId get() = dev.id

    private fun setStatus(s: String, isConnected: Boolean = false) {
        status = s
        connected = isConnected
        onStatus(this)
    }

    private sealed interface Incoming {
        data class Text(val text: String) : Incoming
        data class Closed(val code: Int?, val reason: String) : Incoming
        data class Failed(val error: Throwable, val httpStatus: Int?) : Incoming
    }

    /** Why the hub refused the last hello (shown in the status). */
    @Volatile private var hubError = ""

    private class Session(val ws: WebSocket, val incoming: Channel<Incoming>) {
        @Volatile var closeCode: Int? = null
        @Volatile var closeReason = ""
    }

    suspend fun run() {
        var attempt = 0
        val manifest = driver.manifest()
        while (!stopSignal.isCompleted) {
            val started = System.nanoTime()
            setStatus("connecting")
            val (closeCode, welcomed, reason) = try {
                session(manifest)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(tag, "connection failed: ${ScpiClient.reason(e)}")
                Triple(null, false, "connection failed: ${ScpiClient.reason(e)}")
            }
            lastCloseCode = closeCode
            if (stopSignal.isCompleted) break
            if (welcomed && (System.nanoTime() - started) / 1e9 >= STABLE_AFTER_S) attempt = 0
            val delayS = Protocol.backoffDelay(attempt, closeCode)
            attempt++
            val why = reason.ifEmpty {
                Protocol.CLOSE_TEXT[closeCode ?: 0] ?: if (closeCode != null) "closed ($closeCode)" else "disconnected"
            }
            setStatus("offline: $why; retry in ${"%.0f".format(delayS)} s")
            Log.i(tag, "reconnecting in ${"%.1f".format(delayS)} s (close code $closeCode)")
            withTimeoutOrNull((delayS * 1000).toLong()) { stopSignal.await() }
        }
        setStatus("stopped")
    }

    fun stop() {
        stopSignal.complete(Unit)
        ws?.close(Protocol.CLOSE_NORMAL, "agent shutdown")
    }

    private fun url(): String {
        if (!cfg.keyInHello) return cfg.hubUrl
        // Without the Authorization header the hub routes by this parameter (PROTOCOL.md section 2).
        val sep = if ('?' in cfg.hubUrl) "&" else "?"
        return "${cfg.hubUrl}${sep}device_id=${dev.id}"
    }

    private fun open(): Session {
        val incoming = Channel<Incoming>(Channel.UNLIMITED)
        val req = Request.Builder().url(url()).header("User-Agent", agentVersion).apply {
            if (!cfg.keyInHello) header("Authorization", "Bearer ${dev.key}")
        }.build()
        lateinit var session: Session
        val socket = http.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                incoming.trySend(Incoming.Text(text))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // The hub sends no binary frames to devices.
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                session.closeCode = code
                session.closeReason = reason
                webSocket.close(code, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                incoming.trySend(Incoming.Closed(code, reason))
                incoming.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                incoming.trySend(Incoming.Failed(t, response?.code))
                incoming.close()
            }
        })
        session = Session(socket, incoming)
        return session
    }

    /** Returns (close code, welcomed, reason for the status line). */
    private suspend fun session(manifest: JsonObject): Triple<Int?, Boolean, String> {
        Log.i(tag, "connecting to ${cfg.hubUrl}")
        val s = open()
        ws = s.ws
        try {
            val key = if (cfg.keyInHello) dev.key else null
            // live values (PROTOCOL.md 3.12) for devices with telemetry
            val helloFeatures = if (driver.telemetryChannels.isNotEmpty()) listOf("telemetry_live") else emptyList()
            s.ws.send(Protocol.dumps(Protocol.hello(dev.id, agentVersion, manifest, key, helloFeatures)))
            val welcome = try {
                withTimeout((WELCOME_TIMEOUT_S * 1000).toLong()) { awaitWelcome(s) }
            } catch (e: TimeoutCancellationException) {
                s.ws.cancel()
                return Triple(null, false, "no welcome from the hub")
            }
            when (welcome) {
                is Incoming.Failed -> return failure(welcome)
                is Incoming.Closed -> return Triple(welcome.code, false, hubError.also { hubError = "" })
                is Incoming.Text -> {}
            }
            applyWelcome(Protocol.parse(welcome.text))
            Log.i(tag, "connected as '${dev.id}'")
            setStatus("connected", isConnected = true)
            val end = serve(s)
            if (end is Incoming.Failed) return failure(end).copy(second = true)
            return Triple(s.closeCode ?: (end as? Incoming.Closed)?.code, true, "")
        } finally {
            ws = null
            s.ws.cancel() // no-op once closed
        }
    }

    private fun failure(f: Incoming.Failed): Triple<Int?, Boolean, String> {
        val status = f.httpStatus
        if (status != null && status != 101) {
            Log.w(tag, "hub refused the WebSocket upgrade: HTTP $status")
            val auth = status == 401 || status == 403
            return Triple(if (auth) Protocol.CLOSE_UNAUTHORIZED else null, false, if (auth) KEY_REJECTED else "hub refused: HTTP $status")
        }
        Log.w(tag, "connection failed: ${ScpiClient.reason(f.error)}")
        return Triple(null, false, connectFailure(f.error, cfg.hubUrl))
    }

    /** The welcome message as Text, or the Closed/Failed that ended the connection first. */
    private suspend fun awaitWelcome(s: Session): Incoming {
        while (true) {
            val m = try { s.incoming.receive() } catch (_: ClosedReceiveChannelException) { return Incoming.Closed(s.closeCode, s.closeReason) }
            if (m !is Incoming.Text) return m
            val msg = try { Protocol.parse(m.text) } catch (_: IllegalArgumentException) { continue }
            when (msg.str("type")) {
                "welcome" -> return m
                "error" -> {
                    Log.e(tag, "hub rejected hello: ${msg.str("code")}: ${msg.str("message")}")
                    hubError = helloRefused(msg.str("code") ?: "", msg.str("message") ?: "", dev.id)
                    // the hub closes the connection next; wait for it briefly
                    withTimeoutOrNull(5000) {
                        while (true) {
                            val n = try { s.incoming.receive() } catch (_: ClosedReceiveChannelException) { break }
                            if (n !is Incoming.Text) return@withTimeoutOrNull n
                        }
                        null
                    }?.let { return it }
                    s.ws.close(Protocol.CLOSE_NORMAL, null)
                    return Incoming.Closed(s.closeCode, s.closeReason)
                }
            }
        }
    }

    private fun applyWelcome(w: JsonObject) {
        chunkBytes = w.num("chunk_bytes")?.toInt()?.takeIf { it > 0 } ?: Protocol.DEFAULT_CHUNK_BYTES
        maxFrameBytes = w.num("max_frame_bytes")?.toInt()?.takeIf { it > 0 } ?: Protocol.DEFAULT_MAX_FRAME_BYTES
        pingIntervalS = w.num("ping_interval_s")?.takeIf { it > 0 } ?: Protocol.DEFAULT_PING_INTERVAL_S
        offlineAfterS = w.num("offline_after_s")?.takeIf { it > 0 } ?: Protocol.DEFAULT_OFFLINE_AFTER_S
        features = (w["features"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }?.toSet() ?: emptySet()
        telemetryIntervalS = maxOf(0.5, w.num("telemetry_interval_s")?.takeIf { it > 0 } ?: DEFAULT_TELEMETRY_INTERVAL_S)
        liveUntilNs = 0L // a new connection starts at the normal rate
    }

    // Live values (PROTOCOL.md 3.12): while a dashboard page watches, sample faster and send each
    // sample at once, until the hub says off or stops renewing (for_s).
    @Volatile private var liveUntilNs = 0L

    /** The newest telemetry values read from the driver, and when (ms since the epoch): for the app's screen. */
    @Volatile var lastValues: JsonObject? = null; private set
    @Volatile var lastValuesAt = 0L; private set
    /** When telemetry last went to the hub (ms since the epoch; 0: not yet on this connection). */
    @Volatile var lastSentAt = 0L; private set
    /** A dashboard page is watching this device's values now (live rate). */
    val isLive: Boolean get() = live()
    @Volatile private var livePeriodS = 0.25
    private val liveWake = Channel<Unit>(Channel.CONFLATED)

    private fun live(): Boolean = liveUntilNs != 0L && System.nanoTime() - liveUntilNs < 0

    internal fun setLive(msg: JsonObject) {
        if ((msg["on"] as? JsonPrimitive)?.content == "true") {
            livePeriodS = (msg.num("period_s") ?: 0.25).coerceIn(0.1, 5.0)
            val lease = (msg.num("for_s") ?: 60.0).coerceIn(1.0, 600.0)
            if (!live()) Log.i(tag, "live values on (a dashboard page watches): every $livePeriodS s")
            liveUntilNs = System.nanoTime() + (lease * 1e9).toLong()
        } else {
            if (live()) Log.i(tag, "live values off")
            liveUntilNs = 0L
        }
        liveWake.trySend(Unit)
    }

    private suspend fun sendBinary(s: Session, data: ByteArray) {
        while (s.ws.queueSize() > SEND_QUEUE_BYTES) delay(5)
        if (!s.ws.send(data.toByteString())) throw java.io.IOException("connection closed")
    }

    /** Send with backpressure: OkHttp queues without limit up to 16 MiB, then drops the connection. */
    private suspend fun send(s: Session, text: String) {
        while (s.ws.queueSize() > SEND_QUEUE_BYTES) delay(5)
        if (!s.ws.send(text)) throw java.io.IOException("connection closed")
    }

    /** Serves requests until the connection ends; returns how it ended. */
    private suspend fun serve(s: Session): Incoming = coroutineScope {
        val queue = Channel<JsonObject>(Channel.UNLIMITED)
        val lastRx = AtomicLong(System.nanoTime())
        // the running request: id and job
        val current = AtomicReference<Pair<String, Job>?>(null)
        val sideJobs = mutableListOf<Job>()

        val worker = launch {
            for (msg in queue) {
                val id = msg.str("id")
                val job = launch { execute(s, msg) }
                current.set(id to job)
                job.join() // a cancel from the hub ends only this job
                current.set(null)
            }
        }
        val pinger = launch {
            while (true) {
                delay((pingIntervalS * 1000).toLong())
                if ((System.nanoTime() - lastRx.get()) / 1e9 > offlineAfterS) {
                    Log.w(tag, "no traffic from hub for ${"%.0f".format(offlineAfterS)} s; reconnecting")
                    s.ws.close(Protocol.CLOSE_NORMAL, "no traffic")
                    // OkHttp reports onClosed only after the hub answers; do not wait for it
                    s.incoming.trySend(Incoming.Closed(Protocol.CLOSE_NORMAL, "no traffic"))
                    return@launch
                }
                s.ws.send(Protocol.PING_FRAME)
            }
        }
        val extra = mutableListOf<Job>()
        extra += launch {
            while (true) {
                driver.eventSignal.receive()
                val events = driver.takeEvents()
                for ((i, ev) in events.withIndex()) {
                    if (!s.ws.send(Protocol.dumps(ev))) {
                        driver.requeueEvents(events.subList(i, events.size)) // sent after the reconnect
                        return@launch
                    }
                }
            }
        }
        if (driver.telemetryChannels.isNotEmpty() && "telemetry" in features) extra += launch { telemetryLoop(s) }
        // the remote screen, if the owner switched it on and the hub understands it (PROTOCOL.md 3.11)
        val relay = driver.remoteScreenUrls?.takeIf { "remote_screen" in features }?.let { urls ->
            ScreenRelay(urls, this, sendText = { send(s, Protocol.dumps(it)) }, sendBytes = { sendBinary(s, it) }, maxFrameBytes = maxFrameBytes, tag = tag)
        }

        var end: Incoming
        try {
            while (true) {
                val m = try { s.incoming.receive() } catch (_: ClosedReceiveChannelException) {
                    end = Incoming.Closed(s.closeCode, s.closeReason); break
                }
                if (m !is Incoming.Text) { end = m; break }
                lastRx.set(System.nanoTime())
                val msg = try {
                    Protocol.parse(m.text)
                } catch (e: IllegalArgumentException) {
                    s.ws.send(Protocol.dumps(Protocol.error("bad_message", e.message ?: "bad message")))
                    continue
                }
                when (val t = msg.str("type")) {
                    "request" -> {
                        val id = msg.strOrNull("id")
                        val action = msg.strOrNull("action")
                        if (id == null || action == null) {
                            s.ws.send(Protocol.dumps(Protocol.error("bad_message", "request needs id and action")))
                        } else if (action == "emergency_stop") {
                            // bypasses the queue, runs even while another request is in progress
                            sideJobs += launch { execute(s, msg) }
                            sideJobs.removeAll { it.isCompleted }
                        } else {
                            queue.trySend(msg)
                        }
                    }
                    "cancel" -> {
                        val id = msg.strOrNull("id")
                        val cur = current.get()
                        if (cur != null && cur.first == id) {
                            Log.i(tag, "request $id cancelled by hub (${msg.str("reason")})")
                            cur.second.cancel()
                        }
                        // also drop it if it is still queued
                        val keep = generateSequence { queue.tryReceive().getOrNull() }.filter { it.strOrNull("id") != id }.toList()
                        keep.forEach { queue.trySend(it) }
                    }
                    "screen_open", "screen_input", "screen_close" -> {
                        val sidNum = msg.num("sid")
                        val sid = sidNum?.toInt()
                        if (sid == null || sidNum != sid.toDouble() || sid !in 1..65535) {
                            s.ws.send(Protocol.dumps(Protocol.error("bad_message", "screen messages need a sid 1-65535")))
                        } else if (relay == null) {
                            if (t == "screen_open") {
                                s.ws.send(Protocol.dumps(buildJsonObject {
                                    put("type", "screen_closed"); put("sid", sid)
                                    put("reason", "the remote screen is not switched on for this device (remote_screen = true in the configuration)")
                                }))
                            }
                        } else when (t) {
                            "screen_open" -> relay.open(sid)
                            "screen_close" -> relay.close(sid)
                            else -> {
                                val x = msg.num("x")
                                val y = msg.num("y")
                                if (x != null && y != null) relay.input(sid, msg.str("event"), x, y)
                            }
                        }
                    }
                    "telemetry_live" -> setLive(msg)
                    "ping" -> s.ws.send(Protocol.PONG_FRAME)
                    "pong", "welcome" -> {}
                    "error" -> Log.w(tag, "hub error: ${msg.str("code")}: ${msg.str("message")}")
                    else -> s.ws.send(Protocol.dumps(Protocol.error("unknown_type", "unknown message type '$t'")))
                }
            }
        } finally {
            relay?.let { withContext(NonCancellable) { it.close(null) } }
            queue.close()
            val dropped = generateSequence { queue.tryReceive().getOrNull() }.count()
            worker.cancel(); pinger.cancel(); extra.forEach { it.cancel() }; sideJobs.forEach { it.cancel() }
            current.get()?.second?.cancel()
            if (dropped > 0) Log.i(tag, "dropped $dropped queued request(s) on disconnect")
        }
        if (end is Incoming.Closed) Log.i(tag, "connection closed: ${end.code ?: ""} ${end.reason}")
        end
    }

    private suspend fun telemetryLoop(s: Session) {
        // Sample every telemetry period, send the samples in one message per interval the hub asked
        // for (one stored row per message on the hub; PROTOCOL.md section 3.10).
        // While a dashboard page watches (live, PROTOCOL.md 3.12): faster, and each sample at once.
        var batch = mutableListOf<Pair<Double, JsonObject>>()
        var lastSend = System.nanoTime()
        while (true) {
            val t0 = System.nanoTime()
            val live = live()
            val period = if (live) minOf(driver.telemetryPeriodS, livePeriodS) else driver.telemetryPeriodS
            val values = try {
                withTimeout((maxOf(1.0, period * 2) * 1000).toLong()) { driver.readTelemetry() }
            } catch (e: TimeoutCancellationException) {
                Log.w(tag, "telemetry read failed: timed out"); null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(tag, "telemetry read failed: ${ScpiClient.reason(e)}"); null
            }
            if (values != null && values.isNotEmpty()) {
                batch += driver.now() to values
                lastValues = values; lastValuesAt = System.currentTimeMillis()
            }
            if (batch.isNotEmpty() && (live || (System.nanoTime() - lastSend) / 1e9 >= telemetryIntervalS || batch.size >= MAX_TELEMETRY_BATCH)) {
                val frames = try {
                    Protocol.telemetryFrames(batch, maxFrameBytes * 3 / 4)
                } catch (e: IllegalArgumentException) {
                    Log.w(tag, "telemetry dropped: ${e.message}"); emptyList()
                }
                for (f in frames) send(s, f)
                if (frames.isNotEmpty()) lastSentAt = System.currentTimeMillis()
                batch = mutableListOf()
                lastSend = System.nanoTime()
            }
            // wait for the next sample, or less if live values start meanwhile
            withTimeoutOrNull(maxOf(1L, (period * 1000).toLong() - (System.nanoTime() - t0) / 1_000_000)) { liveWake.receive() }
        }
    }

    private suspend fun execute(s: Session, msg: JsonObject) {
        val rid = msg.str("id")
        val action = msg.str("action")
        val timeoutS = maxOf(0.1, (msg.num("timeout_ms")?.takeIf { it > 0 } ?: 30000.0) / 1000.0)
        val t0 = System.nanoTime()
        var ok = true
        var content: List<JsonObject> = emptyList()
        var err: String? = null
        val by = ActivityLog.By.of(msg["by"] as? JsonObject)
        val entry = activity.begin(dev.id, action, driver.actionSpecs()[action]?.category, by)
        try {
            // who it is for goes along (the "in use now" line, and work that outlives the request)
            content = withContext(ActivityLog.Caller(by)) { withTimeout((timeoutS * 1000).toLong()) { driver.handle(action, msg["args"]) } }
        } catch (e: ActionException) {
            ok = false; err = e.message
        } catch (e: TimeoutCancellationException) {
            ok = false; err = "action '$action' timed out after ${"%.1f".format(timeoutS)} s"
        } catch (e: CancellationException) {
            activity.end(entry, false, "cancelled")
            throw e
        } catch (e: Throwable) { // driver bug, even an Error (e.g. NoSuchMethodError on an old Android): report it, keep running
            Log.e(tag, "action $action failed: $e")
            ok = false; err = "internal error: ${e.javaClass.simpleName}: ${e.message}"
        }
        activity.end(entry, ok, err)
        val dt = (System.nanoTime() - t0) / 1e9
        Log.i(tag, "$rid $action -> ${if (ok) "ok" else "error"} in ${"%.2f".format(dt)} s${if (err != null) " ($err)" else ""}")
        val frames = try {
            Protocol.responseFrames(rid, ok, content, err, chunkBytes, maxFrameBytes)
        } catch (e: IllegalArgumentException) {
            Protocol.responseFrames(rid, false, emptyList(), e.message)
        } catch (e: OutOfMemoryError) {
            Log.e(tag, "no memory for the answer to $action")
            Protocol.responseFrames(rid, false, emptyList(), "not enough memory for an answer of this size: ask for less at once")
        }
        try {
            for (f in frames) send(s, f)
        } catch (e: java.io.IOException) {
            Log.w(tag, "connection closed before response $rid was sent")
        }
    }

    companion object {
        const val STABLE_AFTER_S = 30.0
        const val WELCOME_TIMEOUT_S = 15.0
        const val DEFAULT_TELEMETRY_INTERVAL_S = 5.0
        const val MAX_TELEMETRY_BATCH = 200
        const val SEND_QUEUE_BYTES = 1L shl 20

        const val KEY_REJECTED = "key rejected: wrong or revoked key, or the device was deleted. Create a new key on the device page " +
            "(Manage → New key) and import the new agent config"

        /** The hub's own reason for refusing a device, with what to do where it is clear. */
        fun helloRefused(code: String, message: String, deviceId: String): String = when {
            "does not match" in message -> "the device id '$deviceId' does not match the key: use exactly the id shown in the dashboard"
            code == "unauthorized" || "key" in message -> KEY_REJECTED
            else -> "hub refused the device: " + message.ifEmpty { code.ifEmpty { "no reason given" } }
        }

        /** Why the hub could not be reached, in words that say where to look. */
        fun connectFailure(t: Throwable, hubUrl: String): String {
            val host = hubUrl.substringAfter("://").substringBefore('/').substringBefore(':')
            return when (t) {
                is java.net.UnknownHostException -> "cannot find the hub '$host': check the hub URL and the internet connection"
                is javax.net.ssl.SSLHandshakeException -> "TLS certificate check of '$host' failed (a proxy or antivirus that inspects HTTPS?): ${ScpiClient.reason(t)}"
                else -> "connection failed: ${ScpiClient.reason(t)}"
            }
        }

        /** Applied to [defaultClient] when it is first used (the Android app: certificate roots on old Android). */
        @Volatile var configureClient: (OkHttpClient.Builder) -> OkHttpClient.Builder = { it }

        val defaultClient: OkHttpClient by lazy {
            configureClient(
                OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(0, TimeUnit.SECONDS) // protocol-level pings detect a dead hub
                    .pingInterval(0, TimeUnit.SECONDS),
            ).build()
        }
    }
}
