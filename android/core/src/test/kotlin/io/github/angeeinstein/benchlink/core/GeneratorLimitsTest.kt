package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Generator limits in the Kotlin Rigol driver (refused before anything is sent: no instrument needed). */
class GeneratorLimitsTest {
    private val drv = Drivers.create(DeviceConfig("scope", "k", "rigol_mho", buildJsonObject {
        put("host", "127.0.0.1"); put("port", 1); put("timeout_s", 0.5)
        putJsonObject("options") { put("generator_max_vpp", 5); put("generator_max_frequency_hz", 1e6) }
    }))

    @Test fun relativePathsAndWhitespace() {
        assertEquals(
            listOf(":SOUR1:FUNC" to "SIN", ":SOUR1:VOLT" to "10", "*RST" to "", ":CHAN1:SCAL" to "1", ":CHAN1:OFFS" to "2", ":SOUR1:VOLT" to "10"),
            RigolDriver.resolveHeaders(":SOUR1:FUNC SIN;VOLT 10;*RST;:CHAN1:SCAL 1;OFFS 2;:SOUR1:VOLT\t10"),
        )
    }

    @Test fun refusesValuesBeyondTheLimitsInEveryForm() = runBlocking<Unit> {
        for (cmd in listOf(":SOURce1:VOLTage:AMPLitude 6", ":SOUR2:VOLT 7.5", ":SOUR1:FREQ 2MHz", ":SOUR1:VOLT MAX",
            ":SOUR1:FUNC SIN;:SOUR1:VOLT 10", ":SOUR1:VOLT\t10", ":SOUR1:FUNC SIN;VOLT 10", ":SOUR1:APPLy:SIN 1000,10", ":SOUR2:MOD:FREQ 5", ":SOUR1:VOLT:HIGH 2", ":SOUR1:VOLT:LOW -2")) {
            val e = assertFailsWith<ActionException>(cmd) { drv.handle("scpi", buildJsonObject { put("command", cmd) }) }
            assertTrue(e.message!!.startsWith("refused"), "$cmd: ${e.message}")
        }
        // allowed values go to the instrument (here: none, so a connection error, not a refusal)
        for (cmd in listOf(":SOUR1:VOLT 2.5", ":SOUR1:OUTP:STAT ON", ":SOUR1:VOLT:AMPL?")) {
            val e = assertFailsWith<ActionException>(cmd) { drv.handle("scpi", buildJsonObject { put("command", JsonPrimitive(cmd)) }) }
            assertFalse(e.message!!.startsWith("refused"), "$cmd: ${e.message}")
        }
    }
}
