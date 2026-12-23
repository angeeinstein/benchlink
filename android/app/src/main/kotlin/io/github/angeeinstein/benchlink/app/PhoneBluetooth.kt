package io.github.angeeinstein.benchlink.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import io.github.angeeinstein.benchlink.core.BluetoothDriver
import io.github.angeeinstein.benchlink.core.BluetoothSource
import io.github.angeeinstein.benchlink.core.BtDevice
import io.github.angeeinstein.benchlink.core.BtNotification
import io.github.angeeinstein.benchlink.core.BtService
import io.github.angeeinstein.benchlink.core.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The phone's Bluetooth for the bluetooth driver (BluetoothDriver): scanning (LE and classic, plus
 * the paired devices), Bluetooth LE through GATT (one operation at a time per device, as Android
 * needs it) and classic serial (SPP) through RFCOMM. Any device in range can be connected: Bluetooth
 * switched on in the app is the consent (docs/DEVICE_MODEL.md section 3); the app lists the open
 * connections with Disconnect.
 */
@SuppressLint("MissingPermission") // the driver checks problem() (adapter, switched on, permission) before every call
class PhoneBluetooth(private val ctx: Context) : BluetoothSource {
    override val backend = "android"
    private val adapter: BluetoothAdapter? = ctx.service<BluetoothManager>(Context.BLUETOOTH_SERVICE)?.adapter
    private val gatts = ConcurrentHashMap<String, Gatt>()
    private val sockets = ConcurrentHashMap<String, BluetoothSocket>()
    private val connectLock = Mutex()
    /** Connections being set up, with their device: an emergency stop, or Disconnect in the app, closes them too. */
    private val connecting = ConcurrentHashMap<java.io.Closeable, String>()
    /** Counts emergency stops (disconnect of all): an operation started before one does not go on. */
    private val stops = java.util.concurrent.atomic.AtomicInteger()

    init { synchronized(live) { live += this } }

    /** Ends what an emergency stop came in the middle of. */
    private fun checkStops(gen: Int) {
        if (stops.get() != gen) throw IOException("stopped by an emergency stop")
    }

    private fun close(address: String) {
        for ((c, a) in connecting.entries.toList()) if (a == address) try { c.close() } catch (e: Exception) {}
        gatts.remove(address)?.shut()
        sockets.remove(address)?.let { try { it.close() } catch (e: IOException) {} }
    }

    override fun problem(): String? = when {
        adapter == null -> "this phone has no Bluetooth"
        !hasPermission(ctx) -> "Bluetooth is not allowed yet: open the benchlink app, This phone, Bluetooth, and allow it"
        !adapter.isEnabled -> "Bluetooth is switched off on the phone"
        else -> null
    }

    // -- scanning ------------------------------------------------------------------------------------
    @SuppressLint("MissingPermission") // problem() checked it
    override suspend fun scan(seconds: Double): List<BtDevice> {
        val a = adapter ?: throw IOException("this phone has no Bluetooth")
        val found = ConcurrentHashMap<String, BtDevice>()
        for (d in a.bondedDevices.orEmpty()) found[d.address] = BtDevice(d.address, d.name, typeOf(d), paired = true, seen = false)
        val le = a.bluetoothLeScanner
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val rec = r.scanRecord
                val manu = mutableMapOf<Int, String>()
                rec?.manufacturerSpecificData?.let { m -> for (i in 0 until m.size()) manu[m.keyAt(i)] = m.valueAt(i).joinToString(" ") { "%02x".format(it.toInt() and 0xff) } }
                val old = found[r.device.address]
                found[r.device.address] = BtDevice(
                    r.device.address, rec?.deviceName ?: r.device.name ?: old?.name, if (old?.type == "classic") "dual" else typeOf(r.device), r.rssi,
                    paired = r.device.bondState == BluetoothDevice.BOND_BONDED,
                    services = rec?.serviceUuids?.map { short(it.uuid) }.orEmpty(), manufacturer = manu,
                )
            }
        }
        val classic = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                @Suppress("DEPRECATION")
                val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt().takeIf { it != Short.MIN_VALUE.toInt() }
                val old = found[d.address]
                found[d.address] = (old ?: BtDevice(d.address, d.name, typeOf(d))).copy(name = d.name ?: old?.name, rssi = rssi ?: old?.rssi, type = if (old != null && old.type == "le") "dual" else typeOf(d), seen = true)
            }
        }
        ctx.registerReceiver(classic, IntentFilter(BluetoothDevice.ACTION_FOUND))
        try {
            le?.startScan(cb)
            a.startDiscovery()
            delay((seconds * 1000).toLong())
        } finally {
            try { le?.stopScan(cb) } catch (e: Exception) {}
            try { a.cancelDiscovery() } catch (e: Exception) {}
            try { ctx.unregisterReceiver(classic) } catch (e: Exception) {}
        }
        for (d in found.values) d.name?.let { names[d.address.uppercase()] = it.take(60) }
        return found.values.toList()
    }

    override val wifi: Boolean = ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI)

    /**
     * A device is heard in a scan for it alone (which also runs with the screen off), or while this app
     * is connected to it, asked for its signal: many devices do not advertise then.
     */
    override fun trackSignal(target: String, failed: (String) -> Unit, sink: (Int) -> Unit): AutoCloseable {
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { if (target == BluetoothDriver.WIFI) wifiSignal(failed, sink) else leSignal(target, failed, sink) }
        return AutoCloseable { job.cancel() }
    }

    private suspend fun wifiSignal(failed: (String) -> Unit, sink: (Int) -> Unit) {
        val wm = ctx.applicationContext.service<WifiManager>(Context.WIFI_SERVICE)
        while (true) {
            try {
                @Suppress("DEPRECATION") // its replacement needs a callback that also asks for the position
                wm?.connectionInfo?.rssi?.let(sink) // not connected: -127, which the driver leaves out
            } catch (e: Exception) {
                failed("Wi-Fi: ${e.message ?: e.javaClass.simpleName}")
            }
            delay(SIGNAL_EVERY_MS * 2)
        }
    }

    private suspend fun leSignal(address: String, failed: (String) -> Unit, sink: (Int) -> Unit) {
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) = sink(r.rssi)
            override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach { sink(it.rssi) }
            override fun onScanFailed(errorCode: Int) = failed("Android refused the Bluetooth scan (error $errorCode)")
        }
        val filter = listOf(ScanFilter.Builder().setDeviceAddress(address).build())
        val fast = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        var asked: Gatt? = null
        var since = 0L // when the running scan began; 0: none runs
        fun stop() {
            if (since != 0L) try { adapter?.bluetoothLeScanner?.stopScan(cb) } catch (e: Exception) {}
            since = 0
        }
        try {
            while (true) {
                val g = gatts[address]?.takeIf { !it.dead }
                val now = SystemClock.elapsedRealtime()
                if (g != null) {
                    stop()
                    if (g !== asked) { asked?.signals?.remove(sink); asked = g; g.signals += sink }
                    // the answer goes to everyone: with several of them, one asks
                    if (now - g.signalAsked >= SIGNAL_EVERY_MS * 4 / 5) {
                        g.signalAsked = now
                        try { g.g.readRemoteRssi() } catch (e: Exception) {} // disconnected this moment: scanned for next
                    }
                } else if (since == 0L || now - since > SCAN_FOR_MS) {
                    // Android slows down a scan that runs for long: a new one now and then
                    stop()
                    try {
                        val s = problem()?.let { throw IOException(it) } ?: adapter?.bluetoothLeScanner ?: throw IOException("this phone cannot scan for Bluetooth LE devices")
                        s.startScan(filter, fast, cb)
                        since = now
                    } catch (e: Exception) {
                        failed(e.message ?: e.javaClass.simpleName)
                        delay(SCAN_AGAIN_MS)
                    }
                }
                delay(SIGNAL_EVERY_MS)
            }
        } finally {
            stop()
            asked?.signals?.remove(sink)
        }
    }

    private fun typeOf(d: BluetoothDevice) = when (d.type) {
        BluetoothDevice.DEVICE_TYPE_LE -> "le"
        BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
        else -> "classic"
    }

    // -- Bluetooth LE --------------------------------------------------------------------------------
    /** One device's GATT connection: its operations one after the other, each answered by its callback. */
    private inner class Gatt(val address: String) : BluetoothGattCallback(), java.io.Closeable {
        @Volatile var gatt: BluetoothGatt? = null
        val g: BluetoothGatt get() = gatt ?: throw IOException("$address is not connected")
        val op = Mutex()
        val connected = CompletableDeferred<Boolean>()
        val discovered = CompletableDeferred<Int>()
        val mtuChanged = CompletableDeferred<Int>()
        /** The usable MTU (23 until a larger one is agreed). */
        @Volatile var mtu = 23
        /** The operation waiting for its answer, and what it is about (a characteristic or descriptor). */
        @Volatile var pending: CompletableDeferred<Pair<Int, ByteArray?>>? = null
        @Volatile var pendingKey: String? = null
        /** The characteristic listened to, and where its notifications go. */
        @Volatile var sinkUuid: UUID? = null
        @Volatile var sink: ((ByteArray) -> Unit)? = null

        /** Everyone who wants this connection's signal strength (trackSignal), and when it was last asked for. */
        val signals: MutableSet<(Int) -> Unit> = java.util.concurrent.CopyOnWriteArraySet()
        @Volatile var signalAsked = 0L

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) signals.forEach { it(rssi) }
        }

        /** Closed or disconnected: never used again (the next call connects anew). */
        @Volatile var dead = false

        /** Disconnects and releases this connection; whatever waits for an answer gets "disconnected" at once. */
        fun shut() {
            dead = true
            wake()
            gatt?.let { g -> try { g.disconnect() } catch (e: Exception) {}; try { g.close() } catch (e: Exception) {} }
        }

        override fun close() = shut()

        /** Everything waiting on this connection learns at once that it is gone. */
        fun wake() {
            pending?.complete(-1 to null)
            connected.complete(false)
            discovered.complete(-1)
            mtuChanged.complete(-1)
        }

        private fun answer(key: String, r: Pair<Int, ByteArray?>) {
            // a late answer to an operation that timed out is not the answer to the next one
            if (pendingKey == key) pending?.complete(r)
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // connected after all, though given up meanwhile (cancelled, stopped): not kept in the background
                if (dead) try { g.close() } catch (e: Exception) {} else connected.complete(true)
            } else {
                dead = true
                wake()
                gatts.remove(address, this)
                try { g.close() } catch (e: Exception) {}
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { discovered.complete(status) }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this.mtu = mtu
            mtuChanged.complete(status)
        }

        @Deprecated("before Android 13")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION") answer("c:${c.uuid}", status to c.value)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            answer("c:${c.uuid}", status to value)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { answer("c:${c.uuid}", status to null) }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { answer("d:${d.characteristic?.uuid}", status to null) }

        @Deprecated("before Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") c.value?.let { v -> if (c.uuid == sinkUuid) sink?.invoke(v.copyOf()) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == sinkUuid) sink?.invoke(value.copyOf())
        }

        /**
         * Starts an operation about [key] ([start] false: Android refused it at once) and waits for its
         * callback. Without an answer in time the connection is dropped: what the device does with the
         * operation is unknown, and its late answer must not count for the next one.
         */
        suspend fun call(what: String, key: String, start: () -> Boolean): Pair<Int, ByteArray?> {
            val d = CompletableDeferred<Pair<Int, ByteArray?>>()
            pendingKey = key
            pending = d
            try {
                if (!start()) throw IOException("$what: Android refused the request (busy or not allowed)")
                val r = withTimeoutOrNull(OP_TIMEOUT_MS) { d.await() }
                if (r == null) {
                    gatts.remove(address, this)
                    shut()
                    throw IOException("$what: no answer from $address within ${OP_TIMEOUT_MS / 1000} s (disconnected; the next call connects again)")
                }
                if (r.first == -1) throw IOException("$what: $address disconnected")
                if (r.first != BluetoothGatt.GATT_SUCCESS) throw IOException("$what: the device answered with error ${r.first}")
                return r
            } catch (e: kotlinx.coroutines.CancellationException) {
                // the request was cancelled while the device works on it: as a timeout
                gatts.remove(address, this)
                shut()
                throw e
            } finally {
                pending = null
                pendingKey = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun gatt(address: String, gen: Int): Gatt = connectLock.withLock {
        checkStops(gen)
        gatts[address]?.let { if (!it.dead) return it else gatts.remove(address, it) }
        val dev = adapter?.getRemoteDevice(address) ?: throw IOException("no Bluetooth")
        val g = Gatt(address)
        connecting[g] = address
        try {
            // set inside: a cancellation on the way back from the main thread must not lose the client (shut() closes it)
            withContext(Dispatchers.Main) {
                g.gatt = if (Build.VERSION.SDK_INT >= 23) dev.connectGatt(ctx, false, g, BluetoothDevice.TRANSPORT_LE) else dev.connectGatt(ctx, false, g)
            }
            if (g.gatt == null) throw IOException("could not connect to $address")
            val ok = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { g.connected.await() } ?: false
            checkStops(gen)
            if (!ok) throw IOException("$address did not connect within ${CONNECT_TIMEOUT_MS / 1000} s (in range? switched on? connected to another phone?)")
            // longer writes and notifications than the 20 bytes of the start, where the device agrees
            if (g.g.requestMtu(MAX_MTU)) withTimeoutOrNull(OP_TIMEOUT_MS) { g.mtuChanged.await() }
            if (!g.g.discoverServices()) throw IOException("$address: could not ask for its services")
            val st = withTimeoutOrNull(OP_TIMEOUT_MS) { g.discovered.await() } ?: throw IOException("$address did not list its services in time")
            if (g.dead) throw IOException(if (stops.get() != gen) "stopped by an emergency stop" else "$address disconnected while connecting")
            if (st != BluetoothGatt.GATT_SUCCESS) throw IOException("$address: listing its services failed (error $st)")
            checkStops(gen)
            coroutineContext.ensureActive()
            Log.i("benchlink.bluetooth", "connected to $address (Bluetooth LE, MTU ${g.mtu})")
            gatts[address] = g
            // stopped or disconnected in the very last moment: not kept as a dead entry
            if (g.dead) { gatts.remove(address, g); throw IOException(if (stops.get() != gen) "stopped by an emergency stop" else "$address disconnected while connecting") }
            g
        } catch (e: Throwable) {
            // failed, cancelled or stopped while connecting: nothing stays connected in the background
            g.shut()
            throw e
        } finally {
            connecting -= g
        }
    }

    private fun characteristic(g: Gatt, service: String, characteristic: String): BluetoothGattCharacteristic {
        val s = g.g.getService(uuid(service)) ?: throw IOException("${g.address} has no service $service (see ble_services)")
        return s.getCharacteristic(uuid(characteristic)) ?: throw IOException("service $service has no characteristic $characteristic")
    }

    override suspend fun services(address: String): List<BtService> {
        val g = gatt(address, stops.get())
        return g.g.services.map { s ->
            BtService(short(s.uuid), s.characteristics.map { c -> short(c.uuid) to props(c.properties) })
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun read(address: String, service: String, characteristic: String): ByteArray {
        val gen = stops.get()
        val g = gatt(address, gen)
        return g.op.withLock {
            checkStops(gen)
            val c = characteristic(g, service, characteristic)
            g.call("read", "c:${c.uuid}") { g.g.readCharacteristic(c) }.second ?: ByteArray(0)
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun write(address: String, service: String, characteristic: String, data: ByteArray, withResponse: Boolean) {
        val gen = stops.get()
        val g = gatt(address, gen)
        g.op.withLock {
            checkStops(gen)
            coroutineContext.ensureActive()
            val c = characteristic(g, service, characteristic)
            // without response a write is one packet (MTU - 3 bytes); with response Android splits up to 512
            val most = if (withResponse) 512 else g.mtu - 3
            if (data.size > most) throw IOException("at most $most bytes in one write ${if (withResponse) "" else "without response (MTU ${g.mtu}); with_response allows up to 512"}".trim())
            val type = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            g.call("write", "c:${c.uuid}") {
                if (Build.VERSION.SDK_INT >= 33) g.g.writeCharacteristic(c, data, type) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                else {
                    @Suppress("DEPRECATION")
                    c.value = data
                    c.writeType = type
                    @Suppress("DEPRECATION")
                    g.g.writeCharacteristic(c)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun listen(address: String, service: String, characteristic: String, seconds: Double, max: Int): List<BtNotification> {
        val gen = stops.get()
        val g = gatt(address, gen)
        val got = java.util.Collections.synchronizedList(mutableListOf<BtNotification>())
        val full = CompletableDeferred<Unit>()
        val t0 = System.nanoTime()
        g.op.withLock {
            checkStops(gen)
            val c = characteristic(g, service, characteristic)
            val cccd = c.getDescriptor(CCCD) ?: throw IOException("characteristic $characteristic cannot notify (no client configuration)")
            val indicate = c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 && c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0
            val on = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.sinkUuid = c.uuid
            g.sink = { v -> if (got.size < max) got += BtNotification((System.nanoTime() - t0) / 1e9, v); if (got.size >= max) full.complete(Unit) }
            try {
                if (!g.g.setCharacteristicNotification(c, true)) throw IOException("characteristic $characteristic: notifications refused")
                g.call("subscribe", "d:${c.uuid}") { writeDescriptor(g.g, cccd, on) }
                // until enough came, the time is over, or an emergency stop or a lost connection ends it
                withTimeoutOrNull((seconds * 1000).toLong()) {
                    while (!full.isCompleted && stops.get() == gen && gatts[address] === g) delay(50)
                }
                checkStops(gen)
            } finally {
                g.sink = null
                g.sinkUuid = null
                if (gatts[address] === g) try {
                    g.g.setCharacteristicNotification(c, false)
                    g.call("unsubscribe", "d:${c.uuid}") { writeDescriptor(g.g, cccd, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) }
                } catch (e: Exception) {
                    // disconnected meanwhile: nothing to switch off
                }
            }
        }
        return got.toList()
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, v: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, v) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        else {
            @Suppress("DEPRECATION")
            d.value = v
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }

    // -- classic serial (SPP) ------------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    override suspend fun serial(address: String, data: ByteArray?, readS: Double, until: ByteArray?): ByteArray = withContext(Dispatchers.IO) {
        val gen = stops.get()
        val sock = connectLock.withLock {
            checkStops(gen)
            sockets[address] ?: run {
                val dev = adapter?.getRemoteDevice(address) ?: throw IOException("no Bluetooth")
                adapter.cancelDiscovery() // discovery slows a connection down a lot
                val s = dev.createRfcommSocketToServiceRecord(SPP)
                // an emergency stop closes it while it connects (connect() then fails)
                connecting[s] = address
                try {
                    // blocks; a cancelled request cannot interrupt it, so it is checked once it returns
                    s.connect()
                    checkStops(gen)
                    coroutineContext.ensureActive()
                } catch (e: Throwable) {
                    try { s.close() } catch (x: IOException) {}
                    if (stops.get() != gen) throw IOException("stopped by an emergency stop")
                    throw if (e is IOException) IOException("$address: serial connection failed (paired in Android's Bluetooth settings? switched on?): ${e.message}") else e
                } finally {
                    connecting -= s
                }
                Log.i("benchlink.bluetooth", "connected to $address (serial)")
                sockets[address] = s
                s
            }
        }
        try {
            checkStops(gen)
            coroutineContext.ensureActive()
            if (data != null && data.isNotEmpty()) sock.outputStream.apply { write(data); flush() }
            val out = java.io.ByteArrayOutputStream()
            val inp = sock.inputStream
            val end = System.currentTimeMillis() + (readS * 1000).toLong()
            val buf = ByteArray(1024)
            while (System.currentTimeMillis() < end && out.size() < MAX_READ && stops.get() == gen) {
                if (inp.available() > 0) {
                    val n = inp.read(buf, 0, minOf(buf.size, inp.available()))
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (until != null && indexOf(out.toByteArray(), until) >= 0) break
                } else delay(10)
            }
            out.toByteArray()
        } catch (e: IOException) {
            sockets.remove(address)
            try { sock.close() } catch (x: IOException) {}
            throw IOException("$address: the serial connection broke: ${e.message}")
        }
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty()) return -1
        outer@ for (i in 0..hay.size - needle.size) { for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer; return i }
        return -1
    }

    override fun connected(): List<String> = (gatts.keys + sockets.keys).distinct().sorted()

    /** One device's connections, or (null: an emergency stop) every one, also those still being set up. */
    override suspend fun disconnect(address: String?) {
        if (address == null) {
            stops.incrementAndGet()
            for (c in connecting.keys.toList()) try { c.close() } catch (e: Exception) {}
            for (a in (gatts.keys + sockets.keys).toList()) close(a)
        } else close(address)
    }

    companion object {
        private const val SIGNAL_EVERY_MS = 500L
        private const val SCAN_FOR_MS = 240_000L
        private const val SCAN_AGAIN_MS = 5000L

        /** The sources of this app (one per running bluetooth driver), for the app's list of connections. */
        private val live: MutableSet<PhoneBluetooth> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
        /** Names seen in scans (address -> name), so the list of connections can show them. */
        val names = ConcurrentHashMap<String, String>()

        /** Bluetooth serial instruments' connections (BtSppTransport), for the same list and Disconnect. */
        internal val sppLive: MutableSet<BtSppTransport> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())

        private fun spp() = synchronized(sppLive) { sppLive.toList() }

        /** The connections open now, of every running bluetooth driver and Bluetooth serial instrument (addresses). */
        fun openConnections(): List<String> =
            (synchronized(live) { live.toList() }.flatMap { it.connected() } + spp().filter { it.isOpen }.map { it.address }).distinct().sorted()

        /** How [address] is connected now: "le", "classic", or null. */
        fun kindOf(address: String): String? {
            val srcs = synchronized(live) { live.toList() }
            return when {
                srcs.any { address in it.gatts.keys } -> "le"
                srcs.any { address in it.sockets.keys } || spp().any { it.address == address && it.isOpen } -> "classic"
                else -> null
            }
        }

        /** The devices paired with this phone in Android's Bluetooth settings (address, name, type); empty without the permission. */
        @SuppressLint("MissingPermission") // checked first
        fun paired(ctx: Context): List<BtDevice> {
            if (!hasPermission(ctx)) return emptyList()
            val a = ctx.service<BluetoothManager>(Context.BLUETOOTH_SERVICE)?.adapter ?: return emptyList()
            return try {
                a.bondedDevices.orEmpty().map { d ->
                    BtDevice(d.address.uppercase(), d.name, when (d.type) { BluetoothDevice.DEVICE_TYPE_LE -> "le"; BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"; else -> "classic" }, paired = true)
                }.sortedBy { it.name ?: it.address }
            } catch (e: SecurityException) { emptyList() }
        }

        /** Disconnect in the app: [address]'s connections, or all, end at once. */
        fun disconnectNow(address: String?) {
            val a = address?.uppercase()
            synchronized(live) { live.toList() }.forEach { src ->
                if (a == null) { src.stops.incrementAndGet(); src.connecting.keys.toList().forEach { c -> try { c.close() } catch (e: Exception) {} } }
                (if (a == null) src.connected() else listOf(a)).forEach { src.close(it) }
            }
            // a serial instrument opens its connection again with its next request
            spp().filter { a == null || it.address == a }.forEach { it.close() }
        }

        private const val MAX_MTU = 517
        private const val CONNECT_TIMEOUT_MS = 15_000L
        private const val OP_TIMEOUT_MS = 10_000L
        private const val MAX_READ = 64 * 1024
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val BASE = "-0000-1000-8000-00805f9b34fb"

        /** "180f" or "0000180f-..." or a full UUID. */
        fun uuid(s: String): UUID {
            val t = s.trim().lowercase().removePrefix("0x")
            return try {
                when (t.length) {
                    4 -> UUID.fromString("0000$t$BASE")
                    8 -> UUID.fromString("$t$BASE")
                    else -> UUID.fromString(t)
                }
            } catch (e: IllegalArgumentException) { throw IOException("'$s' is not a UUID (e.g. 180f, or 0000180f-0000-1000-8000-00805f9b34fb)") }
        }

        /** Standard UUIDs as their short form (180f), others in full. */
        fun short(u: UUID): String {
            val s = u.toString().lowercase()
            return if (s.endsWith(BASE) && s.startsWith("0000")) s.substring(4, 8) else s
        }

        fun props(p: Int) = buildList {
            if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) add("read")
            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) add("write")
            if (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) add("write_no_response")
            if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) add("notify")
            if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) add("indicate")
        }

        /** What Android needs for benchlink's Bluetooth: Android 12+ "nearby devices"; 6 to 11 the position (for scanning). */
        fun permissions(): Array<String> = when {
            Build.VERSION.SDK_INT >= 31 -> arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            Build.VERSION.SDK_INT >= 23 -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            else -> emptyArray()
        }

        fun hasPermission(ctx: Context) = permissions().all { ctx.hasPermission(it) }
    }
}

/**
 * A classic Bluetooth serial (SPP) device as a serial instrument behind the phone (an HC-05 module,
 * a meter; docs/DEVICE_MODEL.md section 2): the serial driver's port, over RFCOMM to [address].
 * Paired in Android's Bluetooth settings first.
 */
@SuppressLint("MissingPermission") // open() checks the permission first, with a message saying where to allow it
class BtSppTransport(private val ctx: Context, val address: String) : io.github.angeeinstein.benchlink.core.ByteTransport {
    @Volatile private var socket: BluetoothSocket? = null
    /** The socket while it connects: close() (pause, a stop, Disconnect) ends that too. */
    @Volatile private var pending: BluetoothSocket? = null
    /** Counts close(): a connection that finishes after one is closed at once, not kept. */
    private val closes = java.util.concurrent.atomic.AtomicInteger()
    override val name get() = "Bluetooth $address"
    override val isOpen get() = socket?.isConnected == true

    init { synchronized(PhoneBluetooth.sppLive) { PhoneBluetooth.sppLive += this } }

    override suspend fun open(): Unit = withContext(Dispatchers.IO) {
        if (!PhoneBluetooth.hasPermission(ctx)) throw io.github.angeeinstein.benchlink.core.ScpiException("Bluetooth is not allowed yet: open the benchlink app, This phone, Bluetooth, and allow it")
        val adapter = ctx.service<BluetoothManager>(Context.BLUETOOTH_SERVICE)?.adapter
            ?: throw io.github.angeeinstein.benchlink.core.ScpiException("this phone has no Bluetooth")
        if (!adapter.isEnabled) throw io.github.angeeinstein.benchlink.core.ScpiException("Bluetooth is switched off on the phone")
        adapter.cancelDiscovery() // discovery slows a connection down a lot
        val gen = closes.get()
        val s = adapter.getRemoteDevice(address).createRfcommSocketToServiceRecord(SPP_UUID)
        pending = s
        try {
            s.connect() // blocks; close() from another thread (pending) ends it
        } catch (e: IOException) {
            try { s.close() } catch (x: IOException) {}
            throw io.github.angeeinstein.benchlink.core.ScpiException("$address: serial connection failed (paired in Android's Bluetooth settings? switched on, in range?): ${e.message}")
        } finally {
            pending = null
        }
        synchronized(this@BtSppTransport) {
            // closed while it connected (paused, stopped, disconnected): not kept
            if (closes.get() != gen || !coroutineContext.isActive) {
                try { s.close() } catch (x: IOException) {}
                throw io.github.angeeinstein.benchlink.core.ScpiException("$address: closed while connecting")
            }
            socket = s
        }
    }

    override suspend fun read(buf: ByteArray, timeoutMs: Int): Int = withContext(Dispatchers.IO) {
        val s = socket ?: return@withContext -1
        val end = System.currentTimeMillis() + timeoutMs
        try {
            var got = 0
            while (got == 0) {
                val n = s.inputStream.available()
                if (n > 0) got = s.inputStream.read(buf, 0, minOf(n, buf.size))
                else if (System.currentTimeMillis() >= end) break
                else delay(5)
            }
            got
        } catch (e: IOException) {
            close(); -1
        }
    }

    override suspend fun write(data: ByteArray): Unit = withContext(Dispatchers.IO) {
        val s = socket ?: throw io.github.angeeinstein.benchlink.core.ScpiException("$address: not connected")
        try {
            s.outputStream.apply { write(data); flush() }
        } catch (e: IOException) {
            close()
            throw io.github.angeeinstein.benchlink.core.ScpiException("$address: the serial connection broke: ${e.message}")
        }
    }

    override fun close() {
        synchronized(this) {
            closes.incrementAndGet()
            pending?.let { try { it.close() } catch (e: IOException) {} }
            socket?.let { try { it.close() } catch (e: IOException) {} }
            socket = null
        }
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    }
}
