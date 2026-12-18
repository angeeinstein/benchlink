package io.github.angeeinstein.benchlink.core

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigTest {
    private val base = """
        [hub]
        url = "wss://bench.example/"   # trailing slash
        [logging]
        level = "debug"

        [[device]]
        id = "scope"
        driver = "scpi_raw"
        key = " k1 "
        host = "127.0.0.1"
        port = 5555
        timeout_s = 2.5
        [device.options]
        emergency_stop_commands = [":STOP", ":OUTP OFF"]
        telemetry_period_s = 0.5

        [[device]]
        id = "off"
        driver = "scpi_raw"
        enabled = false
    """.trimIndent()

    @Test fun parsesTheAgentTomlFormat() {
        val c = Config.parse(base)
        assertEquals("wss://bench.example/device/connect", c.hubUrl)
        assertEquals("DEBUG", c.logLevel)
        assertFalse(c.keyInHello)
        assertEquals(listOf("scope"), c.devices.map { it.id })
        val d = c.devices[0]
        assertEquals("k1", d.key)
        assertEquals(5555.0, d.num("port"))
        assertFalse("k1" in d.toString())
        val drv = Drivers.create(d) as ScpiDriver
        assertEquals(listOf(":STOP", ":OUTP OFF"), drv.emergencyStopCommands)
        assertEquals(2.5, drv.timeoutS)
        assertEquals(0.5, drv.telemetryPeriodS)
        assertTrue(drv.manifest().bool("supports_scpi")!!)
    }

    @Test fun emptyHostCanDefault() {
        val t = base.replace("host = \"127.0.0.1\"", "host = \"\"")
        assertFailsWith<ConfigException> { Drivers.create(Config.parse(t).devices[0]) } // the PC agent needs one
        assertEquals("127.0.0.1", Config.parse(t, defaultHost = "127.0.0.1").devices[0].str("host"))
        assertEquals("127.0.0.1", Drivers.create(Config.parse(t, defaultHost = "127.0.0.1").devices[0]).let { (it as ScpiDriver).host })
    }

    @Test fun keyFromEnvOrFile() {
        val dir = Files.createTempDirectory("cfg").toFile()
        File(dir, "scope.key").writeText("from-file\n")
        val t = base.replace("key = \" k1 \"", "key_file = \"scope.key\"")
        assertEquals("from-file", Config.parse(t, dir).devices[0].key)
        val e = base.replace("key = \" k1 \"", "key_env = \"SCOPE_KEY\"")
        assertEquals("from-env", Config.parse(e, dir, env = { if (it == "SCOPE_KEY") "from-env" else null }).devices[0].key)
        assertFailsWith<ConfigException> { Config.parse(e, dir, env = { null }) }
    }

    @Test fun hubUrlTakesTheDashboardAddressToo() {
        assertEquals("wss://bench.example/device/connect", Config.hubUrl("https://bench.example"))
        assertEquals("ws://127.0.0.1:8787/device/connect", Config.hubUrl(" http://127.0.0.1:8787/ "))
        assertEquals("wss://bench.example/device/connect", Config.hubUrl("wss://bench.example/device/connect"))
        for (bad in listOf(null, "", "wss://", "https:///x", "bench.example")) assertFailsWith<ConfigException>(bad.toString()) { Config.hubUrl(bad) }
    }

    @Test fun rejectsBadConfigs() {
        val bad = listOf(
            base.replace("wss://bench.example/", "ftp://bench.example/"),
            base.replace("wss://bench.example/", "wss://"),
            base.replace("id = \"scope\"", "id = \"Scope!\""),
            base.replace("id = \"off\"", "id = \"scope\""),
            base.replace("key = \" k1 \"", ""),
            base.replace("[[device]]\nid = \"scope\"\ndriver = \"scpi_raw\"", "[[device]]\nid = \"scope\""),
            "[hub]\nurl = \"wss://x\"\n",
            "[hub\nurl=",
        )
        for (t in bad) assertFailsWith<ConfigException>(t) { Config.parse(t) }
        assertFailsWith<ConfigException> { Drivers.create(Config.parse(base.replace("driver = \"scpi_raw\"\nkey", "driver = \"nope\"\nkey")).devices[0]) }
        // the PC agent's simulators are not in the app: refused with a reason instead of polling 127.0.0.1
        val sim = assertFailsWith<ConfigException> { Drivers.create(Config.parse(base.replace("driver = \"scpi_raw\"\nkey", "driver = \"scpi_raw\"\nsimulate = true\nkey")).devices[0]) }
        assertTrue("only in the PC agent" in sim.message.orEmpty(), sim.message)
    }
}
