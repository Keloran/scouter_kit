package scouterkit.chewedfeed.render

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PixelSurfaceTest {
    @Test
    fun glyphPixelsMatchTheFontAtFractionalScales() {
        for (scale in listOf(0.5, 1.0, 1.5, 2.0, 3.0)) {
            val blob = FontScale.scale(departureMono(), scale)
            val b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
            val n = b.getShort(8).toInt() and 65535
            val g = (0 until n).first { b.getInt(16 + 12 * n + it * 4) == 'M'.code }
            val off = 16 + 12 * g
            val bits = b.getInt(off)
            val w = blob[off + 4].toInt() and 255
            val h = blob[off + 5].toInt() and 255
            val expected = ByteArray(100 * 100)
            for (y in 0 until h) for (x in 0 until w) {
                val bit = bits + y * w + x
                if (blob[bit / 8].toInt() and (1 shl (7 - bit % 8)) != 0) {
                    expected[(50 + b.getShort(off + 10) + y) * 100 + 10 + b.getShort(off + 8) + x] = 153.toByte()
                }
            }
            val surface = PixelSurface(blob)
            surface.canvas(100, 100)
            surface.text("M", 10, 50, 153)
            assertArrayEquals("scale $scale", expected, surface.image().pixels)
            assertEquals((blob[off + 6].toInt() and 255) * 3, surface.measure("MMM"))
        }
    }

    @Test
    fun framesAreIndependentAndDrawingClipsToCanvas() {
        val surface = PixelSurface(departureMono())
        surface.canvas(10, 10)
        surface.fill(-5, -5, 8, 8, 153)
        val first = surface.image()
        assertEquals(9, first.pixels.count { it.toInt() and 255 == 153 })
        surface.fill(0, 0, 10, 10, 0)
        surface.text("Clipped", -10, 5, 255)
        surface.text("Offscreen", 100, 100, 255)
        assertEquals(9, first.pixels.count { it.toInt() and 255 == 153 })
        assertTrue(surface.image().pixels.all { (it.toInt() and 255) % 17 == 0 })
    }
}
