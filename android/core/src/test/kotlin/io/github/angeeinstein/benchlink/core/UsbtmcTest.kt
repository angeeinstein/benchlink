package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** SCPI over USBTMC: messages out, answers asked for and put together from packets and transfers. */
class UsbtmcTest {
    @Test fun aQueryIsAnsweredAndACommandAsksForNothing() = runBlocking<Unit> {
        val sim = SimUsbtmc()
        val c = ScpiClient(UsbtmcTransport(sim), timeoutS = 1.0)
        assertEquals("BENCHLINK,SIM-USBTMC,0001,1.0", c.queryText("*IDN?"))
        c.write(":OUTP OFF")
        assertEquals(listOf("*IDN?", ":OUTP OFF"), sim.commands)
        // a long answer: many 64-byte packets in one transfer
        val v = c.queryText("MEAS:VOLT?").split(",")
        assertEquals(40, v.size)
        assertEquals("5.000", v.last())
        // a setting and a query in one message: the answer is asked for too
        assertEquals("1", c.queryText(":WAV:SOUR CHAN1;:WAV:SOUR?"))
        c.close()
    }

    @Test fun anAnswerInSeveralTransfersIsPutTogether() = runBlocking<Unit> {
        // at most 32 bytes per transfer: the instrument sets end of message only on the last
        val c = ScpiClient(UsbtmcTransport(SimUsbtmc(maxPacket = 64, chunk = 32)), timeoutS = 1.0)
        assertEquals(40, c.queryText("MEAS:VOLT?").split(",").size)
        assertEquals("1", c.queryText("SYST:ERR?"))
        c.close()
    }

    @Test fun aUsbtmcDeviceIsASerialDeviceWithScpi() = runBlocking<Unit> {
        val dev = DeviceConfig("scope-usb", "k", "usbtmc", buildJsonObject { put("options", buildJsonObject { put("backend", "sim") }) })
        val d = Drivers.create(dev)
        val m = d.manifest()
        assertEquals("USB instrument (USBTMC)", m["model"]!!.jsonPrimitive.content)
        assertTrue(m["actions"]!!.jsonArray.any { it.jsonObject["name"]!!.jsonPrimitive.content == "identify" })
        d.start()
        val idn = d.handle("identify", null)
        assertTrue(Json.encodeToString(kotlinx.serialization.json.JsonArray.serializer(), kotlinx.serialization.json.JsonArray(idn)).contains("SIM-USBTMC"), idn.toString())
        d.close()
    }

    @Test fun anAnswerNobodyReadIsNotTakenForTheNextOne() = runBlocking<Unit> {
        // a query sent without reading its answer, then another query
        val sim = SimUsbtmc()
        val c = ScpiClient(UsbtmcTransport(sim), timeoutS = 1.0)
        c.write("*IDN?")
        assertEquals(40, c.queryText("MEAS:VOLT?").split(",").size)
        c.close()
        // the same with an instrument too slow for the drain before the next command: its old answer
        // arrives with the next one's and is dropped by its tag
        val slow = SimUsbtmc(slowOnce = true)
        val t = UsbtmcTransport(slow)
        t.open()
        t.write("*IDN?".toByteArray())
        assertEquals(0, t.read(ByteArray(64), 1)) // asked for, nothing yet
        t.write("MEAS:VOLT?".toByteArray())
        val buf = ByteArray(4096)
        val n = t.read(buf, 500)
        assertTrue(String(buf, 0, n).startsWith("0.125,"), String(buf, 0, n))
        t.close()
    }

    @Test fun anAnswerCutShortIsDrainedBeforeTheNextOne() = runBlocking<Unit> {
        // a long answer of several packets, of which a short read got only the first
        val sim = SimUsbtmc(stallAfterFirst = true)
        val t = UsbtmcTransport(sim)
        t.open()
        t.write("MEAS:VOLT?".toByteArray())
        assertEquals(0, t.read(ByteArray(4096), 1))
        // the next command: the rest of the old transfer is drained by its framing, then its own answer
        t.write("*IDN?".toByteArray())
        val buf = ByteArray(4096)
        // read as the SCPI client does: again after a read that found nothing yet
        var n = 0
        for (i in 0 until 5) { n = t.read(buf, 100); if (n != 0) break }
        assertEquals("BENCHLINK,SIM-USBTMC,0001,1.0\n", String(buf, 0, n))
        t.close()
    }
}
