package io.github.angeeinstein.benchlink.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/** A minimal PNG encoder (8-bit RGB), for generated pictures: test pictures, spectrograms. */
object Png {
    /** [rgb]: width × height × 3 bytes, row by row from the top. */
    fun rgb(width: Int, height: Int, rgb: ByteArray): ByteArray {
        require(width > 0 && height > 0 && rgb.size == width * height * 3) { "need width × height × 3 bytes" }
        val raw = ByteArrayOutputStream(height * (width * 3 + 1))
        for (y in 0 until height) {
            raw.write(0) // filter: none
            raw.write(rgb, y * width * 3, width * 3)
        }
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        fun chunk(type: String, body: ByteArray) {
            val d = DataOutputStream(out)
            d.writeInt(body.size)
            val tb = type.toByteArray(Charsets.US_ASCII)
            d.write(tb); d.write(body)
            d.writeInt(CRC32().apply { update(tb); update(body) }.value.toInt())
        }
        chunk("IHDR", ByteArrayOutputStream().also { b -> DataOutputStream(b).apply { writeInt(width); writeInt(height); write(byteArrayOf(8, 2, 0, 0, 0)) } }.toByteArray())
        val deflater = Deflater(6)
        deflater.setInput(raw.toByteArray()); deflater.finish()
        val z = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (!deflater.finished()) z.write(buf, 0, deflater.deflate(buf))
        deflater.end()
        chunk("IDAT", z.toByteArray())
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }
}
