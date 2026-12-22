package io.github.angeeinstein.benchlink.core

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

/** Reads a QR code in a camera picture, on the device itself (ZXing). */
object QrCode {
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true)

    /**
     * The text of the QR code in a picture's brightness ([luma]: [height] rows of [rowStride] bytes, the
     * first [width] of each used), in whatever direction it is turned; null when none can be read.
     */
    fun read(luma: ByteArray, rowStride: Int, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || width > rowStride || luma.size < rowStride * height) return null
        return try {
            val source = PlanarYUVLuminanceSource(luma, rowStride, height, 0, 0, width, height, false)
            QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (e: ReaderException) {
            null
        } catch (e: RuntimeException) { // something that only looks like a code: the next picture may do
            null
        }
    }
}
