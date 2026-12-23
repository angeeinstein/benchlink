package io.github.angeeinstein.benchlink.core

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which lenses behind a phone's camera are telephoto lenses, and the zoom that reaches them. */
class LensesTest {
    private val main = Lens("0", 6.3, 9.8, 7.3)
    private val wide = Lens("2", 2.2, 5.6, 4.2)
    private val same = Lens("5", 6.3, 9.8, 7.3)
    private val three = Lens("6", 7.9, 4.0, 3.0)
    private val five = Lens("7", 18.6, 5.7, 4.3)

    @Test fun telephotoLensesAreFoundAndTheZoomNeverFallsShortOfThem() {
        val t = Telephoto.of(main, listOf(five, wide, same, three), setOf("0", "1", "2"), 10.0)
        assertEquals(listOf("6" to "3x", "7" to "5x"), t.map { it.lens.id to it.label })
        for (x in t) assertEquals(true, x.zoom >= x.lens.reach / main.reach && x.zoom < x.lens.reach / main.reach + 0.11, "$x")
    }

    @Test fun lensesThatAreCamerasOfTheirOwnOrOutOfReachAreLeftOut() {
        assertEquals(listOf("7"), Telephoto.of(main, listOf(three, five), setOf("0", "6"), 10.0).map { it.lens.id })
        assertEquals(listOf("6"), Telephoto.of(main, listOf(three, five), setOf("0"), 4.0).map { it.lens.id })
        assertEquals(emptyList(), Telephoto.of(main, listOf(wide, same), emptySet(), 10.0))
    }

    @Test fun aLensWithoutItsSizesIsLeftOut() {
        assertEquals(emptyList(), Telephoto.of(main, listOf(Lens("6", 7.9, 0.0, 0.0), Lens("7", 0.0, 4.0, 3.0)), emptySet(), 10.0))
        assertEquals(emptyList(), Telephoto.of(Lens("0", 6.3, 0.0, 0.0), listOf(three), emptySet(), 10.0))
    }

    @Test fun halfStepsKeepTheirName() {
        assertEquals("2.5x", Telephoto.of(Lens("0", 5.0, 4.0, 3.0), listOf(Lens("1", 12.5, 4.0, 3.0)), emptySet(), 8.0).single().label)
    }

    @Test fun aLensIsNamedAsItsMakerDoes() {
        // enlarges 2.72 times: its maker calls it 3x
        val t = Telephoto.of(Lens("0", 6.3, 9.792, 7.344), listOf(Lens("6", 7.9, 4.51, 3.39)), emptySet(), 10.0).single()
        assertEquals(2.8 to "3x", t.zoom to t.label)
        fun label(ratio: Double) = Telephoto.of(Lens("0", 5.0, 4.0, 3.0), listOf(Lens("1", 5.0 * ratio, 4.0, 3.0)), emptySet(), 20.0).single().label
        assertEquals(listOf("1.5x", "2x", "2.5x", "3x", "3x", "5x", "5x", "10x"), listOf(1.32, 2.21, 2.6, 2.95, 3.21, 4.8, 5.21, 10.21).map(::label))
    }

    @Test fun aRestingCameraGoesOnAtOnce() {
        val s = Settling(700)
        assertEquals(listOf(false, false, true), listOf(0L, 400L, 700L).map { s.done(it, false, null) })
    }

    @Test fun aSearchingFocusAndAChangeOfLensAreWaitedFor() {
        val s = Settling(700)
        assertEquals(false, s.done(0, false, "6"))
        assertEquals(false, s.done(700, true, "6"))
        assertEquals(false, s.done(900, false, "6"))
        // another lens: starts anew
        assertEquals(false, s.done(1150, false, "0"))
        assertEquals(false, s.done(1400, false, "0"))
        assertEquals(true, s.done(1450, false, "0"))
    }

    @Test fun aFocusThatNeverRestsIsNotWaitedForForever() {
        val s = Settling(700)
        assertEquals(false, s.done(2650, true, null))
        assertEquals(true, s.done(2700, true, null))
    }

    /** A phone that changes to its lens from the zoom [from] on; what it was asked for. */
    private class Phone(val from: Double?, val tells: Boolean = true) {
        val search = LensSearch()
        val asked = mutableListOf<Double>()
        fun take(nowMs: Long = 0, base: Double = 2.8, most: Double = 10.0): Double {
            asked.clear()
            asked += search.zoom("back_3x", base)
            kotlinx.coroutines.runBlocking {
                search.search("back_3x", base, most, nowMs, { asked += search.zoom("back_3x", base) }) { if (!tells) null else from != null && asked.last() >= from }
            }
            return search.zoom("back_3x", base)
        }
    }

    @Test fun theZoomIsRaisedUntilThePhoneChangesItsLensAndThenKept() {
        val p = Phone(3.0)
        assertEquals(3.1, p.take())
        assertEquals(listOf(2.8, 3.1), p.asked)
        assertEquals(3.1, p.take(5))
        assertEquals(listOf(3.1), p.asked)
        assertEquals(2.8, Phone(2.5).take())
    }

    @Test fun aLensThatIsNotUsedLeavesTheZoomAndIsTriedAgainLater() {
        val p = Phone(null)
        assertEquals(2.8, p.take())
        assertEquals(listOf(2.8, 3.1, 3.4, 3.8, 2.8), p.asked)
        p.take(5_000)
        assertEquals(listOf(2.8), p.asked)
        p.take(10_000)
        assertEquals(5, p.asked.size)
        // no further than the camera's zoom goes
        val q = Phone(null)
        q.take(most = 3.0)
        assertEquals(listOf(2.8), q.asked)
    }

    @Test fun aPhoneThatDoesNotTellItsLensKeepsTheZoom() {
        val p = Phone(null, tells = false)
        assertEquals(2.8, p.take())
        assertEquals(listOf(2.8), p.asked)
    }
}
