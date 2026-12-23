package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * What benchlink did on this device (docs/DEVICE_MODEL.md section 6): every request the hub sent,
 * who sent it (its `by`, docs/PROTOCOL.md section 3.4), how it ended. Only the last 24 hours and at
 * most [MAX] entries, on the device itself; older ones are in the dashboard's activity. Repeats
 * of the same action by the same caller within a minute (a dashboard page that refreshes a picture)
 * become one entry with a count.
 */
class ActivityLog(private val clock: () -> Long = System::currentTimeMillis) {
    /** Who sent a request: an AI agent (MCP, with the name it registered) or a person in the dashboard. */
    data class By(val source: String, val user: String? = null, val client: String? = null) {
        val isAi get() = source == "mcp"

        /** "AI agent (Claude)", "Dashboard (octo)". */
        fun text(): String = when (source) {
            "mcp" -> "AI agent" + (client?.let { " ($it)" } ?: "")
            "phone" -> "This phone"
            "dashboard" -> "Dashboard" + (user?.let { " ($it)" } ?: "")
            else -> source
        }

        companion object {
            /** A request's `by`, checked; null when it has none (an older hub). */
            fun of(o: JsonObject?): By? {
                val source = o?.strOrNull("source")?.takeIf { it.isNotBlank() } ?: return null
                fun field(k: String) = o.strOrNull(k)?.trim()?.take(100)?.takeIf { it.isNotEmpty() }
                return By(source.take(20), field("user"), field("client"))
            }
        }
    }

    data class Entry(
        val id: Long,
        val start: Long,
        val deviceId: String,
        val action: String,
        /** What the action uses (camera, microphone, ...), from its manifest entry. */
        val category: String?,
        val by: By?,
        /** null while it runs. */
        val end: Long? = null,
        val ok: Boolean = true,
        val error: String? = null,
        /** How many times it ran (repeats within a minute are one entry). */
        val count: Int = 1,
    ) {
        val running get() = end == null
        /** "benchlink" when the hub did not say who (an older hub). */
        val byText get() = by?.text() ?: "benchlink"
    }

    /**
     * Who the work in a coroutine is for: DeviceLink adds it around a request; work that outlives the
     * request (a measurement from measure_start) takes it along.
     */
    class Caller(val by: By?) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Caller>
    }

    /** The phone's camera, microphone or position in use now, and for whom ("in use now"). */
    data class Use(val id: Long, val resource: String, val by: By?, val since: Long)

    private val uses = ArrayList<Use>()

    /** Runs [block] while it uses [resource] (camera, microphone, location), for the caller in the coroutine. */
    suspend fun <T> track(resource: String, block: suspend () -> T): T {
        val by = kotlin.coroutines.coroutineContext[Caller]?.by
        val use = synchronized(this) { Use(nextId++, resource, by, clock()).also { uses += it } }
        changed()
        try {
            return block()
        } finally {
            synchronized(this) { uses.remove(use) }
            changed()
        }
    }

    /** What is in use now, oldest first. */
    fun inUse(): List<Use> = synchronized(this) { uses.toList() }

    private val entries = ArrayList<Entry>() // oldest first
    private var nextId = 1L
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Called after every change (from the thread that changed it). */
    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun changed() = listeners.forEach { runCatching { it() } }

    /** A request starts: its entry's id, for [end]. */
    fun begin(deviceId: String, action: String, category: String?, by: By?): Long {
        val id = synchronized(this) {
            val id = nextId++
            entries += Entry(id, clock(), deviceId, action, category, by)
            prune()
            id
        }
        changed()
        return id
    }

    /** The request [id] ended. */
    fun end(id: Long, ok: Boolean, error: String?) {
        synchronized(this) {
            val i = entries.indexOfFirst { it.id == id }
            if (i < 0) return
            val now = clock()
            val done = entries[i].copy(end = now, ok = ok, error = error?.take(300))
            // the same action, by the same caller, again within a minute: one entry with a count
            val prev = entries.subList(0, i).lastOrNull { !it.running && it.deviceId == done.deviceId }
            if (ok && prev != null && prev.ok && prev.action == done.action && prev.by == done.by && done.start - prev.end!! <= MERGE_MS) {
                entries[entries.indexOf(prev)] = prev.copy(end = now, count = prev.count + 1)
                entries.removeAt(i)
            } else {
                entries[i] = done
            }
        }
        changed()
    }

    /** Newest first, only the last 24 hours. */
    fun all(): List<Entry> = synchronized(this) { prune(); entries.reversed() }

    /** The requests running now. */
    fun running(): List<Entry> = synchronized(this) { entries.filter { it.running } }

    fun clear() {
        synchronized(this) { entries.removeAll { !it.running } }
        changed()
    }

    private fun prune() {
        val cutoff = clock() - KEEP_MS
        entries.removeAll { !it.running && (it.end ?: it.start) < cutoff }
        while (entries.size > MAX) {
            val i = entries.indexOfFirst { !it.running }
            if (i < 0) break
            entries.removeAt(i)
        }
    }

    /** The entries as JSON, for the app to keep them over a restart. */
    fun toJson(): String = synchronized(this) {
        JsonArray(entries.map { e ->
            buildJsonObject {
                put("start", e.start); e.end?.let { put("end", it) }
                put("device", e.deviceId); put("action", e.action)
                e.category?.let { put("category", it) }
                e.by?.let { b -> put("by", buildJsonObject { put("source", b.source); b.user?.let { put("user", it) }; b.client?.let { put("client", it) } }) }
                put("ok", e.ok); e.error?.let { put("error", it) }
                if (e.count > 1) put("count", e.count)
            }
        }).toString()
    }

    /** Entries kept by [toJson]; one that was still running ended with the app. Ignores what it cannot read. */
    fun load(json: String) {
        val arr = try { Json.parseToJsonElement(json) as? JsonArray } catch (e: Exception) { null } ?: return
        synchronized(this) {
            for (el in arr) {
                val o = el as? JsonObject ?: continue
                val start = (o["start"] as? JsonPrimitive)?.content?.toLongOrNull() ?: continue
                val device = o.strOrNull("device") ?: continue
                val action = o.strOrNull("action") ?: continue
                val end = (o["end"] as? JsonPrimitive)?.content?.toLongOrNull()
                entries += Entry(
                    nextId++, start, device, action, o.strOrNull("category"), By.of(o["by"] as? JsonObject),
                    end = end ?: start,
                    ok = end != null && (o["ok"] as? JsonPrimitive)?.content == "true",
                    error = if (end == null) "the app stopped while it ran" else o.strOrNull("error"),
                    count = (o["count"] as? JsonPrimitive)?.content?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                )
            }
            entries.sortBy { it.start }
            prune()
        }
        changed()
    }

    companion object {
        const val MAX = 200
        const val KEEP_MS = 24L * 3600 * 1000
        const val MERGE_MS = 60_000L

        /** The one log of this process (the app, the CLI). */
        val shared = ActivityLog()
    }
}
