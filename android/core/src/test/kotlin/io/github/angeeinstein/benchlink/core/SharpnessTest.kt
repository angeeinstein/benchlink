package io.github.angeeinstein.benchlink.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SharpnessTest {
    private val w = 640
    private val h = 480
    /** Boxes of different brightness, blurred over [r] pixels each way, with sensor noise. */
    private fun picture(r: Int, noise: Int = 0, contrast: Double = 1.0): (Int, Int) -> Int {
        val rnd = Random(1)
        var a = FloatArray(w * h) { i -> ((((i % w) / 80 * 7 + (i / w) / 60 * 5) % 11) * 20 * contrast + 20).toFloat() }
        // twice a running mean each way
        if (r > 0) repeat(2) {
            for ((dx, dy) in listOf(1 to 0, 0 to 1)) a = FloatArray(w * h) { i ->
                var s = 0f
                for (d in -r..r step maxOf(1, r / 8)) s += a[(i / w + d * dy).coerceIn(0, h - 1) * w + (i % w + d * dx).coerceIn(0, w - 1)]
                s / (-r..r step maxOf(1, r / 8)).count()
            }
        }
        val out = IntArray(w * h) { (a[it] + if (noise > 0) rnd.nextInt(-noise, noise + 1) else 0).toInt().coerceIn(0, 255) }
        return { x, y -> out[y * w + x] }
    }
    private fun of(p: (Int, Int) -> Int) = Sharpness.of(Sharpness.shrink(w, h) { x, y -> p(x, y) })

    @Test fun aBlurredPictureIsTold() {
        assertFalse(of(picture(0)).blurred())
        assertFalse(of(picture(2)).blurred())
        assertTrue(of(picture(10)).blurred())
        assertTrue(of(picture(30)).blurred())
        // in dim light: some noise, little contrast
        assertTrue(of(picture(15, noise = 3, contrast = 0.5)).blurred())
        assertFalse(of(picture(0, noise = 6, contrast = 0.4)).blurred())
    }

    @Test fun ofAPlainWallNothingIsSaid() {
        assertFalse(of { _, _ -> 90 }.blurred())
        assertFalse(of { _, _ -> 90 }.sharp())
        assertTrue(of(picture(0)).sharp())
        assertFalse(of(picture(30)).sharp())
        assertFalse(of { x, _ -> 90 + x / 200 }.blurred())
    }

    @Test fun aSharpThingInTheMiddleIsEnough() {
        val soft = picture(20)
        assertTrue(of(soft).blurred())
        assertFalse(of { x, y -> if (x in 280 until 360 && y in 200 until 280 && (x / 10 + y / 10) % 2 == 0) 230 else soft(x, y) }.blurred())
    }

    @Test fun noiseDoesNotMakeABlurTheBetterPicture() {
        // everything blurred away in the dark, only noise is left: its value is high
        val mush = of(picture(100, noise = 6, contrast = 0.06))
        val sharp = of(picture(2, noise = 6, contrast = 0.5))
        assertTrue(mush.value > sharp.value, "${mush.value} ${sharp.value}")
        assertFalse(mush.beats(sharp))
        assertTrue(sharp.beats(mush))
        assertTrue(of(picture(0)).beats(of(picture(20))))
        assertFalse(of(picture(20)).beats(of(picture(0))))
        // two of a plain wall: nothing to choose, the lens's own will do
        assertTrue(of { _, _ -> 90 }.beats(of { _, _ -> 91 }))
    }
}
