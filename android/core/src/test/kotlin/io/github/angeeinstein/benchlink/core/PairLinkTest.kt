package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pairing with a one-time link (docs/DEVICE_MODEL.md section 1): the link, the request, the configuration. */
class PairLinkTest {
    private val token = "AbCdEfGhIjKlMnOpQrSt_-"
    private val key = "gokYMthtCDH36UTS6Q7jZby0iEp5w8mNW7i5o4nr4LM"

    @Test fun bothFormsOfTheLinkAreRead() {
        val a = PairLink.parse("benchlink://pair?hub=wss%3A%2F%2Fbench.example&t=$token")!!
        assertEquals(PairLink.Target("wss://bench.example/device/connect", "https://bench.example/device/connect/pair", token), a)
        val b = PairLink.parse("  https://bench.example/device/connect/pair#$token \n")!!
        assertEquals(a, b)
        val local = PairLink.parse("http://localhost:8787/device/connect/pair#$token")!!
        assertEquals("ws://localhost:8787/device/connect", local.hubUrl)
        assertEquals("http://localhost:8787/device/connect/pair", local.pairUrl)
        assertTrue(token !in a.toString())
    }

    @Test fun aBrokenEscapeIsAnInvalidLinkNotACrash() {
        assertFailsWith<ConfigException> { PairLink.parse("benchlink://pair?hub=%&t=$token") }
        assertFailsWith<ConfigException> { PairLink.parse("benchlink://pair?hub=wss%3A%2F%2Fx&t=%zz") }
        // an address OkHttp would refuse later (port no number): refused while reading the link
        assertFailsWith<ConfigException> { PairLink.parse("https://bench.example:abc/device/connect/pair#$token") }
        assertFailsWith<ConfigException> { PairLink.parse("benchlink://pair?hub=wss%3A%2F%2Fbench.example%3Aabc&t=$token") }
    }

    @Test fun pairingAgainKeepsWhatTheEarlierPhoneHadInItsFile() {
        val current = "[hub]\nurl = \"wss://bench.example\"\n[[device]]\nid = \"old-phone\"\ndriver = \"phone\"\nkey = \"bl_dev_abcdefghijklmnopqrstuvwxyz012345\"\n" +
            "[device.options]\nfeatures = [\"camera\", \"sensors\"]\n[device.options.camera]\nwidth = 640\n"
        val cfg = Config.parse(PairLink.plan(current, "wss://bench.example/device/connect", PairLink.Paired("galaxy", key, "")).text)
        val d = cfg.devices.single()
        assertEquals("galaxy" to key, d.id to d.key)
        val opts = d.raw["options"] as kotlinx.serialization.json.JsonObject
        assertEquals("[\"camera\",\"sensors\"]", opts["features"].toString())
        assertEquals("640", ((opts["camera"] as kotlinx.serialization.json.JsonObject)["width"] as kotlinx.serialization.json.JsonPrimitive).content)
    }

    @Test fun otherTextIsNoPairingLinkAndBrokenLinksAreRefused() {
        assertNull(PairLink.parse("hello"))
        assertNull(PairLink.parse("https://bench.example/app/devices"))
        assertNull(PairLink.parse("benchlink://connect?hub=wss://x&id=a&key=b"))
        assertFailsWith<ConfigException> { PairLink.parse("https://bench.example/device/connect/pair") }
        assertFailsWith<ConfigException> { PairLink.parse("https://bench.example/device/connect/pair#short") }
        assertFailsWith<ConfigException> { PairLink.parse("benchlink://pair?t=$token") }
        assertFailsWith<ConfigException> { PairLink.parse("benchlink://pair?hub=javascript:alert(1)&t=$token") }
    }

    @Test fun pairingSendsTheSecretAndNameAndReadsTheNewDevice() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"ok":true,"device_id":"galaxy-s24-ultra","label":"bench phone","key":"$key","hub_url":"wss://x"}"""))
            server.start()
            val target = PairLink.parse(server.url(PairLink.PATH).toString() + "#" + token)!!
            val p = PairLink.pair(target, "Galaxy S24 Ultra", "bench phone")
            assertEquals(PairLink.Paired("galaxy-s24-ultra", key, "bench phone"), p)
            assertTrue(key !in p.toString())
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals(PairLink.PATH, req.path)
            val body = Json.parseToJsonElement(req.body.readUtf8()).jsonObject
            assertEquals(token, body["token"]!!.jsonPrimitive.content)
            assertEquals("Galaxy S24 Ultra", body["name"]!!.jsonPrimitive.content)
        }
    }

    @Test fun benchlinksReasonIsShownWhenItRefuses() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(410).setBody("""{"ok":false,"error":"This pairing link is unknown, used already or expired"}"""))
            server.enqueue(MockResponse().setBody("""{"ok":true,"device_id":"Bad Id","key":"$key"}"""))
            server.start()
            val target = PairLink.parse(server.url(PairLink.PATH).toString() + "#" + token)!!
            val e = assertFailsWith<ConfigException> { PairLink.pair(target, "x") }
            assertTrue("expired" in (e.message ?: ""), e.message)
            assertFailsWith<ConfigException> { PairLink.pair(target, "x") }
        }
    }

    @Test fun pairingReplacesThePhoneAndKeepsInstrumentsOnTheSameBenchlink() {
        val current = """
            [hub]
            url = "wss://bench.example"
            [[device]]
            id = "old-phone"
            driver = "phone"
            key = "bl_dev_abcdefghijklmnopqrstuvwxyz012345"
            [[device]]
            id = "serial-1"
            driver = "serial"
            key = "bl_dev_abcdefghijklmnopqrstuvwxyz012345"
            [device.options]
            baud = 115200
        """.trimIndent()
        val p = PairLink.plan(current, "wss://bench.example/device/connect", PairLink.Paired("galaxy", key, "bench phone"))
        assertNull(p.replacesHub)
        assertEquals(listOf("old-phone"), p.replacesPhones)
        val cfg = Config.parse(p.text)
        assertEquals(listOf("serial-1" to "serial", "galaxy" to "phone"), cfg.devices.map { it.id to it.driver })
        assertEquals(key, cfg.devices.first { it.id == "galaxy" }.key)
        assertEquals("115200", ((cfg.devices.first { it.id == "serial-1" }.raw["options"] as kotlinx.serialization.json.JsonObject)["baud"] as kotlinx.serialization.json.JsonPrimitive).content)
    }

    @Test fun anotherBenchlinkStartsANewConfiguration() {
        val current = "[hub]\nurl = \"wss://old.example\"\n[[device]]\nid = \"a\"\ndriver = \"phone\"\nkey = \"bl_dev_abcdefghijklmnopqrstuvwxyz012345\"\n"
        val p = PairLink.plan(current, "wss://bench.example/device/connect", PairLink.Paired("galaxy", key, ""))
        assertEquals("wss://old.example/device/connect", p.replacesHub)
        assertEquals(listOf("galaxy"), Config.parse(p.text).devices.map { it.id })
        assertEquals(listOf("galaxy"), Config.parse(PairLink.plan(null, "wss://bench.example/device/connect", PairLink.Paired("galaxy", key, "")).text).devices.map { it.id })
    }

    @Test fun theNameComesFromThePhone() {
        assertEquals("Lab phone", PairLink.suggestName("Lab phone", "samsung", "SM-S928B"))
        assertEquals("samsung SM-S928B", PairLink.suggestName(null, "samsung", "SM-S928B"))
        assertEquals("Google Pixel 8", PairLink.suggestName("", "Google", "Pixel 8"))
        assertEquals("Pixel 8", PairLink.suggestName("", "pixel", "Pixel 8"))
        assertEquals("phone", PairLink.suggestName(null, null, null))
    }
}
