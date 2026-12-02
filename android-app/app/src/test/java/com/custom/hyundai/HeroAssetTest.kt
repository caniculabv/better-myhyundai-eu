package com.custom.hyundai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.Inflater

class HeroAssetTest {

    @Test
    fun `tucson_nx4_grey PNG decodes cleanly as non-empty transparent ARGB studio asset`() {
        val candidates = listOf(
            File("src/main/res/drawable-nodpi/tucson_nx4_grey.png"),
            File("app/src/main/res/drawable-nodpi/tucson_nx4_grey.png"),
        )
        val assetFile = candidates.firstOrNull { it.exists() }
        assertNotNull("Expected tucson_nx4_grey.png to exist", assetFile)

        val bytes = assetFile!!.readBytes()
        assertTrue("PNG file unexpectedly small", bytes.size > 50_000)

        // Verify PNG magic signature
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertTrue("Invalid PNG signature", bytes.copyOfRange(0, 8).contentEquals(pngMagic))

        var offset = 8
        var width = 0
        var height = 0
        var bitDepth = 0
        var colorType = -1
        val idatStream = ByteArrayOutputStream()

        while (offset + 8 <= bytes.size) {
            val len = ByteBuffer.wrap(bytes, offset, 4).int
            val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            val dataStart = offset + 8
            when (type) {
                "IHDR" -> {
                    val ihdr = ByteBuffer.wrap(bytes, dataStart, len)
                    width = ihdr.int
                    height = ihdr.int
                    bitDepth = ihdr.get().toInt() and 0xFF
                    colorType = ihdr.get().toInt() and 0xFF
                }

                "IDAT" -> idatStream.write(bytes, dataStart, len)
                "IEND" -> break
            }
            offset = dataStart + len + 4 // skip CRC
        }

        assertTrue("Expected width ~900-1100px, got $width", width in 850..1200)
        assertTrue("Expected height > 400px, got $height", height > 400)
        assertEquals("Expected 8-bit PNG depth", 8, bitDepth)
        assertEquals("Expected RGBA (colorType=6) transparent PNG", 6, colorType)

        // Decompress IDAT stream and inspect first scanline corner alpha
        val inflater = Inflater()
        inflater.setInput(idatStream.toByteArray())
        val scanlineStride = 1 + width * 4
        val raw = ByteArray(scanlineStride * height)
        val inflatedBytes = inflater.inflate(raw)
        inflater.end()
        assertEquals("Unexpected decompressed PNG size", raw.size, inflatedBytes)

        // First scanline top-left corner alpha byte (RGBA -> index 4 after 1-byte filter type)
        val topLeftAlpha = raw[4].toInt() and 0xFF
        assertEquals("Top-left corner pixel should be transparent", 0, topLeftAlpha)
    }
}
