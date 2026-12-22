package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The same cases as agent/tests/test_scpi_parser.py, plus the client over a real socket. */
class ScpiTest {
    private fun b(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    private fun feedInPieces(p: ResponseParser, data: ByteArray, rng: Random, maxPiece: Int): List<Answer> {
        val out = mutableListOf<Answer>()
        var i = 0
        while (i < data.size) {
            val n = minOf(rng.nextInt(1, maxPiece + 1), data.size - i)
            var ans = p.feed(data.copyOfRange(i, i + n))
            i += n
            while (ans != null) { out += ans; ans = p.feed() }
        }
        return out
    }

    private fun text(a: Answer?) = (a as Answer.Text).text
    private fun block(a: Answer?) = (a as Answer.Block).data

    @Test fun line() {
        val p = ResponseParser()
        assertNull(p.feed(b("RIGOL TECH")))
        assertEquals("RIGOL TECHNOLOGIES,MHO934", text(p.feed(b("NOLOGIES,MHO934\n"))))
        assertEquals("1.0E+00", text(ResponseParser().feed(b("1.0E+00\r\n"))))
        assertEquals("+1.0E-1,-2.0E-1", text(ResponseParser().feed(b("+1.0E-1,-2.0E-1\n"))))
    }

    @Test fun definiteBlock() {
        val data = ByteArray(1024) { it.toByte() } + b("\n\n#")
        val msg = b("#9" + "%09d".format(data.size)) + data + b("\n")
        assertContentEquals(data, block(ResponseParser().feed(msg)))
    }

    @Test fun blockSplitReadsEverySize() {
        val data = Random(1).nextBytes(5000)
        val msg = b("#4" + "%04d".format(data.size)) + data + b("\n")
        for (seed in 0 until 20) {
            val p = ResponseParser()
            val out = feedInPieces(p, msg, Random(seed), 3 + seed * 50)
            assertEquals(1, out.size)
            assertContentEquals(data, block(out[0]))
            assertEquals(0, p.buffered)
        }
    }

    @Test fun headerSplitByteByByte() {
        val data = b("\u0089PNG\r\n\u001a\nxyz")
        val msg = b("#2" + "%02d".format(data.size)) + data + b("\r\n")
        val out = feedInPieces(ResponseParser(), msg, Random(0), 1)
        assertEquals(1, out.size)
        assertContentEquals(data, block(out[0]))
    }

    @Test fun blockThenLineAndLateTerminator() {
        var p = ResponseParser()
        assertContentEquals(b("abc"), block(p.feed(b("#13abc\n*IDN answer\n"))))
        assertEquals("*IDN answer", text(p.feed()))
        p = ResponseParser()
        assertContentEquals(b("abc"), block(p.feed(b("#13abc"))))
        assertNull(p.feed(b("\n")))
        assertEquals("next", text(p.feed(b("next\n"))))
        p = ResponseParser()
        assertContentEquals(b("abc"), block(p.feed(b("#13abc\r"))))
        assertNull(p.feed(b("\n")))
        assertEquals("next", text(p.feed(b("next\n"))))
    }

    @Test fun emptyAndIndefiniteBlocks() {
        assertContentEquals(ByteArray(0), block(ResponseParser().feed(b("#10\n"))))
        assertContentEquals(b("hello"), block(ResponseParser().feed(b("#0hello\n"))))
    }

    @Test fun linesBeyondTheWantedCountStayBuffered() {
        val p = ResponseParser()
        val got = mutableListOf<String>()
        val d = b("a\r\nb\nc\npart")
        p.feedLines(d, d.size) { got += it; false }
        assertEquals(listOf("a"), got)
        p.feedLines(ByteArray(0), 0) { got += it; true }
        assertEquals(listOf("a", "b", "c"), got)
        p.feedLines(b("ial\n"), 4) { got += it; true }
        assertEquals("partial", got.last())
    }

    @Test fun badHeaders() {
        assertFailsWith<ScpiException> { ResponseParser().feed(b("#x123")) }
        assertFailsWith<ScpiException> { ResponseParser().feed(b("#3ab1xyz")) }
        assertFailsWith<ScpiException> { ResponseParser(maxBlockBytes = 10).feed(b("#211")) }
    }

    @Test fun queries() {
        for (c in listOf("*IDN?", "*OPC?", ":WAV:DATA?", ":MEASure:ITEM? VPP,CHANnel1", ":WAV:PRE?;:WAV:DATA?", "*IDN?\n", "  :SYST:ERR?  ")) {
            assertTrue(ScpiText.isQuery(c), c)
        }
        for (c in listOf(":RUN", "*RST", ":WAV:SOUR CHAN1", "*IDN?;:RUN", ":RUN;*IDN?", "", "  ", ";", "*IDN?;", "*IDN?\u0000", ":RUN\r*IDN?",
            "*IDN?\n:RUN", "*IDN?\r\n:RUN", "*IDN?\n:RUN\n", ":DISP:TEXT \"what?\"", "*IDN? \";:RUN", "*IDN? ';:RUN")) {
            assertFalse(ScpiText.isQuery(c), c)
        }
        assertEquals(listOf(":A \"x;y\"", ":B?"), ScpiText.splitCommands(":A \"x;y\";:B?"))
        assertTrue(ScpiText.expectsAnswer(":WAV:SOUR CHAN1;:WAV:SOUR?"))
        assertFalse(ScpiText.expectsAnswer(":RUN"))
        assertFailsWith<IllegalArgumentException> { ScpiText.validateCommand("*IDN?\n:RUN") }
    }

    /** A tiny instrument: answers each received line with [answer] (null: no answer). */
    private class FakeInstrument(val answer: (String) -> ByteArray?) : Closeable {
        val server = ServerSocket(0)
        val received = CopyOnWriteArrayList<String>()
        val clients = CopyOnWriteArrayList<Socket>()
        val port get() = server.localPort

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (_: Exception) { break }
                    clients += s
                    thread(isDaemon = true) {
                        try {
                            val r = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            while (true) {
                                val line = r.readLine() ?: break
                                received += line
                                answer(line)?.let { s.getOutputStream().write(it); s.getOutputStream().flush() }
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
        }

        override fun close() { server.close(); clients.forEach { it.close() } }
    }

    @Test fun clientQueriesTextAndBlocks() = runBlocking<Unit> {
        val png = b("\u0089PNG\r\n\u001a\n") + Random(2).nextBytes(300_000)
        FakeInstrument { cmd ->
            when (cmd) {
                "*IDN?" -> b("RIGOL,SIM\n")
                ":DISP:DATA? PNG" -> b("#6" + "%06d".format(png.size)) + png + b("\n")
                else -> null
            }
        }.use { inst ->
            val c = ScpiClient("127.0.0.1", inst.port)
            assertEquals("RIGOL,SIM", c.queryText("*IDN?"))
            assertNull(c.execute(":RUN"))
            assertContentEquals(png, c.queryBlock(":DISP:DATA? PNG"))
            val content = ScpiDriver.answerToContent(c.query(":DISP:DATA? PNG"))
            assertEquals("image", content[0].str("type"))
            assertEquals("RIGOL,SIM", c.queryText("*IDN?"))
            c.close()
            assertEquals(listOf("*IDN?", ":RUN", ":DISP:DATA? PNG", ":DISP:DATA? PNG", "*IDN?"), inst.received.toList())
        }
    }

    @Test fun lateAnswerAfterTimeoutIsNotTakenForTheNextOne() = runBlocking<Unit> {
        FakeInstrument { cmd ->
            if (cmd == ":SLOW?") { Thread.sleep(400); b("late\n") } else b("fast:$cmd\n")
        }.use { inst ->
            val c = ScpiClient("127.0.0.1", inst.port, timeoutS = 0.15)
            assertFailsWith<ScpiTimeoutException> { c.query(":SLOW?") }
            assertEquals("fast:A?", c.queryText("A?"))
            c.close()
        }
    }

    @Test fun cancelledQueryDropsTheConnection() = runBlocking(Dispatchers.Default) {
        FakeInstrument { cmd ->
            if (cmd == ":SLOW?") { Thread.sleep(500); b("late\n") } else b("fast:$cmd\n")
        }.use { inst ->
            val c = ScpiClient("127.0.0.1", inst.port, timeoutS = 5.0)
            val r = withTimeoutOrNull(150) { c.query(":SLOW?") }
            assertNull(r)
            delay(600) // the late answer arrives on the old connection, which is closed
            assertEquals("fast:B?", c.queryText("B?"))
            assertEquals(2, inst.clients.size)
            c.close()
        }
    }

    @Test fun lockedSessionKeepsCommandsTogether() = runBlocking(Dispatchers.Default) {
        FakeInstrument { cmd -> if (cmd.endsWith("?")) b("$cmd\n") else null }.use { inst ->
            val c = ScpiClient("127.0.0.1", inst.port)
            val a = async { c.locked { write(":A1"); delay(50); write(":A2"); queryText("A?") } }
            delay(10)
            val bb = async { c.queryText("B?") }
            assertEquals("A?", a.await())
            assertEquals("B?", bb.await())
            assertEquals(listOf(":A1", ":A2", "A?", "B?"), inst.received.toList())
            c.close()
        }
    }

    @Test fun connectErrorsHaveAReason() = runBlocking<Unit> {
        val c = ScpiClient("127.0.0.1", 1, connectTimeoutS = 1.0)
        val e = assertFailsWith<ScpiException> { c.queryText("*IDN?") }
        assertFalse(e.message!!.trimEnd().endsWith(":"), e.message)
    }

    @Test fun oneShotUsesItsOwnConnection() = runBlocking<Unit> {
        FakeInstrument { cmd -> if (cmd.endsWith("?")) b("1\n") else null }.use { inst ->
            assertEquals(listOf("", "1"), ScpiClient.oneShot("127.0.0.1", inst.port, listOf(":OUTP OFF", ":OUTP?")))
            assertIs<Socket>(inst.clients.single())
        }
    }
}
