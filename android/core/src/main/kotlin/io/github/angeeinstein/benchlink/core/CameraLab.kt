package io.github.angeeinstein.benchlink.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/*
 * For trying out how a phone's cameras behave without a new version of the app for every idea
 * (docs/CAMERA_TEST.md): camera_test runs one camera session as told step by step, camera_tuning changes the
 * limits the app's own pictures work with. Meant for a phone type
 * nobody has tried yet: marked advanced, so they stay out of the way otherwise.
 */

/** The limits a telephoto lens is used with ([PhoneCamera] in the app); what camera_tuning sets is kept for a while only ([TuningFor]). */
data class CameraTuning(
    /** How long the lens may focus by itself. */
    val ownFocusMs: Long = 3500,
    /** How long a focus search that was asked for may take, from asking on; 0: none is asked for. */
    val searchMs: Long = 5000,
    /** Whether such a search starts near ([SearchFrom]); else from where the lens stands. */
    val fromNear: Boolean = true,
    /** A picture with a [Sharpness] under this is out of focus; 0: not checked. */
    val blurBelow: Double = Sharpness.BELOW,
    /** After a focus not found the lens is not asked for itself for so long. */
    val pauseMs: Long = 30_000,
    /** "auto"; "always": the lens itself, also without a focus; "never": by zoom only. */
    val direct: String = "auto",
    /** Whether a distance nearer than the lens says it can focus is tried all the same. */
    val near: Boolean = true,
    /** Settings put on every request to the lens itself, after focus, exposure_ev and white balance (Android's names, as in camera_test). */
    val keys: JsonObject = JsonObject(emptyMap()),
) {
    fun json(): JsonObject = buildJsonObject {
        put("own_focus_ms", ownFocusMs); put("search_ms", searchMs); put("from_near", fromNear); put("blur_below", blurBelow)
        put("pause_ms", pauseMs); put("direct", direct); put("near", near); put("keys", keys)
    }

    /** These limits with [a] changed. */
    fun with(a: JsonObject): CameraTuning {
        var t = this
        for ((k, v) in a) {
            fun number(range: ClosedFloatingPointRange<Double>) = (v as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.takeIf { it in range }
                ?: throw ActionException("$k must be a number from ${Protocol.num(range.start)} to ${Protocol.num(range.endInclusive)}")
            t = when (k) {
                "own_focus_ms" -> t.copy(ownFocusMs = number(0.0..15_000.0).toLong())
                "search_ms" -> t.copy(searchMs = number(0.0..15_000.0).toLong())
                "from_near" -> t.copy(fromNear = (v as? JsonPrimitive)?.booleanOrNull ?: throw ActionException("from_near must be true or false"))
                "blur_below" -> t.copy(blurBelow = number(0.0..1.0))
                "pause_ms" -> t.copy(pauseMs = number(0.0..600_000.0).toLong())
                "direct" -> t.copy(direct = (v as? JsonPrimitive)?.content?.takeIf { it in DIRECT } ?: throw ActionException("direct must be one of ${DIRECT.joinToString(", ")}"))
                "near" -> t.copy(near = (v as? JsonPrimitive)?.booleanOrNull ?: throw ActionException("near must be true or false"))
                "keys" -> t.copy(keys = v as? JsonObject ?: throw ActionException("keys must be an object: Android's name of a setting to its value"))
                else -> throw ActionException("no limit '$k' (there are: ${json().keys.joinToString(", ")})")
            }
        }
        return t
    }

    companion object { val DIRECT = listOf("auto", "always", "never") }
}

/**
 * The limits as they are now: what was [set] is forgotten after [KEEP_MS], so that a test nobody ended does not
 * change pictures for good. [nowMs]: a clock that also counts while the phone sleeps.
 */
class TuningFor(private val nowMs: () -> Long) {
    private class Set(val tuning: CameraTuning, val until: Long)
    @Volatile private var last: Set? = null

    val now: CameraTuning get() = last?.takeIf { nowMs() < it.until }?.tuning ?: CameraTuning()
    /** How long they stay, or null: they are the normal ones. */
    val leftMs: Long? get() = last?.let { it.until - nowMs() }?.takeIf { it > 0 }

    fun set(t: CameraTuning) { last = if (t == CameraTuning()) null else Set(t, nowMs() + KEEP_MS) }

    companion object { const val KEEP_MS = 3 * 3_600_000L }
}

/** Which of Android's camera settings the tests may set. The flash lights only for `light`, where the owner allows it. */
object CameraSettings {
    /** Refuses [name] = [value] where it could switch the flash; [maker]: whether settings Android does not know, whose effect nobody can tell, may be set. */
    fun check(name: String, value: kotlinx.serialization.json.JsonElement, maker: Boolean) {
        val low = name.lowercase()
        if (listOf("flash", "torch", ".led", "strobe").any { it in low }) throw ActionException("$name: the flash is only for light: true")
        // a scene sets the exposure as it likes, some with the flash; the other exposure modes flash by themselves
        if ("scenemode" in low) throw ActionException("$name: not here, a scene may use the flash")
        val only = when (name) { "android.control.mode", "android.control.aeMode" -> listOf("0", "1"); else -> null }
        if (only != null && (value as? JsonPrimitive)?.content !in only) throw ActionException("$name can only be ${only.joinToString(" or ")} here (the others may use the flash)")
        if (!maker && !name.startsWith("android.")) throw ActionException("$name is the maker's own setting: only for a camera whose light may be used, as it could switch it")
    }
}

/**
 * What camera_test is to do: opens the camera (or, with [open], one of its lenses by itself), with one stream of
 * [width] × [height] from each of [lenses] (Android's id of a lens; "": the camera as a whole), and runs [steps].
 */
class CameraPlan(
    val open: String?, val lenses: List<String>, val width: Int, val height: Int, val template: String, val zoom: Double?, val light: Boolean,
    val steps: List<Step>, val log: List<String>, val facts: Boolean, val pictureSide: Int,
) {
    /**
     * From here on the settings [set] (and [setLens] for the lenses themselves) are on every request, those in [clear]
     * no longer; [once] on a single one. Then it waits [forMs], or until [until] holds; then a [picture] of every
     * stream, and [all] the camera reports.
     */
    class Step(val set: JsonObject, val setLens: JsonObject, val clear: List<String>, val once: JsonObject, val forMs: Long, val until: Until?, val picture: Boolean, val all: Boolean)

    /** The report's [key] has one of [values]; [lens]: the first lens's own report. */
    class Until(val key: String, val values: List<String>, val lens: Boolean)

    /** All settings it wants, with their values. */
    val settings get() = steps.flatMap { it.set.entries + it.setLens.entries + it.once.entries }.map { it.key to it.value }
    /** How long it may take: its steps, a picture that does not come, the camera's start and end. */
    val limitMs get() = steps.sumOf { it.forMs + if (it.picture) 3000L * lenses.size else 0L } + 25_000

    val usesLensSettings get() = steps.any { it.setLens.isNotEmpty() }

    companion object {
        const val MAX_STEPS = 30
        const val MAX_MS = 120_000L
        const val MAX_PICTURES = 10
        const val MAX_LENSES = 3
        val TEMPLATES = listOf("preview", "record", "still")

        private fun bad(text: String): Nothing = throw ActionException(text)
        private fun JsonObject.only(what: String, vararg names: String) = keys.firstOrNull { it !in names }?.let { bad("$what: no '$it' (there are: ${names.joinToString(", ")})") }
        private fun JsonObject.obj(k: String): JsonObject = when (val v = this[k]) { null, JsonNull -> JsonObject(emptyMap()); is JsonObject -> v; else -> bad("$k must be an object") }
        private fun JsonObject.texts(k: String): List<String> = when (val v = this[k]) {
            null, JsonNull -> emptyList()
            is JsonArray -> v.map { (it as? JsonPrimitive)?.content ?: bad("$k must be a list of texts") }
            is JsonPrimitive -> listOf(v.content)
            else -> bad("$k must be a list of texts")
        }
        private fun JsonObject.yes(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull == true

        /** [a] as the action gets it; [ownLens]: the lens of the camera asked for, meant by "own" and where none is named. */
        fun parse(a: JsonObject, ownLens: String?): CameraPlan {
            a.only("camera_test", "camera", "open", "lenses", "width", "height", "template", "zoom", "light", "steps", "log", "facts", "picture_side")
            val lenses = a.texts("lenses").ifEmpty { listOf("own") }.map { if (it == "own") ownLens.takeIf { a.strOrNull("open") == null }.orEmpty() else if (it == "none") "" else it }.distinct()
            if (lenses.size > MAX_LENSES) bad("at most $MAX_LENSES lenses at a time")
            val template = a.strOrNull("template") ?: "preview"
            if (template !in TEMPLATES) bad("template must be one of ${TEMPLATES.joinToString(", ")}")
            val list = a["steps"] as? JsonArray ?: if (a.yes("facts")) JsonArray(emptyList()) else bad("steps must be a list")
            if (list.size > MAX_STEPS) bad("at most $MAX_STEPS steps")
            val steps = list.mapIndexed { i, e ->
                val s = e as? JsonObject ?: bad("step ${i + 1} must be an object")
                s.only("step ${i + 1}", "set", "set_lens", "clear", "once", "for_ms", "until", "picture", "all")
                val u = s["until"]?.takeIf { it !is JsonNull }?.let { it as? JsonObject ?: bad("until must be an object") }
                u?.only("until", "key", "in", "lens")
                Step(
                    s.obj("set"), s.obj("set_lens"), s.texts("clear"), s.obj("once"),
                    (s.num("for_ms") ?: 500.0).toLong().also { if (it !in 0..60_000) bad("for_ms must be 0 to 60000") },
                    u?.let { Until(it.strOrNull("key") ?: bad("until needs a key"), it.texts("in").ifEmpty { bad("until needs the values to wait for (in)") }, it.yes("lens")) },
                    s.yes("picture"), s.yes("all"),
                )
            }
            if (steps.sumOf { it.forMs } > MAX_MS) bad("the steps take more than ${MAX_MS / 1000} s")
            if (steps.count { it.picture } * lenses.size > MAX_PICTURES) bad("at most $MAX_PICTURES pictures (every stream gives one)")
            return CameraPlan(
                a.strOrNull("open"), lenses, (a.num("width") ?: 1280.0).toInt().coerceIn(160, 4096), (a.num("height") ?: 960.0).toInt().coerceIn(120, 4096),
                template, a.num("zoom"), a.yes("light"), steps, a.texts("log"), a.yes("facts"), (a.num("picture_side") ?: 480.0).toInt().coerceIn(64, 2048),
            )
        }
    }
}

/** What [CameraSource.lab] gives: its pictures (upright JPEGs, in the order [report] lists them) and what the camera reported. */
class LabResult(val pictures: List<ByteArray>, val report: JsonObject)
