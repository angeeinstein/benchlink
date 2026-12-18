package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** upload_arb in the app's driver: a new number file in the instrument's user folder, nothing else. */
class ArbUploadTest {
    private lateinit var dir: File

    @BeforeTest fun setUp() {
        dir = Files.createTempDirectory("userdata").toFile()
        RigolDriver.arbDir = dir.path
        RigolDriver.fileMode = ::posixMode
    }

    private fun posixMode(f: File): Int = Files.getPosixFilePermissions(f.toPath()).sumOf { 1 shl (8 - it.ordinal) }

    @AfterTest fun tearDown() {
        RigolDriver.arbDir = RigolDriver.ARB_DIR
        RigolDriver.fileMode = { null }
    }

    private fun driver(on: Boolean) = Drivers.create(DeviceConfig("scope", "k", "rigol_mho", buildJsonObject {
        put("host", "127.0.0.1"); put("port", 1); if (on) put("arb_upload", true)
    }))

    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun onlyWhenSwitchedOn() = runBlocking<Unit> {
        val off = driver(false)
        assertFalse(off.manifest().toString().contains("upload_arb"))
        assertFailsWith<ActionException> { off.handle("upload_arb", args("""{"name":"x","values":[0,1]}""")) }
        assertTrue(driver(true).manifest().toString().contains("upload_arb"))
    }

    @Test fun onlyForTheInstrumentItRunsOn() {
        val e = assertFailsWith<ConfigException> {
            Drivers.create(DeviceConfig("scope", "k", "rigol_mho", buildJsonObject { put("host", "192.0.2.10"); put("arb_upload", true) }))
        }
        assertTrue("127.0.0.1" in e.message!!, e.message)
    }

    @Test fun writesANewFileAndNeverOverwrites() = runBlocking<Unit> {
        val d = driver(true)
        val out = d.handle("upload_arb", args("""{"name":"heart-1","values":[0,0.5,1,-1.25,3]}"""))[0]["data"] as JsonObject
        assertEquals("/data/UserData/benchlink_heart-1.csv", out.str("file"))
        assertEquals(":SOURce<n>:LOAD:ARBitrary C:/benchlink_heart-1.csv", out.str("load_with"))
        assertEquals(listOf("5", "16384", "0644"), listOf(out["original_points"].toString(), out["written_points"].toString(), out.str("mode")))
        val f = File(dir, "benchlink_heart-1.csv")
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())), "the scope's own app must read it")
        val text = f.readText()
        assertEquals(16384, text.split("\n").dropLast(1).size)
        assertTrue(text.endsWith("\n"))
        val e = assertFailsWith<ActionException> { d.handle("upload_arb", args("""{"name":"heart-1","values":[1,2]}""")) }
        assertTrue("never overwritten" in e.message!!)
        assertEquals(text, f.readText())
    }

    @Test fun aFileTheScopeCannotReadIsNotLeftBehind() = runBlocking<Unit> {
        // the app's files start as 0600 on Android; if opening it for the scope's app does not work, it is an error
        RigolDriver.fileMode = { 0b110_000_000 }
        try {
            val e = assertFailsWith<ActionException> { driver(true).handle("upload_arb", args("""{"name":"x","values":[0,1]}""")) }
            assertTrue("not readable" in e.message!!, e.message)
            assertFalse(File(dir, "benchlink_x.csv").exists(), "an unusable file is not left behind")
        } finally {
            RigolDriver.fileMode = ::posixMode
        }
    }

    @Test fun resampledToOnePeriodOf16384Points() {
        val pts = RigolDriver.arbPoints(Json.parseToJsonElement("[0,1,0,-1]"))
        assertEquals(16384, pts.size)
        assertEquals(listOf(0.0, 1.0, 0.0, -1.0, 0.5, -1.0 / 4096), listOf(pts[0], pts[4096], pts[8192], pts[12288], pts[2048], pts[16383]))
        assertEquals(listOf("-1.000000", "1.000000", "0.000000", "0.007813", "-0.007812", "0.000000", "0.250000"),
            listOf(-1.0, 1.0, 0.0, 1.0 / 128, -1.0 / 128, -4e-7, 0.25).map { RigolDriver.arbNumber(it) })
        assertEquals(listOf("1.000000", "0.999756"), RigolDriver.arbText(Json.parseToJsonElement("[2.441e-06,-2.441e-06]")).split("\n").take(2))
    }

    @Test fun theSameFileAsThePcAgent() {
        // the PC agent's arb_text for the same values, byte for byte (needs Python; CI has it)
        val repo = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "agent/benchlink_agent").isDirectory }
        val values = "[0,0.5,1,-1.25,3,2.441e-06,7,-3,1e3,0.1,0.2,0.3]"
        val py = try {
            ProcessBuilder("python3", "-c", "import json,sys; from benchlink_agent.drivers.rigol_mho import arb_text; sys.stdout.write(arb_text(json.loads(sys.argv[1])))", values)
                .also { it.environment()["PYTHONPATH"] = File(repo, "agent").path }.start()
        } catch (_: Exception) {
            null
        }
        val out = py?.inputStream?.bufferedReader()?.readText()
        assumeTrue(py != null && py.waitFor() == 0 && !out.isNullOrEmpty(), "Python with the benchlink agent is not available")
        assertEquals(out, RigolDriver.arbText(Json.parseToJsonElement(values)))
    }

    @Test fun refusesBadNamesAndValues() = runBlocking<Unit> {
        val d = driver(true)
        for (a in listOf("""{"name":"../etc/x","values":[0,1]}""", """{"name":"A","values":[0,1]}""", """{"name":"x y","values":[0,1]}""",
            """{"name":"ok","values":[1]}""", """{"name":"ok","values":[0,"1"]}""", """{"name":"ok","values":[0,true]}""",
            """{"name":"ok","values":[0,1e999]}""", """{"name":"ok","values":[${(0..16384).joinToString(",")}]}""",
            """{"name":"ok","values":[3,3,3]}""", """{"name":"ok","values":[0,1e16]}""")) {
            assertFailsWith<ActionException>(a.take(60)) { d.handle("upload_arb", args(a)) }
        }
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun aFolderTheAppMayNotWriteIsReported() = runBlocking<Unit> {
        RigolDriver.arbDir = "/proc/benchlink-no-such-dir"
        val e = assertFailsWith<ActionException> { driver(true).handle("upload_arb", args("""{"name":"x","values":[0,1]}""")) }
        assertTrue("cannot write" in e.message!!, e.message)
    }
}
