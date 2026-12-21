package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Instruments as their own devices behind the phone (docs/DEVICE_MODEL.md section 2). */
class InstrumentLinkTest {
    private val phoneKey = "phoneKeyAbcdefghijklmnopqrstuvwxyz0123456789"
    private val key = "gokYMthtCDH36UTS6Q7jZby0iEp5w8mNW7i5o4nr4LM"

    private fun hub(server: MockWebServer) = server.url("/device/connect").toString().replace("http://", "ws://")

    @Test fun theAddressComesFromTheHubUrl() {
        assertEquals("https://bench.example/device/connect/instrument", InstrumentLink.url("wss://bench.example/device/connect"))
        assertEquals("http://127.0.0.1:8787/device/connect/instrument", InstrumentLink.url("ws://127.0.0.1:8787/device/connect/"))
    }

    @Test fun addingSendsThePhonesKeyAndReadsTheInstrument() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"ok":true,"device_id":"rd6024","label":"Riden RD6024","key":"$key","gateway_id":"galaxy"}"""))
            server.start()
            val a = InstrumentLink.add(hub(server), phoneKey, "RD6024", "Riden RD6024")
            assertEquals(InstrumentLink.Added("rd6024", key, "Riden RD6024"), a)
            assertTrue(key !in a.toString())
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals(InstrumentLink.PATH, req.path)
            assertEquals("Bearer $phoneKey", req.getHeader("Authorization"))
            assertEquals("RD6024", Json.parseToJsonElement(req.body.readUtf8()).jsonObject["name"]!!.jsonPrimitive.content)
        }
    }

    @Test fun benchlinksReasonIsShownWhenItRefuses() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"ok":false,"error":"galaxy has 16 instruments already: remove one first"}"""))
            server.start()
            val e = assertFailsWith<ConfigException> { InstrumentLink.add(hub(server), phoneKey, "x", "") }
            assertTrue("16 instruments" in e.message!!, e.message)
        }
    }

    @Test fun removingDeletesItAndGoneIsFine() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"ok":true}"""))
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"ok":false,"error":"not an instrument"}"""))
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"ok":false,"error":"not an instrument of galaxy"}"""))
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"ok":false,"error":"send this device's own key"}"""))
            server.start()
            assertTrue(InstrumentLink.remove(hub(server), phoneKey, "rd6024"))
            assertEquals("DELETE ${InstrumentLink.PATH}/rd6024", server.takeRequest().let { "${it.method} ${it.path}" })
            assertTrue(InstrumentLink.remove(hub(server), phoneKey, "rd6024")) // gone already
            // added with a key from the dashboard: not this phone's to delete, and not reported as deleted
            assertEquals(false, InstrumentLink.remove(hub(server), phoneKey, "rd6024"))
            val e = assertFailsWith<ConfigException> { InstrumentLink.remove(hub(server), phoneKey, "rd6024") }
            assertTrue("own key" in e.message!!, e.message)
        }
    }

    @Test fun aNewPhoneTakesOverItsInstruments() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"ok":true,"device_id":"rd6024","gateway_id":"galaxy-2"}"""))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"ok":false,"error":"key: the instrument's own device key"}"""))
            server.start()
            InstrumentLink.adopt(hub(server), phoneKey, key)
            val req = server.takeRequest()
            assertEquals("POST ${InstrumentLink.PATH}/adopt", "${req.method} ${req.path}")
            assertEquals("Bearer $phoneKey", req.getHeader("Authorization"))
            assertEquals(key, Json.parseToJsonElement(req.body.readUtf8()).jsonObject["key"]!!.jsonPrimitive.content)
            assertFailsWith<ConfigException> { InstrumentLink.adopt(hub(server), phoneKey, "x".repeat(20)) }
        }
    }

    @Test fun theInstrumentIsAddedToTheConfiguration() {
        val current = "[hub]\nurl = \"wss://bench.example\"\n[[device]]\nid = \"galaxy\"\ndriver = \"phone\"\nkey = \"$phoneKey\"\n"
        val dev = JsonObject(mapOf("id" to JsonPrimitive("rd6024"), "driver" to JsonPrimitive("serial"), "key" to JsonPrimitive(key),
            "options" to JsonObject(mapOf("usb" to JsonPrimitive("1a86:7523"), "baud" to JsonPrimitive(115200)))))
        val cfg = Config.parse(InstrumentLink.withDevice(current, dev), env = { null })
        assertEquals(listOf("galaxy" to "phone", "rd6024" to "serial"), cfg.devices.map { it.id to it.driver })
        assertEquals(key, cfg.devices[1].key)
    }

    @Test fun howAnInstrumentIsAttached() {
        fun dev(driver: String, opts: String) = Config.parse("[hub]\nurl = \"wss://x\"\n[[device]]\nid = \"d\"\ndriver = \"$driver\"\nkey = \"$key\"\n[device.options]\n$opts\n", env = { null }).devices.single()
        assertEquals("usb:1a86:7523", InstrumentLink.selectorOf(dev("serial", "usb = \"1A86:7523\"")))
        assertEquals("usb:", InstrumentLink.selectorOf(dev("usbtmc", "backend = \"sim\"")))
        assertEquals("bt:98:D3:31:00:00:02", InstrumentLink.selectorOf(dev("serial", "bluetooth = \"98:d3:31:00:00:02\"")))
        assertEquals("bt:A4:C1:38:00:00:01", InstrumentLink.selectorOf(dev("bluetooth", "address = \"a4:c1:38:00:00:01\"")))
        assertEquals(null, InstrumentLink.selectorOf(dev("bluetooth", "backend = \"sim\"")))
    }
}
