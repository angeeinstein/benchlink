package io.github.angeeinstein.benchlink.core

/** A lens behind a phone's camera, as Android describes it: its focal length and its sensor's size (mm). */
data class Lens(val id: String, val focalMm: Double, val sensorW: Double, val sensorH: Double) {
    /** Focal length by sensor size: how much this lens enlarges, comparable between lenses. */
    val reach get() = focalMm / Math.hypot(sensorW, sensorH)
}

/**
 * A telephoto lens [lens] that is reached by zooming the camera it belongs to: [zoom] is the ratio to ask
 * Android for, [label] what people call it ("3x").
 */
data class Telephoto(val lens: Lens, val zoom: Double, val label: String) {
    companion object {
        /** A lens that enlarges less than this is no telephoto lens but the main one (or a wide one). */
        private const val LEAST = 1.3

        /**
         * The telephoto lenses among [lenses] behind a camera whose [main] lens is used without zoom, weakest
         * first; without those that are cameras of their own ([listed]) or out of reach of its zoom ([maxZoom]).
         * The phone changes to a lens once the zoom reaches it, so the ratio is rounded up, never down.
         */
        fun of(main: Lens, lenses: List<Lens>, listed: Set<String>, maxZoom: Double): List<Telephoto> = lenses
            .filter { it.id !in listed && it.focalMm > 0 && it.reach.isFinite() && main.reach.isFinite() && main.reach > 0 }
            .mapNotNull { l ->
                val r = l.reach / main.reach
                val zoom = Math.ceil(r * 10 - 1e-6) / 10
                if (r < LEAST || zoom > maxZoom) return@mapNotNull null
                // as phone makers name them: a half only where the lens is close to one (2.7 times is the "3x" one)
                val half = (Math.floor(r) + 0.5).takeIf { Math.abs(r - it) <= 0.15 } ?: Math.round(r).toDouble().coerceAtLeast(1.5)
                Telephoto(l, zoom, (if (half % 1.0 == 0.0) half.toInt().toString() else half.toString()) + "x")
            }
            .sortedBy { it.zoom }
            .distinctBy { it.label }
    }
}

/**
 * When a camera that has just started has come to rest: its focus no longer searches and the phone has
 * stayed with one lens for [HOLD_MS]. A phone with several lenses first starts one and may then change to
 * another, which has to focus anew. Not before [leastMs], and no longer than [extraMs] after that.
 */
class Settling(private val leastMs: Long, private val extraMs: Long = EXTRA_MS) {
    private var lens: String? = null
    private var restSince: Long? = null

    /** Whether to go on, [ms] after the start; [focusing]: the focus searches, or there is no frame yet; [lens]: the one in use (null: not told). */
    fun done(ms: Long, focusing: Boolean, lens: String?): Boolean {
        if (focusing) restSince = null
        else if (restSince == null || lens != this.lens) restSince = ms
        this.lens = lens
        if (ms < leastMs) return false
        return ms >= leastMs + extraMs || restSince?.let { ms - it >= HOLD_MS } == true
    }

    companion object {
        const val HOLD_MS = 300L
        const val EXTRA_MS = 2000L
    }
}

/**
 * Asks the phone for a telephoto lens itself first (Android 9 lets an app name the lens a picture is to come
 * from), and where that does not work reaches it another way, by zoom ([LensSearch]), where the phone decides.
 * Not every phone gives apps its lenses, so one that did not work is not asked again for a while.
 */
class DirectLens(private val shortMs: () -> Long = { SHORT_MS }) {
    /** Why a lens did not work. */
    enum class Why {
        /** The phone refused it, or it delivered nothing. */
        REFUSED,
        /** It found no focus: the thing is too near or too dark for it, or shows nothing to focus on. */
        UNFOCUSED,
        /** The camera as a whole failed: perhaps another app took it, perhaps asking for the lens made it fail. */
        CAMERA,
    }

    private class Pause(val since: Long, val until: Long, val why: Why, val reason: String)

    private val pauses = java.util.concurrent.ConcurrentHashMap<String, Pause>()
    private val failedBefore = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * What [own] gives, the lens [name] asked for itself; where that fails and [why] names a reason, or the lens did
     * not work a short while ago, what [otherwise] gives. It gets the failure (null: not asked now) and what to say
     * about it. [why] null: the failure stands. [focusGiven]: at a set distance, so that a focus not found before
     * does not matter.
     */
    suspend fun <T> first(name: String, nowMs: () -> Long, focusGiven: Boolean, own: suspend () -> T, why: (Exception) -> Why?, otherwise: suspend (Exception?, String) -> T): T {
        val now = nowMs()
        pauses[name]?.takeIf { now < it.until && !(focusGiven && it.why == Why.UNFOCUSED) }?.let {
            return otherwise(null, "not asked directly now: ${(now - it.since) / 1000} s ago ${it.reason}")
        }
        val failure = try {
            return own().also { failedBefore.remove(name) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        val reason = why(failure) ?: throw failure
        // a camera that fails a second time does so because of the lens
        val long = reason == Why.REFUSED || reason == Why.CAMERA && failedBefore.put(name, true) != null
        val text = failure.message ?: failure.toString()
        val since = nowMs()
        pauses[name] = Pause(since, since + if (long) LONG_MS else shortMs(), reason, text)
        return otherwise(failure, text)
    }

    /** The lens [name] is asked itself again the next time. */
    fun forget(name: String) { pauses.remove(name) }
    fun forgetAll() { pauses.clear(); failedBefore.clear() }

    companion object {
        const val LONG_MS = 600_000L
        const val SHORT_MS = 30_000L
    }
}

/**
 * From where a telephoto lens is told to search its focus. From far away it can miss a near thing altogether and then
 * even report that it is in focus (a Galaxy S24 Ultra's 5x lens does, at 40 cm); from near it finds near and far things.
 */
object SearchFrom {
    /** Nearer than this (dioptres: 10 cm) no telephoto lens focuses. */
    private const val MOST = 10.0

    /**
     * The distances (dioptres) to start from, in this order: the [nearest] the lens says it can focus, then much
     * nearer, as some can, though from there a search takes longer. None: a fixed focus, or [nearest] is not told.
     */
    fun of(nearest: Double?): List<Double> {
        if (nearest == null || !nearest.isFinite() || nearest <= 0) return emptyList()
        return listOf(nearest, maxOf(nearest, minOf(4 * nearest, MOST))).distinct()
    }
}

/**
 * The zoom at which a phone really changes to a telephoto lens. Phones do so on their own terms, often only
 * somewhat above the ratio the lenses' sizes give (a Galaxy S24 Ultra still enlarges the main lens's picture at
 * 2.8, though its next lens enlarges 2.7 times). So while the camera runs the zoom is raised in small steps
 * until the lens is in use; that zoom is tried first the next time. A camera that has just started uses its
 * main lens first, so the lens is waited for each time, also at a zoom that is known. Where no step brings the
 * lens (the thing is too near or too dark for it) the zoom stays as it was, and is not raised again for [PAUSE_MS].
 */
class LensSearch {
    private val reached = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val trying = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val missed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The zoom to ask for now for the lens [name], [base] being the one its size gives. */
    fun zoom(name: String, base: Double): Double = trying[name] ?: reached[name] ?: base

    /**
     * Raises the zoom of [name] until its lens is in use, at most to [most]. [again]: ask the camera anew, with
     * [zoom]; [used]: whether the lens is in use within so many ms (null: the phone does not tell its lenses).
     */
    suspend fun search(name: String, base: Double, most: Double, nowMs: Long, again: () -> Unit, used: suspend (Long) -> Boolean?) {
        val first = zoom(name, base)
        val pause = missed[name]?.let { nowMs - it < PAUSE_MS } == true
        // nothing known to wait for
        if (pause && !reached.containsKey(name)) return
        // from the lowest on, also where a higher one was used last: the picture shows no less than it has to
        val others = if (pause) emptyList() else STEPS.map { Math.ceil(base * it * 10 - 1e-6) / 10 }.filter { it != first && it <= most }.distinct()
        try {
            for (z in listOf(first) + others) {
                if (z != first) { trying[name] = z; again() }
                when (used(if (z == first || z == others.last()) LONG_MS else STEP_MS)) {
                    true -> { reached[name] = z; missed.remove(name); return }
                    null -> break
                    false -> {}
                }
            }
            if (!pause) missed[name] = nowMs
        } finally {
            trying.remove(name)?.let { last -> if (zoom(name, base) != last) again() }
        }
    }

    companion object {
        private val STEPS = listOf(1.0, 1.08, 1.2, 1.35)
        /** For the first frames of all, and for a change that comes late. */
        private const val LONG_MS = 1000L
        private const val STEP_MS = 700L
        const val PAUSE_MS = 10_000L
    }
}
