package io.github.angeeinstein.benchlink.core

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LongExposureTest {
    private val phone = CameraManual(0.08..117.4, 12..3200)
    private val curve = ToneCurve.points(64)
    private val light = ToneCurve.light(curve)

    /** A grey frame of [w] x [h] with [at] pixels of another value. */
    private fun LongLight.grey(v: Int, ms: Double = 1000.0, at: Map<Int, Int> = emptyMap()) {
        val y = ByteArray(w * h) { (at[it] ?: v).toByte() }
        val c = Plane(ByteBuffer.wrap(ByteArray(w * h / 2) { 128.toByte() }), w, 2)
        add(Plane(ByteBuffer.wrap(y), w, 1), c, c, ms)
    }
    private fun red(p: Int) = p shr 16 and 0xff

    @Test fun `the curve is undone exactly`() {
        assertEquals(128, curve.size)
        assertEquals(listOf(0f, 0f, 1f, 1f), curve.take(2) + curve.takeLast(2))
        assertEquals(0, light[0]); assertEquals(65535, light[255])
        for (i in 1..255) assertTrue(light[i] > light[i - 1], "value $i")
        // light through the camera's curve (straight between its points) and back
        for (x in listOf(0.0005, 0.01, 0.2, 0.7)) {
            val i = (1 until 64).first { curve[2 * it] >= x }
            val v = curve[2 * i - 1] + (x - curve[2 * i - 2]) / (curve[2 * i] - curve[2 * i - 2]) * (curve[2 * i + 1] - curve[2 * i - 1])
            val step = light[minOf(255, Math.round(v * 255).toInt() + 1)] - light[Math.round(v * 255).toInt()]
            assertTrue(abs(light[Math.round(v * 255).toInt()] - x * 65535) <= step, "light $x")
        }
    }

    @Test fun `the light adds up`() {
        val l = LongLight(64, 64, Combine.SUM, light)
        // hardly brighter than the dark around it in a single frame
        val spot = 40 * 64 + 20
        repeat(100) { l.grey(8, at = mapOf(spot to 12)) }
        assertEquals(100, l.frames); assertEquals(100_000.0, l.lightMs)
        val p = l.picture(100.0)
        assertEquals(255 * Math.pow(light[8] * 100 / 65535.0, 1 / 2.2), red(p[0]).toDouble(), 1.0)
        assertTrue(red(p[spot]) - red(p[0]) > 4 * 4, "${red(p[spot])} on ${red(p[0])}")
        // as one exposure of all that time, as far as the background stays dark enough
        assertEquals(minOf(100.0, 0.15 * 65535 / light[8]), l.gain(), 0.5)
    }

    @Test fun `a bright scene is not washed out, whatever was added`() {
        val l = LongLight(64, 64, Combine.SUM, light)
        repeat(50) { l.grey(110) }
        assertEquals(1.0, l.gain())
        assertEquals(110, red(l.picture()[5]), "as a single frame")
        // smaller, where the memory is short
        val spot = LongLight(8, 6, Combine.SUM, light)
        spot.grey(50, at = mapOf(2 * 8 + 4 to 200))
        val small = spot.picture(1.0, 2)
        assertEquals(4 * 3, small.size); assertEquals(listOf(200, 50), listOf(red(small[4 + 2]), red(small[4 + 1])))
    }

    @Test fun `the brightest value stays`() {
        val l = LongLight(64, 64, Combine.BRIGHTEST, light)
        for (i in 0 until 30) l.grey(20, at = mapOf(64 * 30 + i to 200))
        val p = l.picture(1.0)
        for (i in 0 until 30) assertEquals(200, red(p[64 * 30 + i]), "the whole trail")
        assertEquals(20, red(p[64 * 30 + 40]))
        assertTrue(l.gain() in 1.0..4.0)
    }

    @Test fun `colours come through`() {
        val l = LongLight(4, 4, Combine.SUM, light)
        // pure red: Y 76, U 85, V 255
        val uv = ByteBuffer.wrap(ByteArray(8) { if (it % 2 == 0) 85 else 255.toByte() })
        val v = uv.duplicate().apply { position(1) }.slice()
        l.add(Plane(ByteBuffer.wrap(ByteArray(16) { 76 }), 4, 1), Plane(uv, 4, 2), Plane(v, 4, 2), 10.0)
        val p = l.picture(1.0)[10]
        assertTrue(p shr 16 and 0xff > 250 && p shr 8 and 0xff < 5 && p and 0xff < 5, Integer.toHexString(p))
    }

    @Test fun `the sums never run over`() {
        val l = LongLight(2, 2, Combine.SUM, light)
        repeat(LongLight.MOST * 3 + 10) { l.grey(255) }
        assertEquals(255, red(l.picture(1.0)[0]))
        val dim = LongLight(2, 2, Combine.SUM, light)
        repeat(LongLight.MOST * 3 + 10) { dim.grey(100) }
        assertEquals(100.0, red(dim.picture(1.0)[0]).toDouble(), 1.0)
    }

    @Test fun `how each frame is exposed`() {
        // a dark room: 40 ms at ISO 2141 and still very dark
        val dark = LongPlan.frame(600_000.0, 40.0, 2141.0, 38.0, phone, LongPlan.LONGEST_MS)
        assertTrue(dark.ms in 500.0..10_000.0 && dark.iso in 700..900, "$dark")
        assertEquals(0.0, 600_000.0 % dark.ms, 1.0, "a whole number of frames")
        // night: as long as a frame gets, and more sensitive
        val night = LongPlan.frame(3_600_000.0, 100.0, 3200.0, 2.0, phone, LongPlan.LONGEST_MS)
        assertEquals(10_000.0, night.ms, 1.0); assertEquals(3200, night.iso)
        // a phone that keeps to what it states
        val held = LongPlan.frame(600_000.0, 40.0, 2141.0, 38.0, phone, 117.4)
        assertEquals(117.4, held.ms, 0.5); assertTrue(held.iso > 3000)
        // daylight: not sensitive, no longer than it needs
        val day = LongPlan.frame(60_000.0, 1.0, 50.0, 220.0, phone, LongPlan.LONGEST_MS)
        assertTrue(day.ms < 5 && day.iso == 12, "$day")
        // by hand
        assertEquals(ByHand(30_000.0, 3200, null), LongPlan.frame(3e6, 40.0, 2141.0, 38.0, phone, LongPlan.LONGEST_MS, 30_000.0, 3200))
        assertEquals(10_000.0, LongPlan.frame(3e6, 40.0, 2141.0, 2.0, phone, LongPlan.LONGEST_MS, iso = 100).ms, "the ISO alone")
        assertEquals(5000.0, LongPlan.frame(5000.0, 40.0, 2141.0, 2.0, phone, LongPlan.LONGEST_MS, 30_000.0).ms, "no longer than all of it")
    }
}
