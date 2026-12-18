package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

/** Where the screen relay connects: on the MHO900 itself its web control listens on 8080. */
class RemoteScreenUrlTest {
    private fun driver(host: String, explicit: String? = null) = Drivers.create(DeviceConfig("s", "k", "rigol_mho", buildJsonObject {
        put("host", host); put("remote_screen", true); if (explicit != null) put("remote_screen_url", explicit)
    }))

    private fun url(host: String, explicit: String? = null) = driver(host, explicit).remoteScreenUrl

    @Test fun onTheScopeItselfPort8080() {
        assertEquals("ws://127.0.0.1:8080", url("127.0.0.1"))
        assertEquals("ws://127.0.0.1:8080", url("localhost"))
    }

    @Test fun bothPortsAreCandidatesInTheOrderThatFits() {
        assertEquals(listOf("ws://127.0.0.1:8080", "ws://127.0.0.1"), driver("127.0.0.1").remoteScreenUrls)
        assertEquals(listOf("ws://192.0.2.10", "ws://192.0.2.10:8080"), driver("192.0.2.10").remoteScreenUrls)
        assertEquals(listOf("ws://127.0.0.1:9"), driver("127.0.0.1", "ws://127.0.0.1:9").remoteScreenUrls) // given: only that
    }

    @Test fun fromTheLanAndExplicitAddressesUnchanged() {
        assertEquals("ws://192.0.2.10", url("192.0.2.10"))
        assertEquals("ws://127.0.0.1:9", url("127.0.0.1", "ws://127.0.0.1:9"))
    }
}
