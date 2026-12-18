package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Actions of the program itself (the app's app_update), added to a device's driver. */
class AgentActionTest {
    private fun driver() = Drivers.create(DeviceConfig("scope", "k", "rigol_mho", buildJsonObject { put("host", "127.0.0.1"); put("port", 1) }))

    @Test fun anAgentActionIsInTheManifestAndRuns() = runBlocking<Unit> {
        val d = driver()
        d.addAgentAction(ActionSpec("app_update", "update", mutating = true, access = "dashboard")) { Protocol.text("checked") }
        val entry = d.manifest()["actions"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "app_update" }
        assertEquals("dashboard", entry["access"]!!.jsonPrimitive.content)
        assertEquals("checked", d.handle("app_update", JsonObject(emptyMap()))[0]["text"]!!.jsonPrimitive.content)
    }

    @Test fun itNeverReplacesOneOfTheDriversActions() {
        assertFailsWith<IllegalArgumentException> { driver().addAgentAction(ActionSpec("scpi", "x")) { null } }
        assertFailsWith<IllegalArgumentException> { driver().addAgentAction(ActionSpec("emergency_stop", "x")) { null } }
    }
}
