package io.github.angeeinstein.benchlink.app

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import io.github.angeeinstein.benchlink.core.ByteTransport
import io.github.angeeinstein.benchlink.core.ScpiException
import io.github.angeeinstein.benchlink.core.SerialSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * A USB serial adapter on the phone's USB port (USB host, an OTG cable), through Android's USB API:
 * CDC-ACM (Arduino, ESP32-S2/S3/C3 native USB, many instruments), Silicon Labs CP210x, WCH CH340/CH341
 * and FTDI chips. One device per adapter; the app needs the owner's OK for each adapter (Android asks
 * once, see [requestPermission]).
 */
class UsbSerialTransport(private val ctx: Context, private val settings: SerialSettings) : ByteTransport {
    private val usb = ctx.service<UsbManager>(Context.USB_SERVICE)
    private var device: UsbDevice? = null
    private var conn: UsbDeviceConnection? = null
    private var claimed = mutableListOf<UsbInterface>()
    private var inEp: UsbEndpoint? = null
    private var outEp: UsbEndpoint? = null
    private var chip = Chip.CDC
    private val raw = ByteArray(1024) // one packet (at most 512 bytes at high speed)

    override val name: String get() = device?.let { "USB serial ${chip.label} ${hex(it.vendorId)}:${hex(it.productId)}" } ?: "USB serial"
    override val isOpen: Boolean get() = conn != null && device?.let { d -> usb?.deviceList?.values?.any { it.deviceName == d.deviceName } } == true

    override suspend fun open() = withContext(Dispatchers.IO) {
        close()
        val mgr = usb ?: throw ScpiException("this phone has no USB host support (USB OTG)")
        val d = find(mgr, settings.usb)
            ?: throw ScpiException(if (settings.usb.isEmpty()) "no USB serial adapter found: connect it with an OTG cable (the phone must support USB OTG)"
                else "USB serial adapter ${settings.usb} not found: is it connected (OTG cable)?")
        if (!mgr.hasPermission(d)) throw ScpiException("benchlink may not use the USB adapter ${hex(d.vendorId)}:${hex(d.productId)} yet: open the app and tap Allow USB device (or reconnect it and choose benchlink)")
        val c = mgr.openDevice(d) ?: throw ScpiException("cannot open the USB adapter (in use by another app?)")
        chip = chipOf(d)
        try {
            setUp(d, c)
        } catch (e: IOException) {
            for (i in claimed) c.releaseInterface(i)
            claimed.clear(); c.close()
            throw ScpiException("USB serial adapter ${chip.label}: ${e.message}")
        }
        device = d
        conn = c
    }

    override suspend fun read(buf: ByteArray, timeoutMs: Int): Int = withContext(Dispatchers.IO) {
        val c = conn ?: throw IOException("not connected")
        val ep = inEp!!
        val mps = ep.maxPacketSize
        require(buf.size >= mps) { "read buffer smaller than a USB packet" }
        // One packet per transfer: a transfer of several packets that times out returns -1 and loses
        // the packets it already had. After the first packet, the ones right behind it (1 ms).
        val skip = if (chip == Chip.FTDI) 2 else 0 // FTDI: every packet starts with two status bytes
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(1) * 1_000_000L
        var out = 0
        while (buf.size - out >= mps) {
            val leftNs = deadline - System.nanoTime()
            if (out == 0 && leftNs <= 0) break
            val wait = if (out > 0) 1 else ((leftNs + 999_999) / 1_000_000).toInt() // rounded up: a 1 ms read still asks
            val n = c.bulkTransfer(ep, raw, mps, wait)
            if (n < 0) {
                // a timeout, or the adapter is gone (unplugged)
                if (out == 0 && !isOpen) return@withContext -1
                break
            }
            val len = n - skip
            if (len > 0) { System.arraycopy(raw, skip, buf, out, len); out += len }
            if (n < mps && out > 0) break // a short packet ends what the adapter has now
        }
        out
    }

    override suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
        val c = conn ?: throw IOException("not connected")
        var off = 0
        while (off < data.size) {
            val len = minOf(data.size - off, 16 * 1024)
            val n = c.bulkTransfer(outEp!!, data, off, len, 2000)
            if (n <= 0) throw IOException("the USB adapter took no data (unplugged?)")
            off += n
        }
    }

    override fun close() {
        val c = conn ?: return
        conn = null
        for (i in claimed) try { c.releaseInterface(i) } catch (_: Exception) {}
        claimed.clear()
        c.close()
    }

    // -- set-up per chip ---------------------------------------------------------------------------

    private fun setUp(d: UsbDevice, c: UsbDeviceConnection) {
        when (chip) {
            Chip.CDC -> setUpCdc(d, c)
            else -> {
                val iface = d.getInterface(0)
                claim(c, iface)
                bulkEndpoints(iface)
                when (chip) {
                    Chip.CP210X -> setUpCp210x(c, iface.id)
                    Chip.CH34X -> setUpCh34x(c)
                    Chip.FTDI -> setUpFtdi(c, iface.id, d.interfaceCount > 1)
                    Chip.CDC -> {}
                }
            }
        }
    }

    private fun claim(c: UsbDeviceConnection, i: UsbInterface) {
        if (!c.claimInterface(i, true)) throw IOException("cannot claim its interface ${i.id}")
        claimed += i
    }

    private fun bulkEndpoints(i: UsbInterface) {
        for (k in 0 until i.endpointCount) {
            val ep = i.getEndpoint(k)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
        }
        if (inEp == null || outEp == null) throw IOException("no bulk endpoints")
    }

    private fun ctrl(c: UsbDeviceConnection, type: Int, request: Int, value: Int, index: Int, data: ByteArray? = null) {
        val n = c.controlTransfer(type, request, value, index, data, data?.size ?: 0, 1000)
        if (n < 0) throw IOException("control request 0x${Integer.toHexString(request)} failed")
    }

    private fun setUpCdc(d: UsbDevice, c: UsbDeviceConnection) {
        var control: UsbInterface? = null
        var data: UsbInterface? = null
        for (k in 0 until d.interfaceCount) {
            val i = d.getInterface(k)
            if (i.interfaceClass == UsbConstants.USB_CLASS_COMM && control == null) control = i
            if (i.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && data == null) data = i
        }
        val dataIf = data ?: throw IOException("no CDC data interface")
        control?.let { claim(c, it) }
        claim(c, dataIf)
        bulkEndpoints(dataIf)
        val ctl = control?.id ?: return // a device without the control interface: no line settings
        val stop = when (settings.stopBits) { 1 -> 0; 15 -> 1; else -> 2 }
        val parity = listOf("none", "odd", "even", "mark", "space").indexOf(settings.parity)
        val b = settings.baud
        ctrl(c, 0x21, 0x20, 0, ctl, byteArrayOf(b.toByte(), (b shr 8).toByte(), (b shr 16).toByte(), (b shr 24).toByte(), stop.toByte(), parity.toByte(), settings.dataBits.toByte()))
        ctrl(c, 0x21, 0x22, 0x03, ctl) // DTR and RTS on: many boards only send with DTR set
    }

    private fun setUpCp210x(c: UsbDeviceConnection, iface: Int) {
        ctrl(c, 0x41, 0x00, 0x0001, iface) // IFC_ENABLE
        val b = settings.baud
        ctrl(c, 0x41, 0x1E, 0, iface, byteArrayOf(b.toByte(), (b shr 8).toByte(), (b shr 16).toByte(), (b shr 24).toByte()))
        val parity = listOf("none", "odd", "even", "mark", "space").indexOf(settings.parity)
        val stop = when (settings.stopBits) { 1 -> 0; 15 -> 1; else -> 2 }
        ctrl(c, 0x41, 0x03, (settings.dataBits shl 8) or (parity shl 4) or stop, iface) // SET_LINE_CTL
        ctrl(c, 0x41, 0x07, 0x0303, iface) // SET_MHS: DTR and RTS on
    }

    private fun setUpCh34x(c: UsbDeviceConnection) {
        fun out(req: Int, value: Int, index: Int) = ctrl(c, 0x40, req, value, index)
        fun inp(req: Int, value: Int) = ctrl(c, 0xC0, req, value, 0, ByteArray(2))
        if (settings.stopBits == 15) throw IOException("CH340 has no 1.5 stop bits")
        inp(0x5f, 0)
        out(0xa1, 0, 0)
        ch34xBaud(c)
        inp(0x95, 0x2518)
        out(0x9a, 0x2518, 0x80 or 0x40 or 0x03) // 8N1 while setting up
        var lcr = 0x80 or 0x40 or (settings.dataBits - 5)
        lcr = lcr or when (settings.parity) { "odd" -> 0x08; "even" -> 0x18; "mark" -> 0x28; "space" -> 0x38; else -> 0 }
        if (settings.stopBits == 2) lcr = lcr or 0x04
        inp(0x95, 0x0706)
        out(0xa1, 0x501f, 0xd90a)
        ch34xBaud(c)
        out(0x9a, 0x2518, lcr) // after the init requests, as usb-serial-for-android does
        out(0xa4, ((1 shl 5) or (1 shl 6)).inv() and 0xffff, 0) // DTR and RTS on (active low)
    }

    private fun ch34xBaud(c: UsbDeviceConnection) {
        val baud = settings.baud
        var factor: Long
        var divisor: Int
        if (baud == 921600) { divisor = 7; factor = 0xf300 } else {
            factor = 1532620800L / baud
            divisor = 3
            while (factor > 0xfff0 && divisor > 0) { factor = factor shr 3; divisor-- }
            if (factor > 0xfff0) throw IOException("CH340 cannot do $baud baud")
            factor = 0x10000 - factor
        }
        divisor = divisor or 0x0080
        ctrl(c, 0x40, 0x9a, 0x1312, ((factor and 0xff00).toInt()) or divisor)
        ctrl(c, 0x40, 0x9a, 0x0f2c, (factor and 0xff).toInt())
    }

    private fun setUpFtdi(c: UsbDeviceConnection, iface: Int, multiPort: Boolean) {
        val port = iface + 1
        ctrl(c, 0x40, 0, 0, port) // reset
        ctrl(c, 0x40, 1, 0x0303, port) // DTR and RTS on
        val baud = settings.baud
        if (baud > 3_500_000) throw IOException("FTDI: $baud baud is too fast")
        var div: Int
        var sub: Int
        when {
            baud >= 2_500_000 -> { div = 0; sub = 0 }
            baud >= 1_750_000 -> { div = 1; sub = 0 }
            else -> {
                div = ((48_000_000 / baud) + 1) shr 1
                sub = div and 7
                div = div shr 3
                if (div > 0x3fff) throw IOException("FTDI cannot do $baud baud")
            }
        }
        var value = div
        var index = 0
        when (sub) {
            4 -> value = value or 0x4000; 2 -> value = value or 0x8000; 1 -> value = value or 0xc000
            3 -> index = 1; 5 -> { value = value or 0x4000; index = 1 }; 6 -> { value = value or 0x8000; index = 1 }; 7 -> { value = value or 0xc000; index = 1 }
        }
        if (multiPort) index = (index shl 8) or port
        ctrl(c, 0x40, 3, value, index)
        val parity = listOf("none", "odd", "even", "mark", "space").indexOf(settings.parity)
        val stop = when (settings.stopBits) { 1 -> 0; 15 -> 1; else -> 2 }
        ctrl(c, 0x40, 4, settings.dataBits or (parity shl 8) or (stop shl 11), port)
        ctrl(c, 0x40, 9, 1, port) // latency timer 1 ms: answers arrive at once
    }

    enum class Chip(val label: String) { CDC("CDC-ACM"), CP210X("CP210x"), CH34X("CH34x"), FTDI("FTDI") }

    companion object {
        private val VENDOR_CHIPS = mapOf(0x10c4 to Chip.CP210X, 0x1a86 to Chip.CH34X, 0x0403 to Chip.FTDI)

        fun hex(v: Int) = String.format(java.util.Locale.ROOT, "%04x", v)

        /** A CDC data interface, and no CDC control interface other than ACM (not a USB network adapter, CDC-ECM/NCM). */
        private fun hasCdcData(d: UsbDevice): Boolean {
            val ifaces = (0 until d.interfaceCount).map { d.getInterface(it) }
            return ifaces.any { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA } &&
                ifaces.none { it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass != 2 }
        }

        fun chipOf(d: UsbDevice): Chip = if (hasCdcData(d)) Chip.CDC else VENDOR_CHIPS[d.vendorId] ?: Chip.CDC

        /** Serial adapters this app can drive: a CDC data interface, or a known chip vendor. */
        fun isSerial(d: UsbDevice) = hasCdcData(d) || d.vendorId in VENDOR_CHIPS

        /** The adapter [want] ("vid:pid", hex) or, when empty, the first serial adapter. */
        fun find(mgr: UsbManager, want: String): UsbDevice? {
            val all = mgr.deviceList.values.sortedBy { it.deviceName }
            if (want.isEmpty()) return all.firstOrNull { isSerial(it) }
            val (v, p) = want.lowercase().split(":")
            return all.firstOrNull { hex(it.vendorId) == v && hex(it.productId) == p }
        }

        /** Serial adapters connected now that the app may not use yet. */
        fun withoutPermission(ctx: Context): List<UsbDevice> {
            val mgr = ctx.service<UsbManager>(Context.USB_SERVICE) ?: return emptyList()
            return mgr.deviceList.values.filter { (isSerial(it) || UsbTmcBulk.isTmc(it)) && !mgr.hasPermission(it) }
        }

        /** Android's question "Allow benchlink to access the USB device?"; asked from the visible app. */
        fun requestPermission(ctx: Context, d: UsbDevice) {
            val mgr = ctx.service<UsbManager>(Context.USB_SERVICE) ?: return
            // Android 12+ needs a mutable intent here (it adds the result); explicit, as Android 14 requires
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(ctx, 0, Intent("io.github.angeeinstein.benchlink.USB_PERMISSION").setPackage(ctx.packageName), flags)
            mgr.requestPermission(d, pi)
        }
    }
}

/**
 * A USBTMC instrument's bulk endpoints at the phone's USB port (interface class 0xFE, subclass 3:
 * Rigol, Siglent, Keysight, ... over a plain USB cable) for UsbtmcTransport.
 */
class UsbTmcBulk(private val ctx: Context, private val want: String) : io.github.angeeinstein.benchlink.core.UsbBulk {
    private val usb = ctx.service<UsbManager>(Context.USB_SERVICE)
    private var device: UsbDevice? = null
    private var conn: UsbDeviceConnection? = null
    private var iface: UsbInterface? = null
    private var inEp: UsbEndpoint? = null
    private var outEp: UsbEndpoint? = null

    override val name: String get() = device?.let { "USBTMC ${it.productName ?: "instrument"} ${UsbSerialTransport.hex(it.vendorId)}:${UsbSerialTransport.hex(it.productId)}" } ?: "USBTMC"
    override val isOpen: Boolean get() = conn != null && device?.let { d -> usb?.deviceList?.values?.any { it.deviceName == d.deviceName } } == true
    override val maxPacket: Int get() = inEp?.maxPacketSize ?: 64

    override suspend fun open() = withContext(Dispatchers.IO) {
        close()
        val mgr = usb ?: throw ScpiException("this phone has no USB host support (USB OTG)")
        val d = find(mgr, want) ?: throw ScpiException(if (want.isEmpty()) "no USBTMC instrument found: connect it with a USB cable through an OTG adapter" else "USBTMC instrument $want not found: is it connected (OTG)?")
        if (!mgr.hasPermission(d)) throw ScpiException("benchlink may not use the instrument ${UsbSerialTransport.hex(d.vendorId)}:${UsbSerialTransport.hex(d.productId)} yet: open the app and tap Allow USB device (or reconnect it and choose benchlink)")
        val i = tmcInterface(d) ?: throw ScpiException("the device has no USBTMC interface")
        val c = mgr.openDevice(d) ?: throw ScpiException("cannot open the instrument (in use by another app?)")
        if (!c.claimInterface(i, true)) { c.close(); throw ScpiException("cannot claim the instrument's USBTMC interface") }
        for (k in 0 until i.endpointCount) {
            val e = i.getEndpoint(k)
            if (e.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (e.direction == UsbConstants.USB_DIR_IN) inEp = e else outEp = e
        }
        if (inEp == null || outEp == null) { c.releaseInterface(i); c.close(); throw ScpiException("the USBTMC interface has no bulk endpoints") }
        device = d; conn = c; iface = i
    }

    override suspend fun out(data: ByteArray) = withContext(Dispatchers.IO) {
        val c = conn ?: throw IOException("not connected")
        var off = 0
        while (off < data.size) {
            val n = c.bulkTransfer(outEp!!, data, off, minOf(data.size - off, 16 * 1024), 3000)
            if (n <= 0) throw IOException("the instrument took no data (unplugged? busy?)")
            off += n
        }
    }

    override suspend fun inPacket(buf: ByteArray, timeoutMs: Int): Int = withContext(Dispatchers.IO) {
        val c = conn ?: throw IOException("not connected")
        val n = c.bulkTransfer(inEp!!, buf, minOf(buf.size, inEp!!.maxPacketSize), timeoutMs.coerceAtLeast(1))
        if (n < 0) { if (!isOpen) -1 else 0 } else n
    }

    override fun close() {
        val c = conn ?: return
        conn = null
        iface?.let { try { c.releaseInterface(it) } catch (_: Exception) {} }
        try { c.close() } catch (_: Exception) {}
        iface = null; inEp = null; outEp = null; device = null
    }

    companion object {
        fun tmcInterface(d: UsbDevice): UsbInterface? = (0 until d.interfaceCount).map { d.getInterface(it) }
            .firstOrNull { it.interfaceClass == 0xFE && it.interfaceSubclass == 3 }

        fun isTmc(d: UsbDevice) = tmcInterface(d) != null

        /** The instrument [want] ("vid:pid", hex) or, when empty, the first USBTMC instrument. */
        fun find(mgr: UsbManager, want: String): UsbDevice? {
            val all = mgr.deviceList.values.filter { isTmc(it) }.sortedBy { it.deviceName }
            if (want.isEmpty()) return all.firstOrNull()
            val (v, p) = want.lowercase().split(":").let { it[0] to it.getOrElse(1) { "" } }
            return all.firstOrNull { UsbSerialTransport.hex(it.vendorId) == v && UsbSerialTransport.hex(it.productId) == p }
        }
    }
}
