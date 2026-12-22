package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The app's own configuration: one device removed (Settings), written as TOML. */
class ConfigEditTest {
    private val key = "bl_dev_abcdefghijklmnopqrstuvwxyz012345"

    @Test fun aDeviceIsRemovedAndTheOthersStay() {
        val current = """
            [hub]
            url = "wss://bench.example"
            [[device]]
            id = "scope"
            driver = "rigol_mho"
            key = "$key"
            description = "the bench scope"
            [[device]]
            id = "galaxy"
            driver = "phone"
            key = "$key"
        """.trimIndent()
        val cfg = Config.parse(ConfigEdit.without(current, "galaxy")!!)
        assertEquals(listOf("scope"), cfg.devices.map { it.id })
        assertEquals("the bench scope", cfg.devices[0].raw["description"]?.jsonPrimitive?.content)
        assertEquals("wss://bench.example/device/connect", cfg.hubUrl)
        assertFailsWith<ConfigException> { ConfigEdit.without(current, "nope") }
        // the last device: nothing left to run
        assertNull(ConfigEdit.without(ConfigEdit.without(current, "galaxy")!!, "scope"))
        // only a device switched off in the file left (enabled = false): nothing to run either
        val withOff = current.replace("id = \"galaxy\"", "id = \"galaxy\"\nenabled = false")
        assertNull(ConfigEdit.without(withOff, "scope"))
    }

    @Test fun tomlWriterRoundTrips() {
        val text = TomlWriter.write(Config.tomlToJson("""
            top = 1
            [hub]
            url = "wss://x/device/connect"
            [[device]]
            id = "a"
            driver = "serial"
            key = "k1"
            description = "quote \" and \\ and tab	"
            [device.options]
            baud = 115200
            emergency_stop_commands = ["OUTP OFF", "SYST:LOC"]
            scpi = true
            [[device]]
            id = "b"
            driver = "phone"
            key = "k"
            [device.options.sensors]
            location = false
        """.trimIndent()))
        val back = Config.tomlToJson(text)
        assertEquals(Config.tomlToJson(TomlWriter.write(back)), back)
        val cfg = Config.parse(text)
        assertEquals(listOf("a", "b"), cfg.devices.map { it.id })
        assertEquals("quote \" and \\ and tab\t", cfg.devices[0].str("description"))
    }
}
