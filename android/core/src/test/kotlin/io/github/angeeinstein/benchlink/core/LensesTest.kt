package io.github.angeeinstein.benchlink.core

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which lenses behind a phone's camera are telephoto lenses, and the zoom that reaches them. */
class LensesTest {
    @Test
    fun `a focus search starts where the lens can just focus, then nearer`() {
        assertEquals(listOf(1.25, 5.0), SearchFrom.of(1.25))
        assertEquals(listOf(4.0, 10.0), SearchFrom.of(4.0))
        assertEquals(listOf(12.0), SearchFrom.of(12.0))
        for (none in listOf(null, 0.0, -1.0, Double.NaN)) assertEquals(emptyList(), SearchFrom.of(none))
    }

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
        // longer for a lens that is slow to focus
        assertEquals(listOf(false, true), listOf(3950L, 4000L).map { Settling(500, 3500).done(it, true, null) })
    }

    /** A phone that changes to its lens from the zoom [from] on; what it was asked for. */
    private class Phone(var from: Double?, val tells: Boolean = true) {
        val search = LensSearch()
        val asked = mutableListOf<Double>()
        /** The one zoom that brings the lens for once, whatever [from] says. */
        var only: Double? = null
        /** How long the lens was waited for, each time. */
        val waited = mutableListOf<Long>()
        fun take(nowMs: Long = 0, base: Double = 2.8, most: Double = 10.0): Double {
            asked.clear()
            waited.clear()
            asked += search.zoom("back_3x", base)
            kotlinx.coroutines.runBlocking {
                search.search("back_3x", base, most, nowMs, { asked += search.zoom("back_3x", base) }) { ms -> waited += ms; if (!tells) null else only?.let { asked.last() == it } ?: (from?.let { asked.last() >= it } == true) }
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

    /** A camera that has just started uses its main lens first: a picture taken at once would come from that one. */
    @Test fun theLensIsWaitedForAlsoWhenItsZoomIsKnown() {
        val p = Phone(3.0)
        p.take()
        p.take(5)
        assertEquals(listOf(1000L), p.waited)
        // the phone wants more zoom than last time (another distance, less light)
        p.from = 3.3
        assertEquals(3.4, p.take(20))
        assertEquals(listOf(3.1, 2.8, 3.4), p.asked)
    }

    @Test fun aKnownZoomIsKeptWhereTheLensIsNotUsedForOnce() {
        val p = Phone(3.0)
        p.take()
        p.from = null
        assertEquals(3.1, p.take(10))
        assertEquals(listOf(3.1, 2.8, 3.4, 3.8, 3.1), p.asked)
        // for a while only waited for, not searched
        p.take(5_000)
        assertEquals(listOf(3.1) to listOf(1000L), p.asked.toList() to p.waited.toList())
        p.from = 3.0
        assertEquals(3.1, p.take(6_000))
        // in use again: the next miss is searched for at once
        p.from = 3.3
        assertEquals(3.4, p.take(7_000))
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

    @Test fun aHigherZoomIsGivenUpAgainWhereALowerOneWillDo() {
        val p = Phone(3.3)
        assertEquals(3.4, p.take())
        p.from = 3.0
        assertEquals(3.4, p.take(20))
        // missed once at 3.4: looked for from the lowest on
        p.only = 3.1
        assertEquals(3.1, p.take(40))
        assertEquals(listOf(3.4, 2.8, 3.1), p.asked)
    }

    /** Takes pictures as the app does: by the lens itself ([broken]: how that fails), else by zoom. */
    private class App(var broken: Exception? = null, val lens: DirectLens = DirectLens()) {
        var tried = 0
        var note = ""
        fun take(nowMs: Long, name: String = "back_5x:picture", focusGiven: Boolean = false, why: (Exception) -> DirectLens.Why? = { if (it is java.io.IOException) DirectLens.Why.valueOf(it.message!!) else null }): String {
            tried = 0
            return kotlinx.coroutines.runBlocking { lens.first(name, { nowMs }, focusGiven, { tried++; broken?.let { throw it }; "direct" }, why) { _, n -> note = n; "zoom" } }
        }
    }

    @Test fun aLensThePhoneRefusesIsReachedByZoomAndNotAskedForAWhile() {
        assertEquals("direct", App().take(0))
        val a = App(java.io.IOException("REFUSED"))
        assertEquals("zoom" to 1, a.take(0) to a.tried)
        assertEquals("zoom" to 0, a.take(DirectLens.LONG_MS - 1) to a.tried)
        // its video is another matter
        a.broken = null
        assertEquals("direct", a.take(1, "back_5x:video"))
        assertEquals("direct", a.take(DirectLens.LONG_MS))
    }

    @Test fun aLensWithoutFocusIsSoonTriedAgain() {
        val a = App(java.io.IOException("UNFOCUSED"))
        for (t in listOf(0L, DirectLens.SHORT_MS, 2 * DirectLens.SHORT_MS)) assertEquals("zoom" to 1, a.take(t) to a.tried)
        assertEquals("zoom" to 0, a.take(3 * DirectLens.SHORT_MS - 1) to a.tried)
    }

    @Test fun aPauseCanBeEndedAndShortened() {
        val a = App(java.io.IOException("UNFOCUSED"))
        a.take(0)
        assertEquals("zoom" to 0, a.take(1) to a.tried)
        a.lens.forget("back_5x:picture")
        assertEquals("zoom" to 1, a.take(2) to a.tried)
        a.lens.forgetAll()
        assertEquals("zoom" to 1, a.take(3) to a.tried)
        val b = App(java.io.IOException("UNFOCUSED"), DirectLens { 100 })
        b.take(0)
        assertEquals(listOf(0, 1), listOf(99L, 100L).map { b.take(it); b.tried })
    }

    @Test fun aFocusNotFoundDoesNotMatterAtASetDistance() {
        val a = App(java.io.IOException("UNFOCUSED"))
        assertEquals("zoom", a.take(0))
        a.broken = null
        assertEquals("zoom" to 0, a.take(1) to a.tried)
        assertEquals("direct", a.take(2, focusGiven = true))
        // which says nothing about the lens's own focus
        assertEquals("zoom" to 0, a.take(3) to a.tried)
        // a lens the phone refuses is of no use at any distance
        a.broken = java.io.IOException("REFUSED")
        assertEquals("zoom" to 1, a.take(DirectLens.SHORT_MS) to a.tried)
        assertEquals("zoom" to 0, a.take(DirectLens.SHORT_MS + 1, focusGiven = true) to a.tried)
    }

    @Test fun whyALensWasNotAskedDirectlyIsTold() {
        val a = App(java.io.IOException("the lens found no focus (still searching)"))
        val why = { _: Exception -> DirectLens.Why.UNFOCUSED }
        a.take(0, why = why)
        assertEquals("the lens found no focus (still searching)", a.note)
        a.take(12_400, why = why)
        assertEquals("not asked directly now: 12 s ago the lens found no focus (still searching)", a.note)
    }

    @Test fun aCameraThatFailsTwiceBecauseOfTheLensIsSparedIt() {
        val a = App(java.io.IOException("CAMERA"))
        val again = DirectLens.SHORT_MS
        assertEquals("zoom", a.take(0))
        // it had been another app: forgotten
        a.broken = null
        assertEquals("direct", a.take(again))
        a.broken = java.io.IOException("CAMERA")
        assertEquals("zoom", a.take(again))
        assertEquals("zoom" to 1, a.take(2 * again) to a.tried)
        assertEquals("zoom" to 0, a.take(3 * again) to a.tried)
    }

    @Test fun aFailureThatIsNotTheLenssStandsAndLeavesNoTrace() {
        val a = App(IllegalStateException("its frames were in use already"))
        assertEquals("its frames were in use already", kotlin.test.assertFailsWith<IllegalStateException> { a.take(0) }.message)
        a.broken = kotlinx.coroutines.CancellationException("stopped")
        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { a.take(0, why = { DirectLens.Why.REFUSED }) }
        a.broken = null
        assertEquals("direct", a.take(0))
    }
}
