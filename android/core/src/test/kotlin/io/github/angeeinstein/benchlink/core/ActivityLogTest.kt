package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The device's own activity list: who did what, the last 24 hours, at most 200 entries. */
class ActivityLogTest {
    private var now = 1_000_000_000L
    private val log = ActivityLog { now }
    private val claude = ActivityLog.By("mcp", "octo", "Claude")
    private val dash = ActivityLog.By("dashboard", "octo")

    @Test fun whoSentItIsReadFromTheRequest() {
        assertEquals(claude, ActivityLog.By.of(Json.parseToJsonElement("""{"source":"mcp","user":"octo","client":"Claude"}""") as JsonObject))
        assertNull(ActivityLog.By.of(null))
        assertNull(ActivityLog.By.of(Json.parseToJsonElement("""{"user":"octo"}""") as JsonObject))
        assertEquals("AI agent (Claude)", claude.text())
        assertEquals("AI agent", ActivityLog.By("mcp").text())
        assertEquals("Dashboard (octo)", dash.text())
    }

    @Test fun aRequestRunsThenEnds() {
        val id = log.begin("phone", "capture", "camera", claude)
        assertEquals(listOf("capture"), log.running().map { it.action })
        now += 800
        log.end(id, false, "no camera")
        val e = log.all().single()
        assertTrue(!e.running && !e.ok)
        assertEquals("no camera", e.error)
        assertEquals("AI agent (Claude)", e.byText)
        assertTrue(log.running().isEmpty())
    }

    @Test fun repeatsWithinAMinuteAreOneEntry() {
        repeat(3) { log.end(log.begin("phone", "capture", "camera", dash), true, null); now += 2000 }
        log.end(log.begin("phone", "capture", "camera", claude), true, null) // someone else
        now += 120_000
        log.end(log.begin("phone", "capture", "camera", claude), true, null) // much later
        val all = log.all()
        assertEquals(listOf(1, 1, 3), all.map { it.count })
        assertEquals(listOf(claude, claude, dash), all.map { it.by })
    }

    @Test fun onlyTheLastDayAndAtMost200() {
        log.end(log.begin("phone", "old", null, null), true, null)
        now += ActivityLog.KEEP_MS + 1
        for (i in 0 until 250) log.end(log.begin("phone", "a$i", null, if (i % 2 == 0) dash else claude), true, null)
        val all = log.all()
        assertEquals(ActivityLog.MAX, all.size)
        assertEquals("a249", all.first().action)
        assertTrue(all.none { it.action == "old" })
    }

    @Test fun keptOverARestart() {
        log.end(log.begin("phone", "capture", "camera", claude), true, null)
        log.begin("phone", "record", "microphone", dash) // still running when the app stops
        val again = ActivityLog { now }
        again.load(log.toJson())
        val all = again.all()
        assertEquals(listOf("record", "capture"), all.map { it.action })
        assertTrue(!all[0].running && !all[0].ok && all[0].error!!.contains("stopped"))
        assertEquals(claude, all[1].by)
        again.load("not json") // ignored
        assertEquals(2, again.all().size)
    }

    @Test fun whatIsInUseNowAndForWhom() = kotlinx.coroutines.runBlocking {
        assertTrue(log.inUse().isEmpty())
        kotlinx.coroutines.withContext(ActivityLog.Caller(claude)) {
            log.track("camera") {
                assertEquals(listOf("camera" to claude), log.inUse().map { it.resource to it.by })
            }
            // work that outlives the request (a measurement from measure_start) takes the caller along
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
            val caller = kotlin.coroutines.coroutineContext[ActivityLog.Caller]!!
            scope.launch(caller) { log.track("microphone") { assertEquals(claude, log.inUse().single().by) } }.join()
        }
        log.track("location") { assertNull(log.inUse().single().by) } // the app itself (a test picture)
        assertTrue(log.inUse().isEmpty())
    }
}
