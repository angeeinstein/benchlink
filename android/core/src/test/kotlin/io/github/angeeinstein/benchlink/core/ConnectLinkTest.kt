package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Connecting with a link from the dashboard: the link checked, the configuration added to or replaced, written as TOML. */
class ConnectLinkTest {
    private val key = "bl_dev_abcdefghijklmnopqrstuvwxyz012345"
    private fun link(id: String = "galaxy", hub: String = "wss://bench.example/device/connect", type: String = "phone") =
        ConnectLink.parse(mapOf("hub" to hub, "id" to id, "key" to key, "type" to type))

    @Test fun aLinkIsChecked() {
        val l = link()
        assertEquals(ConnectLink.Link("wss://bench.example/device/connect", "galaxy", key, "phone"), l)
        assertTrue(key !in l.toString())
        assertEquals("wss://bench.example/device/connect", ConnectLink.parse(mapOf("hub" to "https://bench.example", "id" to "a", "key" to key)).hubUrl)
        assertFailsWith<ConfigException> { link(hub = "javascript:alert(1)") }
        assertFailsWith<ConfigException> { link(id = "Not Valid") }
        assertFailsWith<ConfigException> { ConnectLink.parse(mapOf("hub" to "wss://x", "id" to "a", "key" to "short")) }
        assertFailsWith<ConfigException> { link(type = "rocket") }
    }

    @Test fun theFirstConnectionMakesAConfigurationTheAppCanRun() {
        val p = ConnectLink.plan(null, link())
        assertNull(p.replacesHub)
        val cfg = Config.parse(p.text)
        assertEquals("wss://bench.example/device/connect", cfg.hubUrl)
        assertEquals(listOf("galaxy" to "phone"), cfg.devices.map { it.id to it.driver })
        assertEquals(key, cfg.devices[0].key)
    }

    @Test fun aSecondDeviceIsAddedAndAnExistingOneKeepsItsSettings() {
        val current = """
            [hub]
            url = "wss://bench.example"
            [logging]
            level = "DEBUG"
            [[device]]
            id = "galaxy"
            driver = "phone"
            key = "bl_dev_old_old_old_old_old_old"
            [device.options.camera]
            width = 640
        """.trimIndent()
        val add = ConnectLink.plan(current, link(id = "bench-psu", type = "serial"))
        val c1 = Config.parse(add.text)
        assertEquals(listOf("galaxy", "bench-psu"), c1.devices.map { it.id })
        assertEquals("DEBUG", c1.logLevel)
        assertTrue(!add.replacesDevice)
        // the same device again (a new key): its key replaced, its camera settings kept
        val again = ConnectLink.plan(current, link())
        assertTrue(again.replacesDevice)
        val c2 = Config.parse(again.text)
        assertEquals(key, c2.devices.single().key)
        assertEquals("640", PhoneDriver.partConfig(c2.devices.single(), "camera").raw["options"].let { (it as kotlinx.serialization.json.JsonObject)["width"]!!.jsonPrimitive.content })
    }

    @Test fun anotherBenchlinkReplacesTheConfiguration() {
        val current = "[hub]\nurl = \"wss://old.example\"\n[[device]]\nid = \"scope\"\ndriver = \"rigol_mho\"\nkey = \"k\"\nhost = \"127.0.0.1\"\n"
        val p = ConnectLink.plan(current, link())
        assertEquals("wss://old.example/device/connect", p.replacesHub)
        assertEquals(listOf("galaxy"), Config.parse(p.text).devices.map { it.id })
    }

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
        val cfg = Config.parse(ConnectLink.without(current, "galaxy")!!)
        assertEquals(listOf("scope"), cfg.devices.map { it.id })
        assertEquals("the bench scope", cfg.devices[0].raw["description"]?.jsonPrimitive?.content)
        assertEquals("wss://bench.example/device/connect", cfg.hubUrl)
        assertFailsWith<ConfigException> { ConnectLink.without(current, "nope") }
        // the last device: nothing left to run
        assertNull(ConnectLink.without(ConnectLink.without(current, "galaxy")!!, "scope"))
        // only a device switched off in the file left (enabled = false): nothing to run either
        val withOff = current.replace("id = \"galaxy\"", "id = \"galaxy\"\nenabled = false")
        assertNull(ConnectLink.without(withOff, "scope"))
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
