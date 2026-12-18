package io.github.angeeinstein.benchlink.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The app runs on Android 7.1 (API 25, the MHO900). :core is plain Kotlin/JVM, so Android lint does
 * not see it, and some calls compile fine but fail there at run time (NoSuchMethodError, the app
 * crashes). This scans the sources of :core and :app for the ones known to bite.
 */
class AndroidCompatibilityTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile && File(it, "core").isDirectory }

    private val forbidden = listOf(
        // named regex groups: Kotlin reads them with Matcher.start(String), API 26+
        Regex("""\(\?<[A-Za-z]""") to "named regex group (use numbered groups)",
        Regex("""groups\[\s*"""") to "named-group access groups[\"...\"] (Matcher.start(String) is API 26+)",
        Regex("""\.groups\.get\(\s*"""") to "named-group access groups.get(\"...\")",
        Regex("""java\.util\.Base64""") to "java.util.Base64 is API 26+ (use b64encode/b64decode, okio)",
        Regex("""java\.nio\.file\.""") to "java.nio.file is API 26+ (use java.io.File)",
        Regex("""java\.time\.""") to "java.time is API 26+ (desugared only in :app, not on a plain JVM path)",
    )

    @Test fun noApisTheScopesAndroidLacks() {
        val files = listOf("core/src/main", "app/src/main").flatMap { d -> File(root, d).walkTopDown().filter { it.extension == "kt" }.toList() }
        assertTrue(files.size > 5, "sources not found under $root")
        val hits = files.flatMap { f ->
            f.readLines().withIndex().filter { (_, line) -> line.trimStart().let { !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*") } }.flatMap { (i, line) ->
                forbidden.filter { (re, _) -> re.containsMatchIn(line) }.map { (_, why) -> "${f.relativeTo(root)}:${i + 1}: $why" }
            }
        }
        assertTrue(hits.isEmpty(), "APIs that fail on Android 7.1:\n" + hits.joinToString("\n"))
    }
}
