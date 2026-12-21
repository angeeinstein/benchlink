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

/** Bluetooth for Claude: scanning, only allowed devices, raw bytes in and out, writes explicit. */
class BluetoothDriverTest {
    private fun cfg() = DeviceConfig("bt", "k", "bluetooth", buildJsonObject { put("options", buildJsonObject { put("backend", "sim") }) })
    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject
    private fun data(out: List<kotlinx.serialization.json.JsonObject>) = out[0]["data"]!!.jsonObject
    private val thermo = SimBluetooth.THERMO
    private val serial = SimBluetooth.SERIAL

    @Test fun aScanListsDevicesAndWhichAreAllowed() = runBlocking<Unit> {
        val d = BluetoothDriver("bt", cfg(), SimBluetooth())
        val r = data(d.handle("scan", args("""{"seconds": 1}""")))
        val devs = r["devices"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(thermo, serial), devs.map { it["address"]!!.jsonPrimitive.content }) // the allowed one first
        assertTrue(devs[0]["allowed"]!!.jsonPrimitive.boolean && !devs[1]["allowed"]!!.jsonPrimitive.boolean)
        assertEquals("01 02", devs[0]["manufacturer_data"]!!.jsonObject["0x0499"]!!.jsonPrimitive.content)
    }

    @Test fun onlyAllowedDevicesCanBeUsed() = runBlocking<Unit> {
        val d = BluetoothDriver("bt", cfg(), SimBluetooth())
        val e = assertFailsWith<ActionException> { d.handle("serial", args("""{"address": "$serial", "text": "hi"}""")) }
        assertTrue("not allowed" in e.message!!, e.message)
        assertFailsWith<ActionException> { d.handle("ble_read", args("""{"address": "nope", "service": "181a", "characteristic": "2a6e"}""")) }
    }

    @Test fun servicesReadWriteListenAndSerial() = runBlocking<Unit> {
        val bt = SimBluetooth(setOf(thermo, serial))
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
}
