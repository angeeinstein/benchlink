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
 * another, which has to focus anew. Not before [leastMs], and no longer than [EXTRA_MS] after that.
 */
class Settling(private val leastMs: Long) {
    private var lens: String? = null
    private var restSince: Long? = null

    /** Whether to go on, [ms] after the start; [focusing]: the focus searches, or there is no frame yet; [lens]: the one in use (null: not told). */
    fun done(ms: Long, focusing: Boolean, lens: String?): Boolean {
        if (focusing) restSince = null
        else if (restSince == null || lens != this.lens) restSince = ms
        this.lens = lens
        if (ms < leastMs) return false
        return ms >= leastMs + EXTRA_MS || restSince?.let { ms - it >= HOLD_MS } == true
    }

    companion object {
        const val HOLD_MS = 300L
        const val EXTRA_MS = 2000L
    }
}

/**
 * The zoom at which a phone really changes to a telephoto lens. Phones do so on their own terms, often only
 * somewhat above the ratio the lenses' sizes give (a Galaxy S24 Ultra still enlarges the main lens's picture at
 * 2.8, though its next lens enlarges 2.7 times). So while the camera runs the zoom is raised in small steps
 * until the lens is in use; that zoom is kept from then on. Where no step brings the lens (the thing is too
 * near or too dark for it) it stays with the first, and is not tried again for [PAUSE_MS].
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
        if (reached.containsKey(name) || missed[name]?.let { nowMs - it < PAUSE_MS } == true) return
        try {
            val steps = STEPS.map { Math.ceil(base * it * 10 - 1e-6) / 10 }.filter { it <= maxOf(most, base) }.distinct()
            for (z in steps) {
                if (z != base) { trying[name] = z; again() }
                when (used(if (z == base || z == steps.last()) LONG_MS else STEP_MS)) {
                    true -> { reached[name] = z; return }
                    null -> break
                    false -> {}
                }
            }
            missed[name] = nowMs
        } finally {
            if (trying.remove(name) != null && !reached.containsKey(name)) again()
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
