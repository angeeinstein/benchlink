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
                val half = Math.round(r * 2) / 2.0
                Telephoto(l, zoom, (if (half % 1.0 == 0.0) half.toInt().toString() else half.toString()) + "x")
            }
            .sortedBy { it.zoom }
            .distinctBy { it.label }
    }
}
