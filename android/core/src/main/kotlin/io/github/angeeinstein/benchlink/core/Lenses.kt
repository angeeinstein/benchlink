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
                // named after the zoom, as the phone's maker does: a lens that enlarges 2.7 times is the "3x" one
                val half = Math.round(zoom * 2) / 2.0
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

    /** Whether to go on, [ms] after the start; [focusing]: the focus searches; [lens]: the one in use (null: not told). */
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
