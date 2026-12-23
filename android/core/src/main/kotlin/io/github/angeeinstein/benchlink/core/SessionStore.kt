package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.RandomAccessFile

/**
 * The recorded sessions on this device ([SessionDriver]): one folder each under [dir], with
 * session.json (what it is) and its data files. Nothing here leaves the device by itself. The
 * picture series ([SeriesDriver]) are kept the same way in a folder of their own ([what] "series").
 *
 * All together they take at most [maxBytes], and never more than half of the space they could have:
 * the oldest go first, except those the owner keeps and the one being recorded.
 */
class SessionStore(val dir: File, private val maxBytes: Long = MAX_BYTES, private val what: String = "session", private val freeBytes: () -> Long = { dir.usableSpace }) {
    private val metaName = "$what.json"

    init {
        dir.mkdirs()
        // one that was cut off (the app or the phone stopped): its files are complete up to then
        for (id in ids()) if (!isActive(id)) runCatching { repair(id) }.onFailure { Log.w("benchlink", "$what $id: ${it.message}") }
    }

    private fun isActive(id: String) = File(dir, id).absolutePath in active
    /** [id] is being recorded from now on: it is neither deleted nor repaired until [ended]. */
    fun begun(id: String) { active += File(dir, id).absolutePath }
    fun ended(id: String) { active -= File(dir, id).absolutePath }

    /** Oldest first (the id is the time it began). */
    fun ids(): List<String> = dir.listFiles()?.filter { it.isDirectory && ID_RE.matches(it.name) }?.map { it.name }?.sorted() ?: emptyList()

    fun folder(id: String): File {
        val f = File(dir, id)
        if (!ID_RE.matches(id) || !f.isDirectory) throw ActionException("no $what '$id' on this device (${what}_list shows them)")
        return f
    }

    /** What session.json (series.json) says. */
    fun meta(id: String): JsonObject = Protocol.json.parseToJsonElement(File(folder(id), metaName).readText()).jsonObject

    /** Written beside the old one first, so a crash never leaves half a file. */
    fun writeMeta(id: String, m: JsonObject) = synchronized(this) {
        val f = folder(id)
        val tmp = File(f, "$metaName.tmp")
        tmp.writeText(Protocol.dumps(m))
        if (!tmp.renameTo(File(f, metaName))) throw java.io.IOException("could not write $metaName")
    }

    fun update(id: String, vararg fields: Pair<String, JsonPrimitive>) = synchronized(this) { writeMeta(id, JsonObject(meta(id) + fields)) }

    /** The data files a person can download, session.json included, by name. */
    fun files(id: String): List<File> = folder(id).listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }?.sortedBy { it.name } ?: emptyList()

    /** One of the session's own files (never a path from the request). */
    fun file(id: String, name: String): File = files(id).firstOrNull { it.name == name } ?: throw ActionException("$what $id has no file '$name' (it has ${files(id).joinToString { it.name }})")

    fun bytes(id: String): Long = files(id).sumOf { it.length() }
    fun total(): Long = ids().sumOf { bytes(it) }
    fun limit(): Long = minOf(maxBytes, (freeBytes() + total()) / 2)
    fun free(): Long = freeBytes()

    fun isKept(id: String): Boolean = runCatching { (meta(id)["kept"] as? JsonPrimitive)?.booleanOrNull == true }.getOrDefault(false)

    fun delete(id: String) {
        if (isActive(id)) throw ActionException("$what $id is being recorded: ${what}_stop first")
        if (!folder(id).deleteRecursively()) throw ActionException("$what $id could not be deleted completely")
    }

    /** Whether [bytes] more fit beside what cannot be deleted (kept ones, the running one). */
    fun fits(bytes: Long): Boolean = synchronized(this) { ids().filter { isActive(it) || isKept(it) }.sumOf { bytes(it) } + bytes <= limit() }

    /** Deletes the oldest sessions until they fit; false: what is left (kept ones, the running one) still does not. */
    fun makeRoom(): Boolean = synchronized(this) {
        while (total() > limit()) {
            val oldest = ids().firstOrNull { !isActive(it) && !isKept(it) } ?: return false
            Log.i("benchlink", "$what $oldest is deleted to make room")
            delete(oldest)
        }
        true
    }

    /** A new session's folder; the id is its start (UTC). */
    fun create(now: java.util.Date = java.util.Date()): String = synchronized(this) {
        val base = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(now)
        val id = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { !File(dir, it).exists() }
        if (!File(dir, id).mkdirs()) throw ActionException("the session's folder could not be made (is the storage full?)")
        id
    }

    private fun repair(id: String) {
        val f = folder(id)
        val m = runCatching { meta(id) }.getOrNull()
        if (m == null) { // it ended before its first line of session.json
            f.deleteRecursively()
            return
        }
        if (m.str("state") != "recording") return
        val wav = File(f, AUDIO)
        val rate = m.num("sample_rate")?.toInt()
        var end = m.num("duration_s") ?: 0.0
        if (wav.isFile && rate != null) {
            finishWav(wav, rate)
            // on the session's clock: the sound may have begun later than the session
            end = maxOf(end, SessionDriver.AudioClock.of(m, rate).time((wav.length() - WAV_HEADER) / 2))
        }
        for (c in f.listFiles().orEmpty()) if (c.name.endsWith(".csv")) lastTime(c)?.let { end = maxOf(end, it) }
        writeMeta(id, JsonObject(m + mapOf("state" to JsonPrimitive("done"), "ended_by" to JsonPrimitive("interrupted: the app or the phone stopped"), "duration_s" to Protocol.num(Math.round(end * 1000) / 1000.0))))
        Log.i("benchlink", "$what $id was interrupted: kept up to ${end.toInt()} s")
    }

    /** The time in the last complete line of a CSV file; the unfinished one after it is cut off. */
    private fun lastTime(f: File): Double? = RandomAccessFile(f, "rw").use { r ->
        val from = maxOf(0, r.length() - 4096)
        val tail = ByteArray((r.length() - from).toInt())
        r.seek(from); r.readFully(tail)
        val end = tail.lastIndexOf('\n'.code.toByte())
        if (end < 0) return null
        r.setLength(from + end + 1)
        String(tail, 0, end, Charsets.UTF_8).substringAfterLast('\n').substringBefore(',').toDoubleOrNull()
    }

    companion object {
        const val AUDIO = "audio.wav"
        const val WAV_HEADER = 44L
        const val MAX_BYTES = 2_000_000_000L
        val ID_RE = Regex("^[0-9]{8}-[0-9]{6}(-[0-9]{1,3})?$")

        /** The folders being recorded into in this process (also by a driver that is just closing). */
        private val active: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** The WAV header for [data] bytes of 16-bit mono sound. */
        fun wavHeader(data: Long, rate: Int): ByteArray = java.nio.ByteBuffer.allocate(WAV_HEADER.toInt()).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt((36 + data).toInt()); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(data.toInt())
        }.array()

        /** The header with the length the file really has (whole samples). */
        fun finishWav(f: File, rate: Int) = RandomAccessFile(f, "rw").use { r ->
            val data = maxOf(0, r.length() - WAV_HEADER) / 2 * 2
            r.setLength(WAV_HEADER + data)
            r.seek(0); r.write(wavHeader(data, rate))
        }
    }
}
