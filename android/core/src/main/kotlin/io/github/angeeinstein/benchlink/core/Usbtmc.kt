package io.github.angeeinstein.benchlink.core

import java.io.IOException

/**
 * The bulk endpoints of a USBTMC instrument (USB Test and Measurement Class: Rigol, Siglent,
 * Keysight, ... over a plain USB cable): the phone's USB port in the app, a simulated instrument in
 * tests. One transfer out at a time; packets in one by one.
 */
interface UsbBulk {
    val name: String
    val isOpen: Boolean
    /** The size of one packet in (64 at full speed, 512 at high speed). */
    val maxPacket: Int
    suspend fun open()
    /** One whole transfer out; an [IOException] when the instrument took nothing. */
    suspend fun out(data: ByteArray)
    /** One packet in: its length, 0 when none came within [timeoutMs], -1 when the instrument is gone. */
    suspend fun inPacket(buf: ByteArray, timeoutMs: Int): Int
    fun close()
}

/**
 * SCPI over USBTMC as a byte stream for [ScpiClient]: every write is one message to the instrument
 * (DEV_DEP_MSG_OUT, end of message set). After a query (a command with '?') the answer is asked for
 * (REQUEST_DEV_DEP_MSG_IN) and taken from the instrument's packets until its end of message; without a
 * query nothing is asked for, so reading then simply finds nothing (as on a quiet serial line).
 */
class UsbtmcTransport(private val bulk: UsbBulk, private val maxTransfer: Int = 1 shl 20) : ByteTransport {
    override val name: String get() = bulk.name
    override val isOpen: Boolean get() = bulk.isOpen

    private var tag = 0
    /** An answer is due (a query was sent and its end of message has not come yet). */
    private var expect = false
    /** A request for the answer is out; its transfer is being read. */
    private var requested = false
    private var header: ByteArray? = null
    private var size = 0
    private var eom = false
    /** The tag of the request waiting for its answer; a transfer with another tag answers an older one. */
    private var reqTag = -1
    private var staleTransfer = false
    private val got = java.io.ByteArrayOutputStream()
    /** Answer bytes not handed to the reader yet. */
    private val ready = java.util.ArrayDeque<Byte>()
    private val packet = ByteArray(1024)

    override suspend fun open() {
        reset()
        bulk.open()
    }

    private fun reset() {
        expect = false; requested = false; header = null; size = 0; eom = false; reqTag = -1; staleTransfer = false
        got.reset(); ready.clear()
    }

    private fun nextTag(): Int {
        tag = tag % 255 + 1
        return tag
    }

    private fun headerOf(msgId: Int, t: Int, size: Int, attr: Int) = byteArrayOf(
        msgId.toByte(), t.toByte(), (t.inv() and 0xff).toByte(), 0,
        size.toByte(), (size shr 8).toByte(), (size shr 16).toByte(), (size shr 24).toByte(),
        attr.toByte(), 0, 0, 0,
    )

    override suspend fun write(data: ByteArray) {
        if (data.isEmpty()) return
        val t = nextTag()
        val pad = (4 - data.size % 4) % 4
        bulk.out(headerOf(DEV_DEP_MSG_OUT, t, data.size, 0x01) + data + ByteArray(pad))
        // a new command: what is left of an earlier answer is not this one's. A transfer cut short
        // keeps its framing (its remaining packets have no header to know them by): the next read
        // finishes it and drops it
        ready.clear(); requested = false
        if (header != null) staleTransfer = true else got.reset()
        // an answer comes for any query in it, also after a setting (":WAV:SOUR CHAN1;:WAV:SOUR?")
        expect = ScpiText.expectsAnswer(String(data, Charsets.UTF_8).trim())
    }

    override suspend fun read(buf: ByteArray, timeoutMs: Int): Int {
        if (ready.isEmpty()) {
            if (!expect) return 0
            val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(1) * 1_000_000L
            var first = true
            // at least one packet is waited for (a 1 ms read that only drains must still drain)
            fun left(): Int = ((deadline - System.nanoTime()) / 1_000_000).toInt().let { if (first) it.coerceAtLeast(1) else it }.also { first = false }
            // the rest of an earlier answer's transfer, cut short by a new command, comes first
            while (header != null && staleTransfer) {
                val l = left()
                if (l <= 0) return 0
                val n = bulk.inPacket(packet, l)
                if (n < 0) return -1
                if (n == 0) return 0
                take(packet, n)
            }
            if (!requested) {
                val t = nextTag()
                bulk.out(headerOf(REQUEST_DEV_DEP_MSG_IN, t, maxTransfer, 0))
                requested = true; header = null; got.reset(); size = 0; eom = false; reqTag = t
            }
            while (requested) {
                val l = left()
                if (l <= 0) return 0
                val n = bulk.inPacket(packet, l)
                if (n < 0) return -1
                if (n == 0) return 0
                take(packet, n)
            }
        }
        var i = 0
        while (i < buf.size && ready.isNotEmpty()) buf[i++] = ready.poll()
        return i
    }

    /** One packet of the answer's transfer: its header first, then the bytes until its size. */
    private fun take(p: ByteArray, n: Int) {
        var off = 0
        if (header == null) {
            if (n < HEADER) throw IOException("USBTMC: a packet shorter than its header ($n bytes)")
            if (p[0].toInt() != DEV_DEP_MSG_IN) throw IOException("USBTMC: unexpected message ${p[0].toInt() and 0xff} from the instrument")
            header = p.copyOf(HEADER)
            staleTransfer = (p[1].toInt() and 0xff) != reqTag
            size = (p[4].toInt() and 0xff) or ((p[5].toInt() and 0xff) shl 8) or ((p[6].toInt() and 0xff) shl 16) or ((p[7].toInt() and 0xff) shl 24)
            eom = p[8].toInt() and 0x01 != 0
            off = HEADER
        }
        val want = size - got.size()
        if (want > 0) got.write(p, off, minOf(want, n - off))
        // the whole transfer: its bytes are the answer (so far); a short packet also ends it
        if (got.size() >= size || n < bulk.maxPacket) {
            if (staleTransfer) {
                // the answer to an earlier request (a query whose answer nobody read): dropped, ours comes next
                header = null; got.reset(); staleTransfer = false
                return
            }
            for (b in got.toByteArray()) ready.add(b)
            requested = false; header = null; got.reset()
            // without end of message the instrument has more: ask again at the next read
            if (eom) expect = false
        }
    }

    override fun close() {
        reset()
        bulk.close()
    }

    companion object {
        const val DEV_DEP_MSG_OUT = 1
        const val REQUEST_DEV_DEP_MSG_IN = 2
        const val DEV_DEP_MSG_IN = 2
        const val HEADER = 12
    }
}

/**
 * A simulated USBTMC instrument (tests, and the dashboard without one): answers *IDN?, a long
 * MEAS? (several packets), and anything else ending in '?' with "1"; at most [chunk] bytes per
 * transfer, so a long answer comes in several transfers (end of message only on the last).
 */
class SimUsbtmc(
    override val maxPacket: Int = 64,
    private val chunk: Int = 1 shl 20,
    /** A slow instrument: the first packet read in finds nothing yet (its answer comes later). */
    private var slowOnce: Boolean = false,
    /** A stall after the first packet of an answer: a reader with a short timeout gets only part of it. */
    private var stallAfterFirst: Boolean = false,
) : UsbBulk {
    private var delivered = 0
    override val name = "USBTMC simulated instrument"
    override var isOpen = false
    val commands = mutableListOf<String>()
    private var answer = ByteArray(0)
    private val packets = java.util.ArrayDeque<ByteArray>()

    override suspend fun open() { isOpen = true }
    override fun close() { isOpen = false }

    override suspend fun out(data: ByteArray) {
        if (!isOpen) throw IOException("not open")
        val id = data[0].toInt()
        val size = (data[4].toInt() and 0xff) or ((data[5].toInt() and 0xff) shl 8) or ((data[6].toInt() and 0xff) shl 16) or ((data[7].toInt() and 0xff) shl 24)
        if (id == UsbtmcTransport.DEV_DEP_MSG_OUT) {
            val cmd = String(data, UsbtmcTransport.HEADER, size, Charsets.UTF_8).trim()
            commands += cmd
            answer = when {
                cmd == "*IDN?" -> "BENCHLINK,SIM-USBTMC,0001,1.0\n"
                cmd.startsWith("MEAS") && cmd.endsWith("?") -> (1..40).joinToString(",") { "%.3f".format(java.util.Locale.ROOT, it * 0.125) } + "\n"
                cmd.endsWith("?") -> "1\n"
                else -> ""
            }.toByteArray()
        } else if (id == UsbtmcTransport.REQUEST_DEV_DEP_MSG_IN) {
            val part = answer.copyOf(minOf(answer.size, chunk, size))
            answer = answer.copyOfRange(part.size, answer.size)
            val t = data[1].toInt() and 0xff
            val hdr = byteArrayOf(2, t.toByte(), (t.inv() and 0xff).toByte(), 0, part.size.toByte(), (part.size shr 8).toByte(), (part.size shr 16).toByte(), (part.size shr 24).toByte(),
                (if (answer.isEmpty()) 1 else 0).toByte(), 0, 0, 0)
            val msg = hdr + part + ByteArray((4 - part.size % 4) % 4)
            var o = 0
            while (o < msg.size) { packets.add(msg.copyOfRange(o, minOf(msg.size, o + maxPacket))); o += maxPacket }
        }
    }

    override suspend fun inPacket(buf: ByteArray, timeoutMs: Int): Int {
        if (slowOnce) { slowOnce = false; return 0 }
        if (stallAfterFirst && delivered == 1) { stallAfterFirst = false; return 0 }
        val p = packets.poll() ?: return 0
        delivered++
        System.arraycopy(p, 0, buf, 0, p.size)
        return p.size
    }
}
