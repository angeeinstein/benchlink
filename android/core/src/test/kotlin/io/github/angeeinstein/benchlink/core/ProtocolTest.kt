package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The same cases as agent/tests/test_protocol.py. */
class ProtocolTest {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    /** The hub's reassembly, as protocol.reassemble in the Python agent. */
    private fun reassemble(head: JsonObject, chunks: List<JsonObject>): JsonObject {
        val n = head["chunks"]!!.jsonPrimitive.int
        val bySeq = chunks.associateBy { it["seq"]!!.jsonPrimitive.int }
        require(bySeq.keys.sorted() == (0 until n).toList()) { "missing or duplicate chunks" }
        val payload = (0 until n).map { Base64.getDecoder().decode(bySeq[it]!!.str("data_b64")) }.reduce { a, b -> a + b }
        val content = head["content"]!!.jsonArray.map { el ->
            val item = el.jsonObject
            if (item.bool("chunked") != true) return@map item
            val rest = item.filterKeys { it != "chunked" }
            JsonObject(rest + when (item.str("type")) {
                "image" -> "data" to JsonPrimitive(Base64.getEncoder().encodeToString(payload))
                "text" -> "text" to JsonPrimitive(String(payload, Charsets.UTF_8))
                else -> "data" to Json.parseToJsonElement(String(payload, Charsets.UTF_8))
            })
        }
        return JsonObject(head.filterKeys { it != "chunks" } + ("content" to JsonArray(content)))
    }

    @Test fun helloRoundTrip() {
        val msg = Protocol.hello("mho934", "v", buildJsonObject { put("actions", JsonArray(emptyList())) }, null)
        val back = Protocol.parse(Protocol.dumps(msg))
        assertEquals("hello", back.str("type"))
        assertEquals(1, back["protocol"]!!.jsonPrimitive.int)
        assertFalse("key" in back)
        assertTrue("key" in Protocol.hello("x", "v", JsonObject(emptyMap()), "k"))
    }

    @Test fun pingFrameIsExact() {
        assertEquals("""{"type":"ping"}""", Protocol.PING_FRAME)
        assertEquals("""{"type":"pong"}""", Protocol.PONG_FRAME)
    }

    @Test fun parseRejects() {
        for (bad in listOf("[]", "1", """{"x":1}""", """{"type":3}""", "not json")) {
            assertFailsWith<IllegalArgumentException>(bad) { Protocol.parse(bad) }
        }
        assertEquals(1, Protocol.parse("""{"type":"request","future":1}""")["future"]!!.jsonPrimitive.int)
    }

    @Test fun nonFiniteNumbersBecomeNull() {
        assertEquals("""{"v":null}""", Protocol.dumps(buildJsonObject { put("v", Protocol.num(Double.NaN)) }))
    }

    @Test fun smallResponseSingleFrame() {
        val frames = Protocol.responseFrames("r1", true, listOf(Protocol.text("hi")))
        assertEquals(1, frames.size)
        assertEquals("hi", obj(frames[0])["content"]!!.jsonArray[0].jsonObject.str("text"))
    }

    @Test fun imageIsChunkedAndReassembled() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + Random(1).nextBytes(250_000)
        val frames = Protocol.responseFrames("r2", true, listOf(Protocol.text("caption"), Protocol.image(png)), null, 49152, 262144)
        val head = obj(frames[0])
        assertEquals(6, head["chunks"]!!.jsonPrimitive.int)
        assertEquals(7, frames.size)
        val marker = head["content"]!!.jsonArray[1].jsonObject
        assertEquals(true, marker.bool("chunked"))
        assertFalse("data" in marker)
        val chunks = frames.drop(1).map { obj(it) }
        chunks.forEachIndexed { i, c ->
            assertEquals(i, c["seq"]!!.jsonPrimitive.int)
            if (i < chunks.size - 1) assertEquals(49152, Base64.getDecoder().decode(c.str("data_b64")).size)
        }
        frames.forEach { assertTrue(it.toByteArray().size <= 262144) }
        val back = reassemble(head, chunks.reversed())
        assertContentEquals(png, Base64.getDecoder().decode(back["content"]!!.jsonArray[1].jsonObject.str("data")))
        assertEquals("caption", back["content"]!!.jsonArray[0].jsonObject.str("text"))
        assertFalse("chunks" in back)
    }

    @Test fun textAndJsonChunking() {
        val big = "x".repeat(400_000)
        var frames = Protocol.responseFrames("r3", true, listOf(Protocol.text(big)))
        assertEquals(big, reassemble(obj(frames[0]), frames.drop(1).map { obj(it) })["content"]!!.jsonArray[0].jsonObject.str("text"))
        val data = buildJsonObject { put("v", JsonArray((0 until 60000).map { JsonPrimitive(it) })) }
        frames = Protocol.responseFrames("r4", true, listOf(Protocol.jsonContent(data)))
        assertTrue(frames.size > 1)
        assertEquals(data, reassemble(obj(frames[0]), frames.drop(1).map { obj(it) })["content"]!!.jsonArray[0].jsonObject["data"])
    }

    @Test fun telemetryFramesSplitBySize() {
        val samples = (0 until 50).map { 1000.0 + it to buildJsonObject { put("out1.v", it * 0.1) } }
        val frames = Protocol.telemetryFrames(samples, 400)
        assertTrue(frames.size > 1)
        frames.forEach { assertTrue(it.toByteArray().size <= 400, it) }
        val count = frames.sumOf { f -> obj(f)["samples"]?.jsonArray?.size ?: 1 }
        assertEquals(50, count)
        assertEquals("""{"type":"telemetry","t":1.235,"values":{"a":1}}""",
            Protocol.dumps(Protocol.telemetry(listOf(1.2346 to buildJsonObject { put("a", 1) }))))
    }

    private val schema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("channel") { put("type", "string"); put("enum", JsonArray(listOf(JsonPrimitive("CHAN1"), JsonPrimitive("CHAN2")))); put("default", "CHAN1") }
            putJsonObject("points") { put("type", "integer"); put("minimum", 1); put("maximum", 1000) }
            putJsonObject("flag") { put("type", "boolean") }
        }
        put("required", JsonArray(emptyList()))
        put("additionalProperties", false)
    }

    @Test fun validateDefaultsAndCase() {
        assertEquals(obj("""{"channel":"CHAN1"}"""), Protocol.validateArgs(obj("{}"), schema))
        assertEquals("CHAN2", Protocol.validateArgs(obj("""{"channel":"chan2"}"""), schema).str("channel"))
        assertEquals("5", Protocol.validateArgs(obj("""{"points":5.0}"""), schema)["points"].toString())
    }

    @Test fun validateErrors() {
        for (bad in listOf("""{"channel":"CHAN9"}""", """{"points":0}""", """{"points":"5"}""", """{"points":true}""", """{"zzz":1}""", "[]")) {
            assertFailsWith<IllegalArgumentException>(bad) { Protocol.validateArgs(Json.parseToJsonElement(bad), schema) }
        }
        assertFailsWith<IllegalArgumentException> {
            Protocol.validateArgs(obj("{}"), obj("""{"type":"object","properties":{"a":{}},"required":["a"]}"""))
        }
    }

    @Test fun backoff() {
        assertEquals(1.0, Protocol.backoffDelay(0, null) { 1.0 })
        assertEquals(8.0, Protocol.backoffDelay(3, null) { 1.0 })
        assertEquals(60.0, Protocol.backoffDelay(20, null) { 1.0 })
        assertEquals(4.0, Protocol.backoffDelay(3, null) { 0.0 })
        for (code in listOf(4401, 4403, 4409)) assertEquals(60.0, Protocol.backoffDelay(0, code))
    }
}
