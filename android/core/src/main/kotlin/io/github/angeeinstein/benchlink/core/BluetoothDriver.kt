package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** A Bluetooth device a scan found (or one paired with the phone). */
data class BtDevice(
    val address: String,
    val name: String?,
    /** "le", "classic" or "dual". */
    val type: String,
    val rssi: Int? = null,
    val paired: Boolean = false,
    /** Heard in this scan; false: only known because it is paired. */
    val seen: Boolean = true,
    /** Bluetooth LE: the services it advertises, and its manufacturer data (company id -> hex). */
    val services: List<String> = emptyList(),
    val manufacturer: Map<Int, String> = emptyMap(),
)

/** A Bluetooth LE service of a connected device, with its characteristics (uuid -> properties). */
data class BtService(val uuid: String, val characteristics: List<Pair<String, List<String>>>)

/** What a Bluetooth LE device sent while subscribed: seconds since the start, and the bytes. */
data class BtNotification(val t: Double, val data: ByteArray)

/**
 * The phone's Bluetooth for the bluetooth driver: Android's Bluetooth API in the app, a simulated
 * device in tests. Any device in range can be connected (docs/DEVICE_MODEL.md section 3): switching
 * Bluetooth on in the app is the owner's consent.
 */
interface BluetoothSource {
    val backend: String
    /** Why Bluetooth cannot be used now (no adapter, switched off, no permission); null: ready. */
    fun problem(): String?
    suspend fun scan(seconds: Double): List<BtDevice>
    suspend fun services(address: String): List<BtService>
    suspend fun read(address: String, service: String, characteristic: String): ByteArray
    suspend fun write(address: String, service: String, characteristic: String, data: ByteArray, withResponse: Boolean)
    suspend fun listen(address: String, service: String, characteristic: String, seconds: Double, max: Int): List<BtNotification>
    /** Classic Bluetooth serial (SPP): sends [data] (if any), then reads for [readS] seconds or until [until] arrives. */
    suspend fun serial(address: String, data: ByteArray?, readS: Double, until: ByteArray?): ByteArray
    /** The connections that are open now (addresses). */
    fun connected(): List<String>
    /** Closes [address]'s connections, or all. */
    suspend fun disconnect(address: String?)
    /** Whether this phone has Wi-Fi, for its signal ([trackSignal] with [BluetoothDriver.WIFI]). */
    val wifi: Boolean get() = false
    /**
     * Every reading of [target]'s signal in dBm from now on, until the handle is closed: a Bluetooth LE
     * device as often as it is heard, or ([BluetoothDriver.WIFI]) the Wi-Fi network the phone is in.
     * [failed] hears why there are none.
     */
    fun trackSignal(target: String, failed: (String) -> Unit, sink: (Int) -> Unit): AutoCloseable = throw UnsupportedOperationException("no signal strength on this device")
}

/**
 * Bluetooth for AI agents and the dashboard (the phone's feature `bluetooth`): scan for devices in
 * range, then Bluetooth LE (services, read, write, notifications) and classic serial (SPP) with any
 * of them, as raw bytes. Writing counts as explicit: an AI agent writes only when asked to, unless the
 * owner allows more in the dashboard.
 */
class BluetoothDriver(deviceId: String, config: DeviceConfig, private val bt: BluetoothSource) : Driver(deviceId, config) {
    /**
     * A Bluetooth LE device added as an instrument of its own (docs/DEVICE_MODEL.md section 2,
     * options.address): only this address can be used; null for the phone's Bluetooth as a whole.
     */
    private val bound: String? = ((config.raw["options"] as? JsonObject)?.get("address") as? JsonPrimitive)?.content?.uppercase()?.takeIf { it.isNotBlank() }
    override val vendor = "benchlink"
    override val model: String = config.str("model") ?: if (bt.backend == "sim") "Simulated Bluetooth" else "Bluetooth"
    override val kind = "bluetooth"
    override val category: String get() = "bluetooth"
    override val description: String get() = config.str("description")?.takeIf { it.isNotEmpty() }?.let { if (bound != null) "$it (Bluetooth LE $bound, behind a phone: pass address $bound)" else it }
        ?: if (bound != null) "A Bluetooth LE device ($bound) behind a phone: read, write and subscribe to its characteristics (pass address $bound)." else DESCRIPTION
    override val traits = listOf("bluetooth/1")

    init {
        val address = buildJsonObject { put("type", "string"); put("description", "the device's address, e.g. AA:BB:CC:DD:EE:FF (from scan)") }
        val uuid = { what: String -> buildJsonObject { put("type", "string"); put("description", "the $what's UUID (from ble_services); 16-bit ones as e.g. 180f") } }
        val dataProps: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {
            putJsonObject("hex") { put("type", "string"); put("description", "bytes as hex, e.g. \"01 ff a0\"") }
            putJsonObject("text") { put("type", "string"); put("description", "or text (UTF-8); \\n and \\r as escapes") }
        }
        action(ActionSpec(
            "scan",
            "Look for Bluetooth devices nearby for a few seconds (LE and classic) and list them, then the phone's paired devices " +
                "that were not heard: address, name, type, signal (rssi, null: not known), seen (false: only paired, so perhaps " +
                "far away or switched off; a paired classic device that is not discoverable is not heard either), and the " +
                "services and manufacturer data an LE device advertises. Any of them can be connected.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("seconds") { put("type", "number"); put("minimum", 1); put("maximum", 30); put("description", "default 5") }
                    putJsonObject("brief") { put("type", "boolean"); put("description", "only name, address, rssi and seen (default false): short where many devices are around") }
                }
                put("additionalProperties", false)
            },
            category = "bluetooth",
            ui = group(),
        )) { a -> scan(a) }
        action(ActionSpec(
            "ble_services",
            "Connect to a Bluetooth LE device and list its services and characteristics (UUIDs and properties: read, write, notify, ...).",
            schema("address" to address),
            category = "bluetooth",
            ui = group(),
        )) { a ->
            val addr = address(a)
            val services = call { bt.services(addr) }
            buildJsonObject {
                put("address", addr)
                putJsonArray("services") {
                    for (s in services) add(buildJsonObject {
                        put("uuid", s.uuid)
                        putJsonArray("characteristics") { for ((u, p) in s.characteristics) add(buildJsonObject { put("uuid", u); put("properties", JsonArray(p.map { JsonPrimitive(it) })) }) }
                    })
                }
            }
        }
        action(ActionSpec(
            "ble_read",
            "Read a characteristic of a Bluetooth LE device: the bytes as hex, and as text where they are text.",
            schema("address" to address, "service" to uuid("service"), "characteristic" to uuid("characteristic")),
            category = "bluetooth",
            ui = group(),
        )) { a ->
            val addr = address(a)
            bytes(call { bt.read(addr, need(a, "service"), need(a, "characteristic")) })
        }
        action(ActionSpec(
            "ble_write",
            "Write bytes (hex) or text to a characteristic of a Bluetooth LE device. with_response (default true) " +
                "waits for the device's confirmation; false for characteristics that only take writes without response.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("address", address); put("service", uuid("service")); put("characteristic", uuid("characteristic"))
                    dataProps()
                    putJsonObject("with_response") { put("type", "boolean") }
                }
                putJsonArray("required") { if (bound == null) add(JsonPrimitive("address")); add(JsonPrimitive("service")); add(JsonPrimitive("characteristic")) }
                put("additionalProperties", false)
            },
            mutating = true,
            access = "explicit",
            accessMin = "normal",
            category = "bluetooth",
            ui = group(),
        )) { a ->
            val addr = address(a)
            val data = dataOf(a) ?: throw ActionException("hex or text is required")
            val withResponse = (a["with_response"] as? JsonPrimitive)?.booleanOrNull ?: true
            call { bt.write(addr, need(a, "service"), need(a, "characteristic"), data, withResponse) }
            buildJsonObject { put("written", data.size) }
        }
        action(ActionSpec(
            "ble_listen",
            "Subscribe to a characteristic (notify or indicate) of a Bluetooth LE device for a few seconds and " +
                "return what it sent, with the time of each. Pass timeout_ms of at least seconds × 1000 + 15000.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("address", address); put("service", uuid("service")); put("characteristic", uuid("characteristic"))
                    putJsonObject("seconds") { put("type", "number"); put("minimum", 0.5); put("maximum", MAX_LISTEN_S); put("description", "default 5") }
                    putJsonObject("max") { put("type", "integer"); put("minimum", 1); put("maximum", 1000); put("description", "stop after this many (default 200)") }
                }
                putJsonArray("required") { if (bound == null) add(JsonPrimitive("address")); add(JsonPrimitive("service")); add(JsonPrimitive("characteristic")) }
                put("additionalProperties", false)
            },
            category = "bluetooth",
            ui = group(),
        )) { a ->
            val addr = address(a)
            val seconds = (a.num("seconds") ?: 5.0).coerceIn(0.5, MAX_LISTEN_S)
            val got = call { bt.listen(addr, need(a, "service"), need(a, "characteristic"), seconds, (a.num("max")?.toInt() ?: 200).coerceIn(1, 1000)) }
            buildJsonObject {
                put("count", got.size)
                putJsonArray("notifications") { for (n in got) add(JsonObject(bytes(n.data) + ("t_s" to JsonPrimitive(Math.round(n.t * 1000) / 1000.0)))) }
            }
        }
        action(ActionSpec(
            "serial",
            "Classic Bluetooth serial (SPP, e.g. an HC-05 module or a meter): send bytes (hex) or text to a paired " +
                "device and read what comes back for read_s seconds, or until the until text arrives. The connection stays " +
                "open for the next call (disconnect closes it). Sending counts as a write.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    put("address", address)
                    dataProps()
                    putJsonObject("read_s") { put("type", "number"); put("minimum", 0); put("maximum", 30); put("description", "how long to read (default 1)") }
                    putJsonObject("until") { put("type", "string"); put("description", "stop reading once this text arrives (e.g. \\n)") }
                }
                putJsonArray("required") { if (bound == null) add(JsonPrimitive("address")) }
                put("additionalProperties", false)
            },
            mutating = true,
            access = "explicit",
            accessMin = "normal",
            category = "bluetooth",
            ui = group(),
        )) { a ->
            val addr = address(a)
            val until = a.strOrNull("until")?.let { unescape(it).toByteArray(Charsets.UTF_8) }
            val data = dataOf(a)
            try {
                bytes(call { bt.serial(addr, data, (a.num("read_s") ?: 1.0).coerceIn(0.0, 30.0), until) })
            } catch (e: ActionException) {
                throw if (addr in bt.connected()) e else ActionException(e.message + notSeen(addr))
            }
        }
        action(ActionSpec(
            "disconnect",
            "Close the connection to a device (or all), e.g. so another app can use it.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { put("address", address) }
                put("additionalProperties", false)
            },
            category = "bluetooth",
            ui = group(),
        )) { a ->
            val addr = a.strOrNull("address")?.uppercase()
            call { bt.disconnect(addr) }
            buildJsonObject { put("connected", JsonArray(bt.connected().map { JsonPrimitive(it) })) }
        }
        action(ActionSpec(
            "signal_strength",
            "The signal of one ${if (hasWifi) "device (Bluetooth LE) or of the phone's Wi-Fi" else "Bluetooth LE device"} over some seconds, in dBm: mean, smallest, largest and " +
                "its course, e.g. to compare antennas or places. A Bluetooth LE device is measured as often as it sends; classic " +
                "devices only appear in scan. Longer, or while walking around with the position: session_start with signal.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("device") { put("type", "string"); put("maxLength", 17); put("description", signalText) }
                    putJsonObject("seconds") { put("type", "number"); put("minimum", 1); put("maximum", MAX_LISTEN_S); put("description", "default 10") }
                }
                putJsonArray("required") { if (bound == null) add(JsonPrimitive("device")) }
                put("additionalProperties", false)
            },
            category = "bluetooth",
            ui = group(),
        )) { a -> signalStrength(a) }
        action(ActionSpec("get_info", "Whether Bluetooth is ready, and the open connections.", ui = group())) {
            buildJsonObject {
                put("backend", bt.backend)
                put("ready", bt.problem() == null)
                bt.problem()?.let { put("problem", it) }
                put("connected", JsonArray(bt.connected().map { JsonPrimitive(it) }))
            }
        }
        action(ActionSpec("emergency_stop", "Closes every Bluetooth connection.", mutating = true)) {
            val open = bt.connected()
            bt.disconnect(null)
            if (open.isEmpty()) "no Bluetooth connection was open" else "closed the Bluetooth connections (${open.joinToString(", ")})"
        }
    }

    private fun group() = buildJsonObject { put("group", "Bluetooth") }

    override suspend fun close() {
        bt.disconnect(null)
    }

    private fun schema(vararg props: Pair<String, JsonObject>) = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { for ((k, v) in props) put(k, v) }
        // an instrument of its own (bound): its address is the default, not required
        putJsonArray("required") { for ((k, _) in props) if (!(bound != null && k == "address")) add(JsonPrimitive(k)) }
        put("additionalProperties", false)
    }

    private suspend fun scan(a: JsonObject): JsonObject {
        bt.problem()?.let { throw ActionException(it) }
        // an instrument of its own (bound) sees only itself, not the phone's surroundings
        val all = call { bt.scan((a.num("seconds") ?: 5.0).coerceIn(1.0, 30.0)) }
        lastScan = System.nanoTime() to all.filter { it.seen }.map { it.address.uppercase() }.toSet()
        val found = all.filter { bound == null || it.address.uppercase() == bound }
        val brief = (a["brief"] as? JsonPrimitive)?.booleanOrNull == true
        return buildJsonObject {
            put("count", found.size)
            put("seen", found.count { it.seen })
            putJsonArray("devices") {
                for (d in found.sortedWith(compareBy<BtDevice> { !it.seen }.thenByDescending { rssi(it) ?: -200 })) add(buildJsonObject {
                    put("address", d.address)
                    put("name", d.name)
                    if (!brief) put("type", d.type)
                    put("rssi", rssi(d))
                    put("seen", d.seen)
                    if (brief) return@buildJsonObject
                    put("paired", d.paired)
                    if (d.services.isNotEmpty()) put("services", JsonArray(d.services.map { JsonPrimitive(it) }))
                    if (d.manufacturer.isNotEmpty()) putJsonObject("manufacturer_data") { for ((id, hex) in d.manufacturer) put("0x%04x".format(id), hex) }
                })
            }
        }
    }

    /** Whether the phone's Wi-Fi can be measured too (an instrument of its own is only itself). */
    private val hasWifi: Boolean get() = bound == null && bt.wifi
    val signalText: String get() = "a Bluetooth LE device's address (from scan)" + if (hasWifi) ", or \"$WIFI\": the network the phone is in (Android refreshes it every few seconds)" else ""

    /** What a request means by the device whose signal it wants, checked: an address, or [WIFI]. */
    fun signalTarget(device: String?): String = if (hasWifi && device.equals(WIFI, ignoreCase = true)) WIFI else address(device, "device")

    /** Every reading of [target] (from [signalTarget]) until the handle is closed, see [BluetoothSource.trackSignal]. */
    fun trackSignal(target: String, failed: (String) -> Unit, sink: (Int) -> Unit): AutoCloseable = bt.trackSignal(target, failed) { if (it in -126..20) sink(it) }

    /** At most SIGNAL_POINTS points: beyond that the mean of stretches of equal length. The last one also
     *  takes what still came in just after the end (a busy phone stops a moment late). */
    internal fun stretches(all: List<Pair<Double, Int>>, seconds: Double): List<Pair<Double, Double>> =
        if (all.size <= SIGNAL_POINTS) all.map { it.first to it.second.toDouble() }
        else all.groupBy { (it.first / seconds * SIGNAL_POINTS).toInt().coerceAtMost(SIGNAL_POINTS - 1) }.toSortedMap().values
            .map { g -> g.sumOf { it.first } / g.size to g.sumOf { it.second }.toDouble() / g.size }

    private suspend fun signalStrength(a: JsonObject): JsonObject {
        val target = signalTarget(a.strOrNull("device"))
        val seconds = (a.num("seconds") ?: 10.0).coerceIn(1.0, MAX_LISTEN_S)
        val got = ArrayList<Pair<Double, Int>>()
        var why = ""
        val t0 = System.nanoTime()
        call { trackSignal(target, { why = it }) { v -> synchronized(got) { got += (System.nanoTime() - t0) / 1e9 to v } } }
            .use { kotlinx.coroutines.delay((seconds * 1000).toLong()) }
        val all = synchronized(got) { got.toList() }
        if (all.isEmpty()) throw ActionException(when {
            why.isNotEmpty() -> why
            target == WIFI -> "the phone is not connected to a Wi-Fi network"
            else -> "nothing heard from $target in ${Protocol.num(seconds)} s: is it switched on and near? Only Bluetooth LE devices that advertise, or are connected here, can be measured"
        })
        fun r(v: Double, k: Double) = Protocol.num(Math.round(v * k) / k)
        val points = stretches(all, seconds)
        val times = listOf(0.0) + all.map { it.first } + seconds
        return buildJsonObject {
            put("device", target)
            put("readings", all.size)
            put("mean_dbm", r(all.sumOf { it.second }.toDouble() / all.size, 10.0))
            put("min_dbm", all.minOf { it.second }); put("max_dbm", all.maxOf { it.second })
            put("longest_gap_s", r(times.zipWithNext { x, y -> y - x }.max(), 100.0))
            put("unit", "dBm")
            put("t_s", JsonArray(points.map { r(it.first, 1000.0) }))
            put("v", JsonArray(points.map { r(it.second, 10.0) }))
        }
    }

    /** The signal in dBm; Bluetooth's 127 means "not available". */
    private fun rssi(d: BtDevice): Int? = d.rssi?.takeIf { it < 127 }

    /** When the last scan was (nanoTime) and which addresses it heard. */
    @Volatile private var lastScan: Pair<Long, Set<String>>? = null

    /** For a failed connection: whether the last scan heard [addr], where there was one lately. */
    private fun notSeen(addr: String): String {
        val (at, seen) = lastScan ?: return "; a scan shows whether it is near"
        val s = (System.nanoTime() - at) / 1_000_000_000
        return if (s > RECENT_SCAN_S || addr in seen) "" else "; the last scan ($s s ago) did not hear it: is it switched on and near?"
    }

    private fun address(a: JsonObject): String = address(a.strOrNull("address"), "address")

    private fun address(given: String?, name: String): String {
        bt.problem()?.let { throw ActionException(it) }
        val addr = (given?.takeIf { it.isNotBlank() } ?: bound ?: throw ActionException("$name is required")).uppercase()
        if (!ADDRESS_RE.matches(addr)) throw ActionException("$name must look like AA:BB:CC:DD:EE:FF")
        if (bound != null && addr != bound) throw ActionException("this device is $bound only; other Bluetooth devices are reached through the phone's own Bluetooth")
        return addr
    }

    private fun need(a: JsonObject, k: String) = a.strOrNull(k)?.takeIf { it.isNotBlank() } ?: throw ActionException("$k is required")

    private fun dataOf(a: JsonObject): ByteArray? {
        a.strOrNull("hex")?.let { return parseHex(it) }
        a.strOrNull("text")?.let { return unescape(it).toByteArray(Charsets.UTF_8) }
        return null
    }

    /** The bytes Bluetooth calls throw as their own errors become the action's. */
    private suspend fun <T> call(f: suspend () -> T): T = try {
        f()
    } catch (e: ActionException) {
        throw e
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        throw ActionException("bluetooth: ${e.message ?: e.javaClass.simpleName}")
    }

    companion object {
        const val MAX_LISTEN_S = 120.0
        /** Instead of a Bluetooth address: the Wi-Fi network the phone is in. */
        const val WIFI = "wifi"
        const val SIGNAL_POINTS = 200
        /** A scan older than this says nothing about who is near now. */
        const val RECENT_SCAN_S = 600
        val ADDRESS_RE = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
        const val DESCRIPTION = "The phone's Bluetooth: scan for devices in range, and with any of them Bluetooth LE (read, write, notifications) and classic serial (SPP)."

        /** "01 ff:a0" or "01ffa0" -> bytes. */
        fun parseHex(s: String): ByteArray {
            val clean = s.replace(Regex("[\\s:,-]|0x"), "")
            if (clean.length % 2 != 0 || !clean.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) throw ActionException("hex must be pairs of hex digits, e.g. \"01 ff a0\"")
            return ByteArray(clean.length / 2) { clean.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        }

        fun hex(b: ByteArray) = b.joinToString(" ") { "%02x".format(it.toInt() and 0xff) }

        /** The bytes as a result: hex always, text where they are printable UTF-8. */
        fun bytes(b: ByteArray): JsonObject = buildJsonObject {
            put("bytes", b.size)
            put("hex", hex(b))
            val text = String(b, Charsets.UTF_8)
            if (b.isNotEmpty() && text.all { it == '\n' || it == '\r' || it == '\t' || (it >= ' ' && it != '\uFFFD') }) put("text", text)
        }

        /** \n, \r, \t and \\ in text from a request. */
        fun unescape(s: String): String {
            // one pass: a backslash taken by an escaped backslash does not start another escape
            val out = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        'n' -> { out.append('\n'); i += 2; continue }
                        'r' -> { out.append('\r'); i += 2; continue }
                        't' -> { out.append('\t'); i += 2; continue }
                        '\\' -> { out.append('\\'); i += 2; continue }
                    }
                }
                out.append(c)
                i++
            }
            return out.toString()
        }
    }
}

/** A simulated Bluetooth neighbourhood (tests): a thermometer (LE) and a serial module that echoes. */
class SimBluetooth : BluetoothSource {
    override val backend = "sim"
    private val open = linkedSetOf<String>()
    val written = mutableListOf<Pair<String, ByteArray>>()
    override fun problem(): String? = null
    override suspend fun scan(seconds: Double) = listOf(
        BtDevice(THERMO, "Thermo 1", "le", -60, services = listOf("181a"), manufacturer = mapOf(0x0499 to "01 02")),
        BtDevice(SERIAL, "HC-05", "classic", -70, paired = true),
        BtDevice(AWAY, "OBD adapter", "classic", null, paired = true, seen = false),
        BtDevice(WEAK, null, "le", 127),
    )
    override suspend fun services(address: String): List<BtService> {
        open += address
        return listOf(BtService("181a", listOf("2a6e" to listOf("read", "notify"), "2a19" to listOf("read", "write"))))
    }
    override suspend fun read(address: String, service: String, characteristic: String): ByteArray {
        open += address
        if (characteristic != "2a6e" && characteristic != "2a19") throw java.io.IOException("no characteristic $characteristic")
        return if (characteristic == "2a6e") byteArrayOf(0x34, 0x08) else "ok".toByteArray()
    }
    override suspend fun write(address: String, service: String, characteristic: String, data: ByteArray, withResponse: Boolean) {
        open += address; written += characteristic to data
    }
    override suspend fun listen(address: String, service: String, characteristic: String, seconds: Double, max: Int) =
        List(minOf(max, 3)) { BtNotification(it * 0.5, byteArrayOf((0x30 + it).toByte(), 0x08)) }
    override suspend fun serial(address: String, data: ByteArray?, readS: Double, until: ByteArray?): ByteArray {
        if (address == AWAY) throw java.io.IOException("$address: serial connection failed")
        open += address
        if (data != null) written += "spp" to data
        return data ?: ByteArray(0)
    }
    override fun connected() = open.toList()
    override suspend fun disconnect(address: String?) { if (address == null) open.clear() else open -= address }
    override val wifi = true
    @Volatile var tracking = 0
    /** The thermometer every 20 ms between -62 and -58 dBm, the Wi-Fi at -50; nobody else is heard. */
    override fun trackSignal(target: String, failed: (String) -> Unit, sink: (Int) -> Unit): AutoCloseable {
        tracking++
        val t = Thread {
            try {
                var i = 0
                while (true) { if (target == THERMO) sink(-62 + i++ % 5) else if (target == BluetoothDriver.WIFI) sink(-50); Thread.sleep(20) }
            } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; name = "sim-signal"; start() }
        return AutoCloseable { tracking--; t.interrupt() }
    }

    companion object {
        const val THERMO = "A4:C1:38:00:00:01"
        const val SERIAL = "98:D3:31:00:00:02"
        /** Paired, but not there. */
        const val AWAY = "00:1D:A5:00:00:03"
        /** Heard without a known signal strength. */
        const val WEAK = "5C:F3:70:00:00:04"
    }
}
