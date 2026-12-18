package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.coroutines.coroutineContext

/** SCPI over a raw TCP socket: a port of agent/benchlink_agent/scpi.py. */
open class ScpiException(message: String) : IOException(message)

class ScpiTimeoutException(message: String) : ScpiException(message)

/** One SCPI answer: a text line (without its newline) or an IEEE 488.2 block. */
sealed interface Answer {
    data class Text(val text: String) : Answer
    class Block(val data: ByteArray) : Answer {
        override fun toString() = "Block(${data.size} bytes)"
    }
}

/**
 * Incremental parser for one SCPI answer at a time. [feed] returns the answer once it is complete,
 * otherwise null. Bytes after the answer stay buffered for the next one, except the single `\n` (or
 * `\r\n`) terminating a block, which is dropped.
 */
class ResponseParser(
    private val maxBlockBytes: Int = 64 * 1024 * 1024,
    private val maxLineBytes: Int = 16 * 1024 * 1024,
) {
    private var buf = ByteArray(4096)
    private var len = 0
    private var dropTerminator = false

    val buffered: Int get() = len

    fun reset() {
        len = 0
        dropTerminator = false
        if (buf.size > 1 shl 20) buf = ByteArray(4096)
    }

    fun feed(data: ByteArray = ByteArray(0), count: Int = data.size): Answer? {
        if (count > 0) append(data, count)
        if (dropTerminator) {
            when {
                startsWith('\r'.code, '\n'.code) -> { consume(2); dropTerminator = false }
                len >= 1 && buf[0] == '\n'.code.toByte() -> { consume(1); dropTerminator = false }
                len == 1 && buf[0] == '\r'.code.toByte() -> return null // wait for the possible "\n"
                len > 0 -> dropTerminator = false
            }
        }
        if (len == 0) return null
        return if (buf[0] == '#'.code.toByte()) parseBlock() else parseLine()
    }

    private fun append(data: ByteArray, count: Int) {
        if (len + count > buf.size) {
            var n = buf.size
            while (n < len + count) n *= 2
            buf = buf.copyOf(n)
        }
        System.arraycopy(data, 0, buf, len, count)
        len += count
    }

    private fun consume(n: Int) {
        System.arraycopy(buf, n, buf, 0, len - n)
        len -= n
    }

    private fun startsWith(a: Int, b: Int) = len >= 2 && buf[0] == a.toByte() && buf[1] == b.toByte()

    private fun indexOf(byte: Int, from: Int): Int {
        for (i in from until len) if (buf[i] == byte.toByte()) return i
        return -1
    }

    private fun parseLine(): Answer? {
        val idx = indexOf('\n'.code, 0)
        if (idx < 0) {
            if (len > maxLineBytes) throw ScpiException("line answer longer than $maxLineBytes bytes")
            return null
        }
        var end = idx
        if (end > 0 && buf[end - 1] == '\r'.code.toByte()) end--
        val line = String(buf, 0, end, Charsets.UTF_8)
        consume(idx + 1)
        return Answer.Text(line)
    }

    private fun parseBlock(): Answer? {
        if (len < 2) return null
        val nChar = buf[1].toInt().toChar()
        if (nChar !in '0'..'9') throw ScpiException("invalid block header byte '${nChar}'")
        val n = nChar - '0'
        if (n == 0) {
            // Indefinite-length block: data until newline (instruments use it only for short data).
            val idx = indexOf('\n'.code, 2)
            if (idx < 0) return null
            val data = buf.copyOfRange(2, idx)
            consume(idx + 1)
            return Answer.Block(data)
        }
        if (len < 2 + n) return null
        val digits = String(buf, 2, n, Charsets.US_ASCII)
        if (!digits.all { it in '0'..'9' }) throw ScpiException("invalid block length '$digits'")
        val length = digits.toLong()
        if (length > maxBlockBytes) throw ScpiException("block of $length bytes exceeds limit of $maxBlockBytes")
        val start = 2 + n
        if (len < start + length) return null
        val data = buf.copyOfRange(start, start + length.toInt())
        consume(start + length.toInt())
        when {
            startsWith('\r'.code, '\n'.code) -> consume(2)
            len >= 1 && buf[0] == '\n'.code.toByte() -> consume(1)
            len == 0 || buf[0] == '\r'.code.toByte() -> dropTerminator = true
        }
        return Answer.Block(data)
    }
}

object ScpiText {
    /** Split a SCPI command line at ';' outside quoted strings. */
    fun splitCommands(command: String): List<String> {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (ch in command) {
            if (quote != null) {
                cur.append(ch)
                if (ch == quote) quote = null
            } else if (ch == '\'' || ch == '"') {
                quote = ch
                cur.append(ch)
            } else if (ch == ';') {
                parts += cur.toString()
                cur.setLength(0)
            } else {
                cur.append(ch)
            }
        }
        parts += cur.toString()
        return parts.map { it.trim() }
    }

    private fun header(part: String) = part.split(Regex("\\s+"), limit = 2)[0]

    private fun hasControl(s: String) = s.any { it.code < 32 && it != '\t' }

    /** True if every part of the command is a query (docs/PROTOCOL.md section 4). */
    fun isQuery(command: String): Boolean {
        val c = command.trimEnd('\n')
        if (c.isBlank() || hasControl(c)) return false
        val parts = splitCommands(c)
        if (parts.any { it.isEmpty() }) return false
        return parts.all { header(it).endsWith("?") }
    }

    /** True if the instrument will answer: at least one part is a query. */
    fun expectsAnswer(command: String): Boolean =
        splitCommands(command).any { it.isNotEmpty() && header(it).endsWith("?") }

    fun validateCommand(command: String): String {
        val c = command.trimEnd('\r', '\n')
        if (c.isBlank()) throw IllegalArgumentException("empty SCPI command")
        if (hasControl(c)) throw IllegalArgumentException("SCPI command contains control characters")
        if (c.length > 4096) throw IllegalArgumentException("SCPI command too long")
        return c
    }
}

/** Commands that can run while the instrument lock is held (see [ScpiClient.locked]). */
interface ScpiSession {
    suspend fun write(command: String)
    suspend fun query(command: String, timeoutS: Double? = null): Answer

    suspend fun queryText(command: String, timeoutS: Double? = null): String =
        when (val a = query(command, timeoutS)) {
            is Answer.Text -> a.text.trim()
            is Answer.Block -> throw ScpiException("expected a text answer to '$command', got a ${a.data.size} byte block")
        }

    suspend fun queryBlock(command: String, timeoutS: Double? = null): ByteArray =
        when (val a = query(command, timeoutS)) {
            is Answer.Block -> a.data
            is Answer.Text -> throw ScpiException("expected a block answer to '$command', got text '${a.text.take(80)}'")
        }
}

/** One instrument, one TCP connection, one command at a time. */
class ScpiClient(
    val host: String,
    val port: Int = 5555,
    val timeoutS: Double = 5.0,
    val connectTimeoutS: Double = 3.0,
    maxBlockBytes: Int = 64 * 1024 * 1024,
    private val log: (String) -> Unit = {},
) : ScpiSession {
    private val lock = Mutex()
    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val parser = ResponseParser(maxBlockBytes = maxBlockBytes)
    private val readBuf = ByteArray(262144)

    private inner class Locked : ScpiSession {
        override suspend fun write(command: String) = writeUnlocked(command)
        override suspend fun query(command: String, timeoutS: Double?) = queryUnlocked(command, timeoutS)
    }

    /** Run several commands while holding the instrument lock (nothing interleaves). */
    suspend fun <T> locked(block: suspend ScpiSession.() -> T): T = lock.withLock { Locked().block() }

    override suspend fun write(command: String) = lock.withLock { writeUnlocked(command) }

    override suspend fun query(command: String, timeoutS: Double?): Answer = lock.withLock { queryUnlocked(command, timeoutS) }

    /** Send any command; read an answer only if the command contains a query. */
    suspend fun execute(command: String, timeoutS: Double? = null): Answer? {
        val c = ScpiText.validateCommand(command)
        return lock.withLock {
            if (ScpiText.expectsAnswer(c)) queryUnlocked(c, timeoutS) else { writeUnlocked(c); null }
        }
    }

    /** Close the socket without sending anything to the instrument. */
    fun close() {
        val s = socket
        socket = null; input = null; output = null
        parser.reset()
        try { s?.close() } catch (_: IOException) {}
    }

    private fun connected() = socket?.let { it.isConnected && !it.isClosed } == true

    private suspend fun ensureConnected() {
        if (connected()) return
        withContext(Dispatchers.IO) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), (connectTimeoutS * 1000).toInt())
            } catch (e: IOException) {
                try { s.close() } catch (_: IOException) {}
                throw ScpiException("cannot reach the instrument at $host:$port (${reason(e)}): is it switched on, on this network, and is the address right?")
            }
            socket = s; input = s.getInputStream(); output = s.getOutputStream()
        }
        parser.reset()
    }

    /** Drop late answers from earlier commands (e.g. after a timeout) before a new command. */
    private suspend fun discardStale() {
        var stale = parser.buffered
        parser.reset()
        val s = socket ?: return
        val inp = input ?: return
        withContext(Dispatchers.IO) {
            s.soTimeout = 1
            while (true) {
                val n = try { inp.read(readBuf) } catch (_: SocketTimeoutException) { break } catch (e: IOException) {
                    close(); throw ScpiException("read failed: ${reason(e)}")
                }
                if (n < 0) { close(); throw ScpiException("instrument closed the connection") }
                stale += n
            }
        }
        if (stale > 0) log("discarded $stale stale bytes from $host")
    }

    private suspend fun writeUnlocked(command: String) {
        val c = ScpiText.validateCommand(command)
        ensureConnected()
        discardStale()
        val out = output ?: throw ScpiException("not connected")
        withContext(Dispatchers.IO) {
            try {
                out.write((c + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (e: IOException) {
                close(); throw ScpiException("write failed: ${reason(e)}")
            }
        }
    }

    private suspend fun readUnlocked(timeoutS: Double): Answer {
        val s = socket ?: throw ScpiException("not connected")
        val inp = input!!
        val deadline = System.nanoTime() + (timeoutS * 1e9).toLong()
        var answer = parser.feed()
        while (answer == null) {
            coroutineContext.ensureActive()
            val remainingMs = (deadline - System.nanoTime()) / 1_000_000
            if (remainingMs <= 0) {
                close(); throw ScpiTimeoutException("no complete answer within ${"%.1f".format(timeoutS)} s")
            }
            // Short read slices so a cancelled caller is noticed quickly.
            val n = withContext(Dispatchers.IO) {
                s.soTimeout = remainingMs.coerceIn(1, 200).toInt()
                try { inp.read(readBuf) } catch (_: SocketTimeoutException) { 0 } catch (e: IOException) {
                    close(); throw ScpiException("read failed: ${reason(e)}")
                }
            }
            if (n < 0) { close(); throw ScpiException("instrument closed the connection") }
            if (n == 0) continue
            answer = try { parser.feed(readBuf, n) } catch (e: ScpiException) { close(); throw e }
        }
        return answer
    }

    private suspend fun queryUnlocked(command: String, timeoutS: Double?): Answer {
        try {
            writeUnlocked(command)
            return readUnlocked(timeoutS ?: this.timeoutS)
        } catch (e: CancellationException) {
            // The answer may still be arriving: drop the connection so it is never taken for the
            // answer to the next command.
            close()
            throw e
        }
    }

    companion object {
        fun reason(e: Throwable): String = e.message?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (e is SocketTimeoutException) "timed out" else e.javaClass.simpleName

        /**
         * Open a separate short-lived connection, send [commands], close. Used for emergency stop,
         * so it never waits behind a long transfer on the main connection. Answers to queries are
         * returned; other commands give "".
         */
        suspend fun oneShot(host: String, port: Int, commands: List<String>, timeoutS: Double = 3.0): List<String> {
            val c = ScpiClient(host, port, timeoutS = timeoutS, connectTimeoutS = timeoutS)
            try {
                return commands.map { cmd -> (c.execute(cmd) as? Answer.Text)?.text ?: "" }
            } finally {
                c.close()
            }
        }
    }
}
