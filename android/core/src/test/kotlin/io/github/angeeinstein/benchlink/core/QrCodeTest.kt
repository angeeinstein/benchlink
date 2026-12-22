package io.github.angeeinstein.benchlink.core

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QrCodeTest {
    private val link = "https://benchlink.example.com/device/connect/pair#AbCdEfGhIjKlMnOpQrStUv"
    private val w = 1280
    private val h = 720
    private val stride = 1344 // cameras pad their rows

    /** A camera picture (brightness) with [text]'s code [size] pixels wide, turned by [deg], uneven light and noise. */
    private fun picture(text: String, size: Int, deg: Double): ByteArray {
        val code = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
        val rnd = Random(1)
        val a = Math.toRadians(deg)
        val out = ByteArray(stride * h)
        for (y in 0 until h) for (x in 0 until w) {
            val dx = x - w / 2.0
            val dy = y - h / 2.0
            val u = (cos(a) * dx + sin(a) * dy) / size + 0.5
            val v = (-sin(a) * dx + cos(a) * dy) / size + 0.5
            val base = if (u < 0 || v < 0 || u >= 1 || v >= 1) 90
            else if (code.get((u * code.width).toInt(), (v * code.height).toInt())) 40 else 200
            out[y * stride + x] = (base + x * 30 / w + rnd.nextInt(-12, 13)).coerceIn(0, 255).toByte()
        }
        return out
    }

    @Test fun readsAPairingLinkInAnyDirection() {
        for (deg in listOf(0.0, 90.0, 180.0, 270.0, 20.0, -35.0)) {
            val text = QrCode.read(picture(link, 400, deg), stride, w, h)
            assertEquals(link, text, "turned by $deg")
        }
        assertEquals("AbCdEfGhIjKlMnOpQrStUv", PairLink.parse(QrCode.read(picture(link, 260, 90.0), stride, w, h)!!)!!.token)
    }

    @Test fun nothingToRead() {
        assertNull(QrCode.read(ByteArray(stride * h) { 100 }, stride, w, h))
        val rnd = Random(2)
        assertNull(QrCode.read(ByteArray(stride * h) { rnd.nextInt().toByte() }, stride, w, h))
        assertNull(QrCode.read(ByteArray(10), stride, w, h)) // a cut-off picture
    }
}
