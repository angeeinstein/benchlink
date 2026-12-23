package io.github.angeeinstein.benchlink.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DimLightTest {
    /** The 5x lens of a Galaxy S24 Ultra: 18.6 mm; its picture 640 wide moves 640 × 18.6 / 6 mm pixels per radian, about. */
    private val tele = CameraManual(0.08..117.4, 12..3200)
    private val px = 2000.0

    @Test
    fun `a dark picture of a phone that is still is exposed longer, up to what the lens can do`() {
        val still = DimLight.stillMs(0.0005, px, 640)
        assertEquals(DimLight.LONGEST_MS, still)
        val h = assertNotNull(DimLight.plan(38.0, 39.965, 2141.0, tele, still))
        assertEquals(117.4, h.ms, 0.01)
        assertEquals(3200, h.iso)
        assertEquals(2.1, h.offEv!!, 0.1)
    }

    @Test
    fun `only as long as needed, and first the time`() {
        val h = assertNotNull(DimLight.plan(90.0, 40.0, 1000.0, tele, 250.0))
        assertEquals(40 * Math.pow(130 / 90.0, 1.5), h.ms, 0.1)
        assertEquals(1000, h.iso)
    }

    @Test
    fun `a phone in the hand is not exposed longer, only more sensitive`() {
        // 1° a second
        val still = DimLight.stillMs(Math.toRadians(1.0), px, 640)
        assertEquals(43.0, still, 1.0)
        val h = assertNotNull(DimLight.plan(38.0, 40.0, 2141.0, tele, still))
        assertTrue(h.ms < 44, "${h.ms} ms")
        assertEquals(3200, h.iso)
        // and where the camera has nothing more to give, it stays automatic
        assertNull(DimLight.plan(38.0, 40.0, 3200.0, tele, DimLight.stillMs(0.1, px, 640)))
    }

    @Test
    fun `never shorter than automatic`() {
        val h = DimLight.plan(38.0, 40.0, 1000.0, tele, 5.0)
        assertEquals(40.0, assertNotNull(h).ms)
    }

    @Test
    fun `without a gyroscope only a little longer, and never very long by itself`() {
        val old = CameraManual(0.1..30000.0, 100..1600)
        assertEquals(DimLight.UNKNOWN_MS, assertNotNull(DimLight.plan(20.0, 33.0, 1600.0, old, DimLight.stillMs(null, px, 640))).ms)
        assertEquals(DimLight.LONGEST_MS, assertNotNull(DimLight.plan(20.0, 33.0, 1600.0, old, DimLight.stillMs(0.0, px, 640))).ms)
    }

    @Test
    fun `a picture with something bright in it stays as it is, also a mostly dark one`() {
        val a = FloatArray(1000) { if (it < 5) 250f else 5f }
        val b = DimLight.brightest(Sharpness.Small(100, 10, a))
        assertEquals(250.0, b)
        assertNull(DimLight.plan(b, 40.0, 2141.0, tele, 250.0))
        // hardly too dark: not worth another exposure
        assertNull(DimLight.plan(115.0, 40.0, 1000.0, tele, 250.0))
        // a single bright pixel is noise
        assertEquals(5.0, DimLight.brightest(Sharpness.Small(100, 10, FloatArray(1000) { if (it == 7) 255f else 5f })))
        assertNull(DimLight.plan(30.0, 40.0, 1000.0, CameraManual(), 250.0))
        assertNull(DimLight.plan(30.0, null, null, tele, 250.0))
    }
}
