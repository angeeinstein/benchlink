package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Bluetooth for AI agents: scanning, any device in range, raw bytes in and out, writes explicit. */
class BluetoothDriverTest {
    private fun cfg() = DeviceConfig("bt", "k", "bluetooth", buildJsonObject { put("options", buildJsonObject { put("backend", "sim") }) })
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun data(out: List<kotlinx.serialization.json.JsonObject>) = out[0]["data"]!!.jsonObject
    private val thermo = SimBluetooth.THERMO
    private val serial = SimBluetooth.SERIAL

    @Test fun aScanListsDevicesStrongestFirst() = runBlocking<Unit> {
        val d = BluetoothDriver("bt", cfg(), SimBluetooth())
        val r = data(d.handle("scan", args("""{"seconds": 1}""")))
        val devs = r["devices"]!!.jsonArray.map { it.jsonObject }
        // heard ones first (strongest first, unknown strength last), then those only paired
        assertEquals(listOf(thermo, serial, SimBluetooth.WEAK, SimBluetooth.AWAY), devs.map { it["address"]!!.jsonPrimitive.content })
        assertEquals(listOf(true, true, true, false), devs.map { it["seen"]!!.jsonPrimitive.boolean })
        assertEquals(kotlinx.serialization.json.JsonNull, devs[2]["rssi"]) // Bluetooth's 127: not available
        assertEquals(3, r["seen"]!!.jsonPrimitive.int)
        val brief = data(d.handle("scan", args("""{"seconds": 1, "brief": true}""")))["devices"]!!.jsonArray
        assertEquals(setOf("address", "name", "rssi", "seen"), brief[0].jsonObject.keys)
        assertTrue(devs.none { "allowed" in it })
        assertEquals("01 02", devs[0]["manufacturer_data"]!!.jsonObject["0x0499"]!!.jsonPrimitive.content)
    }

    @Test fun aFailedConnectionSaysThatTheDeviceWasNotHeard() = runBlocking<Unit> {
        val d = BluetoothDriver("bt", cfg(), SimBluetooth())
        fun error() = assertFailsWith<ActionException> { runBlocking { d.handle("serial", args("""{"address": "${SimBluetooth.AWAY}", "text": "ATZ"}""")) } }.message!!
        assertTrue("a scan shows" in error(), error())
        d.handle("scan", args("""{"seconds": 1}"""))
        assertTrue("did not hear it" in error(), error())
    }

    @Test fun anyDeviceInRangeCanBeUsedButTheAddressIsChecked() = runBlocking<Unit> {
        // no list of allowed devices: Bluetooth switched on in the app is the consent (DEVICE_MODEL.md section 3)
        val d = BluetoothDriver("bt", cfg(), SimBluetooth())
        assertEquals("hi", data(d.handle("serial", args("""{"address": "$serial", "text": "hi"}""")))["text"]!!.jsonPrimitive.content)
        assertFailsWith<ActionException> { d.handle("ble_read", args("""{"address": "nope", "service": "181a", "characteristic": "2a6e"}""")) }
    }

    @Test fun servicesReadWriteListenAndSerial() = runBlocking<Unit> {
        val bt = SimBluetooth()
        val d = BluetoothDriver("bt", cfg(), bt)
        val s = data(d.handle("ble_services", args("""{"address": "${thermo.lowercase()}"}""")))
        assertEquals("2a6e", s["services"]!!.jsonArray[0].jsonObject["characteristics"]!!.jsonArray[0].jsonObject["uuid"]!!.jsonPrimitive.content)
        val r = data(d.handle("ble_read", args("""{"address": "$thermo", "service": "181a", "characteristic": "2a6e"}""")))
        assertEquals("34 08", r["hex"]!!.jsonPrimitive.content)
        assertEquals("ok", data(d.handle("ble_read", args("""{"address": "$thermo", "service": "181a", "characteristic": "2a19"}""")))["text"]!!.jsonPrimitive.content)
        // the device's own error becomes the action's
        assertFailsWith<ActionException> { d.handle("ble_read", args("""{"address": "$thermo", "service": "181a", "characteristic": "ffff"}""")) }
        d.handle("ble_write", args("""{"address": "$thermo", "service": "181a", "characteristic": "2a19", "hex": "01 FF:a0"}"""))
        assertContentEquals(byteArrayOf(1, -1, -96), bt.written.last().second)
        assertFailsWith<ActionException> { d.handle("ble_write", args("""{"address": "$thermo", "service": "181a", "characteristic": "2a19", "hex": "0g"}""")) }
        val l = data(d.handle("ble_listen", args("""{"address": "$thermo", "service": "181a", "characteristic": "2a6e", "seconds": 1}""")))
        assertEquals(3, l["count"]!!.jsonPrimitive.int)
        assertEquals("*IDN?\n", data(d.handle("serial", args("""{"address": "$serial", "text": "*IDN?\\n"}""")))["text"]!!.jsonPrimitive.content)
        // emergency_stop closes every connection
        assertTrue(bt.connected().isNotEmpty())
        assertTrue(d.handle("emergency_stop", null)[0]["text"]!!.jsonPrimitive.content.startsWith("closed"))
        assertTrue(bt.connected().isEmpty())
    }

    @Test fun theSignalOfOneDeviceOverTime() = runBlocking<Unit> {
        val bt = SimBluetooth()
        val d = BluetoothDriver("bt", cfg(), bt)
        val r = data(d.handle("signal_strength", args("""{"device": "${thermo.lowercase()}", "seconds": 1}""")))
        assertEquals(thermo, r["device"]!!.jsonPrimitive.content)
        assertEquals(listOf(-62, -58), listOf(r["min_dbm"]!!.jsonPrimitive.int, r["max_dbm"]!!.jsonPrimitive.int))
        assertEquals(-60.0, r["mean_dbm"]!!.jsonPrimitive.content.toDouble(), 0.5)
        assertTrue(r["readings"]!!.jsonPrimitive.int in 20..51 && r["t_s"]!!.jsonArray.size == r["v"]!!.jsonArray.size && r["longest_gap_s"]!!.jsonPrimitive.content.toDouble() < 0.5, "$r")
        // the Wi-Fi the phone is in; a device nobody hears; no device at all
        assertEquals(-50.0, data(d.handle("signal_strength", args("""{"device": "wifi", "seconds": 1}""")))["mean_dbm"]!!.jsonPrimitive.content.toDouble())
        assertTrue("nothing heard" in assertFailsWith<ActionException> { d.handle("signal_strength", args("""{"device": "$serial", "seconds": 1}""")) }.message!!)
        for (bad in listOf("{}", """{"device": "kitchen"}""")) assertFailsWith<ActionException> { d.handle("signal_strength", args(bad)) }
        assertEquals(0, bt.tracking)
        // a long measurement is reduced to stretches
        val many = data(d.handle("signal_strength", args("""{"device": "$thermo", "seconds": 5}""")))
        assertTrue(many["readings"]!!.jsonPrimitive.int > many["v"]!!.jsonArray.size && many["v"]!!.jsonArray.size <= 200, "${many["readings"]}")
        // an instrument of its own is only itself: no Wi-Fi
        val own = BluetoothDriver("bt", DeviceConfig("bt", "k", "bluetooth", args("""{"options": {"address": "$thermo"}}""")), bt)
        assertEquals(thermo, data(own.handle("signal_strength", args("""{"seconds": 1}""")))["device"]!!.jsonPrimitive.content)
        assertFailsWith<ActionException> { own.handle("signal_strength", args("""{"device": "wifi"}""")) }
    }

    @Test fun readingsJustAfterTheEndMakeNoExtraStretch() {
        val d = BluetoothDriver("bt", cfg(), SimBluetooth())
        val all = (0..250).map { it * 0.02 + 0.01 to -60 } // 5.01 s of a 5 s measurement
        val points = d.stretches(all, 5.0)
        assertEquals(200, points.size)
        assertEquals(-60.0, points.last().second)
    }

    @Test fun writingIsExplicitAndEverythingIsCategoryBluetooth() {
        val acts = BluetoothDriver("bt", cfg(), SimBluetooth()).manifest()["actions"]!!.jsonArray.associate { it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject }
        for (w in listOf("ble_write", "serial")) assertEquals("explicit", acts[w]!!["access"]!!.jsonPrimitive.content, w)
        for (n in listOf("scan", "ble_services", "ble_read", "ble_write", "ble_listen", "serial", "disconnect")) assertEquals("bluetooth", acts[n]!!["category"]!!.jsonPrimitive.content, n)
    }

    @Test fun aPhoneWithBluetoothSwitchedOn() {
        val phone = DeviceConfig("p", "k", "phone", buildJsonObject { put("options", buildJsonObject { put("backend", "sim") }) })
        assertTrue("bluetooth" !in PhoneDriver.featuresOf(phone).keys) // never on by default
        val on = PhoneDriver.withShare(phone, setOf("bluetooth"))
        val d = Drivers.create(on)
        assertTrue(d.manifest()["traits"]!!.jsonArray.any { it.jsonPrimitive.content == "bluetooth/1" })
    }

    @Test fun escapesAreDecodedInOnePass() {
        assertEquals("a\nb", BluetoothDriver.unescape("a\\nb"))
        assertEquals("a\\nb", BluetoothDriver.unescape("a\\\\nb")) // an escaped backslash, then n
        assertEquals("tab\there\r\n", BluetoothDriver.unescape("tab\\there\\r\\n"))
        assertEquals("ends with \\", BluetoothDriver.unescape("ends with \\"))
    }

    @Test fun aBluetoothLeInstrumentIsItsOneAddressOnly() = runBlocking<Unit> {
        // added as an instrument of its own (DEVICE_MODEL.md section 2): options.address
        val c = DeviceConfig("thermo", "k", "bluetooth", buildJsonObject { put("options", buildJsonObject { put("backend", "sim"); put("address", thermo.lowercase()) }) })
        val d = BluetoothDriver("thermo", c, SimBluetooth())
        assertTrue(thermo in d.description, d.description)
        assertEquals("34 08", data(d.handle("ble_read", args("""{"service": "181a", "characteristic": "2a6e"}""")))["hex"]!!.jsonPrimitive.content)
        assertEquals("34 08", data(d.handle("ble_read", args("""{"address": "$thermo", "service": "181a", "characteristic": "2a6e"}""")))["hex"]!!.jsonPrimitive.content)
        val e = assertFailsWith<ActionException> { d.handle("serial", args("""{"address": "$serial", "text": "hi"}""")) }
        assertTrue("$thermo only" in e.message!!, e.message)
        // its scan shows only itself, not the phone's surroundings
        assertEquals(listOf(thermo), data(d.handle("scan", args("""{"seconds": 1}""")))["devices"]!!.jsonArray.map { it.jsonObject["address"]!!.jsonPrimitive.content })
    }
}
