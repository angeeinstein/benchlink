package io.github.angeeinstein.benchlink.core

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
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
    }

    @AfterTest fun tearDown() {
        RigolDriver.arbDir = RigolDriver.ARB_DIR
    }

    private fun driver(on: Boolean) = Drivers.create(DeviceConfig("scope", "k", "rigol_mho", buildJsonObject {
        put("host", "127.0.0.1"); put("port", 1); if (on) put("arb_upload", true)
    }))

    private fun args(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test fun onlyWhenSwitchedOn() = runBlocking {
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

    @Test fun writesANewFileAndNeverOverwrites() = runBlocking {
        val d = driver(true)
        val out = d.handle("upload_arb", args("""{"name":"heart-1","values":[0,0.5,1,-1.25,3]}"""))[0]["data"] as JsonObject
        assertEquals("/data/UserData/benchlink_heart-1.txt", out.str("file"))
        assertEquals(""":SOURce<n>:LOAD:ARBitrary "C:/benchlink_heart-1.txt"""", out.str("load_with"))
        assertEquals("0\n0.5\n1\n-1.25\n3\n", File(dir, "benchlink_heart-1.txt").readText())
        val e = assertFailsWith<ActionException> { d.handle("upload_arb", args("""{"name":"heart-1","values":[1,2]}""")) }
        assertTrue("never overwritten" in e.message!!)
        assertEquals("0\n0.5\n1\n-1.25\n3\n", File(dir, "benchlink_heart-1.txt").readText())
    }

    @Test fun refusesBadNamesAndValues() = runBlocking {
        val d = driver(true)
        for (a in listOf("""{"name":"../etc/x","values":[0,1]}""", """{"name":"A","values":[0,1]}""", """{"name":"x y","values":[0,1]}""",
            """{"name":"ok","values":[1]}""", """{"name":"ok","values":[0,"1"]}""", """{"name":"ok","values":[0,true]}""",
            """{"name":"ok","values":[0,1e999]}""", """{"name":"ok","values":[${(0..16384).joinToString(",")}]}""")) {
            assertFailsWith<ActionException>(a.take(60)) { d.handle("upload_arb", args(a)) }
        }
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun aFolderTheAppMayNotWriteIsReported() = runBlocking {
        RigolDriver.arbDir = "/proc/benchlink-no-such-dir"
        val e = assertFailsWith<ActionException> { driver(true).handle("upload_arb", args("""{"name":"x","values":[0,1]}""")) }
        assertTrue("cannot write" in e.message!!, e.message)
    }
}
