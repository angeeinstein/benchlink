package io.github.angeeinstein.benchlink.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * JUnit silently skips a test method that returns a value. A test written as `= runBlocking { ... }`
 * returns whatever its last line gives (e.g. assertFailsWith's exception): write runBlocking<Unit>.
 */
class TestsRunTest {
    @Test fun everyTestReturnsUnit() {
        val bad = File("src/test/kotlin").walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                if (Regex("""@Test\s+fun\s+\w+\(\)\s*=\s*runBlocking\s*\{""").containsMatchIn(line)) "${f.name}:${i + 1}" else null
            }
        }.toList()
        assertEquals(emptyList(), bad, "use runBlocking<Unit> { ... } (JUnit skips tests that return a value)")
    }
}
