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
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import io.github.angeeinstein.benchlink.core.BluetoothSource
import io.github.angeeinstein.benchlink.core.BtDevice
import io.github.angeeinstein.benchlink.core.BtNotification
import io.github.angeeinstein.benchlink.core.BtService
import io.github.angeeinstein.benchlink.core.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
 * needs it) and classic serial (SPP) through RFCOMM. Only addresses the owner allowed in the app's
 * Phone tab are connected; the driver checks that before every call.
 */
@SuppressLint("MissingPermission") // the driver checks problem() (adapter, switched on, permission) before every call
class PhoneBluetooth(private val ctx: Context) : BluetoothSource {
    override val backend = "android"
    private val adapter: BluetoothAdapter? = ctx.service<BluetoothManager>(Context.BLUETOOTH_SERVICE)?.adapter
    private val gatts = ConcurrentHashMap<String, Gatt>()
    private val sockets = ConcurrentHashMap<String, BluetoothSocket>()
    private val connectLock = Mutex()

    override fun problem(): String? = when {
        adapter == null -> "this phone has no Bluetooth"
        !hasPermission(ctx) -> "Bluetooth is not allowed yet: open the benchlink app, Phone tab, Bluetooth, and allow it"
        !adapter.isEnabled -> "Bluetooth is switched off on the phone"
        else -> null
    }

    override fun allowed(): Set<String> = Settings.btAllowed(ctx)

    // -- scanning ------------------------------------------------------------------------------------
    @SuppressLint("MissingPermission") // problem() checked it
    override suspend fun scan(seconds: Double): List<BtDevice> {
        val a = adapter ?: throw IOException("this phone has no Bluetooth")
        val found = ConcurrentHashMap<String, BtDevice>()
        for (d in a.bondedDevices.orEmpty()) found[d.address] = BtDevice(d.address, d.name, typeOf(d), paired = true)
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
                found[d.address] = (old ?: BtDevice(d.address, d.name, typeOf(d))).copy(name = d.name ?: old?.name, rssi = rssi ?: old?.rssi, type = if (old != null && old.type == "le") "dual" else typeOf(d))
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
        return found.values.toList()
    }

    private fun typeOf(d: BluetoothDevice) = when (d.type) {
        BluetoothDevice.DEVICE_TYPE_LE -> "le"
        BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
        else -> "classic"
    }

    // -- Bluetooth LE --------------------------------------------------------------------------------
    /** One device's GATT connection: its operations one after the other, each answered by its callback. */
    private inner class Gatt(val address: String) : BluetoothGattCallback() {
        lateinit var gatt: BluetoothGatt
        val op = Mutex()
        @Volatile var connected = CompletableDeferred<Boolean>()
        @Volatile var discovered = CompletableDeferred<Int>()
        @Volatile var pending: CompletableDeferred<Pair<Int, ByteArray?>>? = null
        @Volatile var sink: ((ByteArray) -> Unit)? = null

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) connected.complete(true)
            else {
                connected.complete(false)
                pending?.complete(-1 to null)
                gatts.remove(address, this)
                try { g.close() } catch (e: Exception) {}
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { discovered.complete(status) }

        @Deprecated("before Android 13")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION") pending?.complete(status to c.value)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            pending?.complete(status to value)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { pending?.complete(status to null) }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { pending?.complete(status to null) }

        @Deprecated("before Android 13")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") c.value?.let { v -> sink?.invoke(v.copyOf()) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) { sink?.invoke(value.copyOf()) }

        /** Starts an operation ([start] false: Android refused it at once) and waits for its callback. */
        suspend fun call(what: String, start: () -> Boolean): Pair<Int, ByteArray?> {
            val d = CompletableDeferred<Pair<Int, ByteArray?>>()
            pending = d
            try {
                if (!start()) throw IOException("$what: Android refused the request (busy or not allowed)")
                val r = withTimeoutOrNull(OP_TIMEOUT_MS) { d.await() } ?: throw IOException("$what: no answer from $address within ${OP_TIMEOUT_MS / 1000} s")
                if (r.first == -1) throw IOException("$what: $address disconnected")
                if (r.first != BluetoothGatt.GATT_SUCCESS) throw IOException("$what: the device answered with error ${r.first}")
                return r
            } finally {
                pending = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun gatt(address: String): Gatt = connectLock.withLock {
        gatts[address]?.let { return it }
        val dev = adapter?.getRemoteDevice(address) ?: throw IOException("no Bluetooth")
        val g = Gatt(address)
        g.gatt = withContext(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= 23) dev.connectGatt(ctx, false, g, BluetoothDevice.TRANSPORT_LE) else dev.connectGatt(ctx, false, g)
        } ?: throw IOException("could not connect to $address")
        val ok = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { g.connected.await() } ?: false
        if (!ok) { try { g.gatt.close() } catch (e: Exception) {}; throw IOException("$address did not connect within ${CONNECT_TIMEOUT_MS / 1000} s (in range? switched on? connected to another phone?)") }
        if (!g.gatt.discoverServices()) throw IOException("$address: could not ask for its services")
        val st = withTimeoutOrNull(OP_TIMEOUT_MS) { g.discovered.await() } ?: throw IOException("$address did not list its services in time")
        if (st != BluetoothGatt.GATT_SUCCESS) throw IOException("$address: listing its services failed (error $st)")
        Log.i("benchlink.bluetooth", "connected to $address (Bluetooth LE)")
        gatts[address] = g
        g
    }

    private fun characteristic(g: Gatt, service: String, characteristic: String): BluetoothGattCharacteristic {
        val s = g.gatt.getService(uuid(service)) ?: throw IOException("${g.address} has no service $service (see ble_services)")
        return s.getCharacteristic(uuid(characteristic)) ?: throw IOException("service $service has no characteristic $characteristic")
    }

    override suspend fun services(address: String): List<BtService> {
        val g = gatt(address)
        return g.gatt.services.map { s ->
            BtService(short(s.uuid), s.characteristics.map { c -> short(c.uuid) to props(c.properties) })
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun read(address: String, service: String, characteristic: String): ByteArray {
        val g = gatt(address)
        return g.op.withLock {
            val c = characteristic(g, service, characteristic)
            g.call("read") { g.gatt.readCharacteristic(c) }.second ?: ByteArray(0)
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun write(address: String, service: String, characteristic: String, data: ByteArray, withResponse: Boolean) {
        val g = gatt(address)
        g.op.withLock {
            val c = characteristic(g, service, characteristic)
            val type = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            g.call("write") {
                if (Build.VERSION.SDK_INT >= 33) g.gatt.writeCharacteristic(c, data, type) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                else {
                    @Suppress("DEPRECATION")
                    c.value = data
                    c.writeType = type
                    @Suppress("DEPRECATION")
                    g.gatt.writeCharacteristic(c)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun listen(address: String, service: String, characteristic: String, seconds: Double, max: Int): List<BtNotification> {
        val g = gatt(address)
        val got = java.util.Collections.synchronizedList(mutableListOf<BtNotification>())
        val full = CompletableDeferred<Unit>()
        val t0 = System.nanoTime()
        g.op.withLock {
            val c = characteristic(g, service, characteristic)
            val cccd = c.getDescriptor(CCCD) ?: throw IOException("characteristic $characteristic cannot notify (no client configuration)")
            val indicate = c.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 && c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0
            val on = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.sink = { v -> if (got.size < max) got += BtNotification((System.nanoTime() - t0) / 1e9, v); if (got.size >= max) full.complete(Unit) }
            try {
                if (!g.gatt.setCharacteristicNotification(c, true)) throw IOException("characteristic $characteristic: notifications refused")
                g.call("subscribe") { writeDescriptor(g.gatt, cccd, on) }
                withTimeoutOrNull((seconds * 1000).toLong()) { full.await() }
            } finally {
                g.sink = null
                try {
                    g.gatt.setCharacteristicNotification(c, false)
                    g.call("unsubscribe") { writeDescriptor(g.gatt, cccd, BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE) }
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
        val sock = sockets[address] ?: connectLock.withLock {
            sockets[address] ?: run {
                val dev = adapter?.getRemoteDevice(address) ?: throw IOException("no Bluetooth")
                adapter.cancelDiscovery() // discovery slows a connection down a lot
                val s = dev.createRfcommSocketToServiceRecord(SPP)
                try { s.connect() } catch (e: IOException) {
                    try { s.close() } catch (x: IOException) {}
                    throw IOException("$address: serial connection failed (paired in Android's Bluetooth settings? switched on?): ${e.message}")
                }
                Log.i("benchlink.bluetooth", "connected to $address (serial)")
                sockets[address] = s
                s
            }
        }
        try {
            if (data != null && data.isNotEmpty()) sock.outputStream.apply { write(data); flush() }
            val out = java.io.ByteArrayOutputStream()
            val inp = sock.inputStream
            val end = System.currentTimeMillis() + (readS * 1000).toLong()
            val buf = ByteArray(1024)
            while (System.currentTimeMillis() < end && out.size() < MAX_READ) {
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

    @SuppressLint("MissingPermission")
    override suspend fun disconnect(address: String?) {
        val gs = if (address == null) gatts.values.toList() else listOfNotNull(gatts[address])
        for (g in gs) { gatts.remove(g.address); try { g.gatt.disconnect(); g.gatt.close() } catch (e: Exception) {} }
        val ss = if (address == null) sockets.entries.toList() else sockets.entries.filter { it.key == address }
        for ((k, s) in ss) { sockets.remove(k); try { s.close() } catch (e: IOException) {} }
    }

    companion object {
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
