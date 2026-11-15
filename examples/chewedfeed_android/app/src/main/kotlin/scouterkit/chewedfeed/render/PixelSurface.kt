package scouterkit.chewedfeed.render

import java.nio.ByteBuffer
import java.nio.ByteOrder

// Copies are published after a whole frame; the UI never observes a partially drawn canvas.
class DisplayImage(val width: Int, val height: Int, val pixels: ByteArray)

object DashboardMirror {
    @Volatile var image: DisplayImage? = null
}

// The same SKF bitmap font and 16 gray levels as the native dashboard, without opening a glasses session.
class PixelSurface(blob: ByteArray) : Surface {
    private val b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
    private val count = b.getShort(8).toInt() and 0xffff
    private val kerns = b.getShort(10).toInt() and 0xffff
    private val glyphs = (0 until count).associateBy { b.getInt(16 + 12 * count + 4 * it) }
    private val kerning = (0 until kerns).associate {
        b.getInt(16 + 16 * count + 4 * it) to blob[16 + 16 * count + 4 * kerns + it].toInt()
    }
    override val metrics = FontMetrics(blob[12].toInt() and 255, blob[13].toInt() and 255, blob[14].toInt() and 255)
    private var width = 1
    private var height = 1
    private var pixels = ByteArray(1)

    fun canvas(w: Int, h: Int) {
        width = w; height = h
        pixels = ByteArray(w * h)
    }

    fun image() = DisplayImage(width, height, pixels.copyOf())

    private fun layout(text: String, draw: (Int, Int) -> Unit): Int {
        var pen = 0
        var previous = -1
        text.codePoints().forEach { cp ->
            val g = glyphs[cp] ?: glyphs[0xfffd] ?: return@forEach
            if (previous >= 0) pen += kerning[(previous shl 16) or g] ?: 0
            draw(g, pen)
            pen += b.get(16 + 12 * g + 6).toInt() and 255
            previous = g
        }
        return pen
    }

    override fun measure(text: String) = layout(text) { _, _ -> }

    override fun fill(x: Int, y: Int, w: Int, h: Int, gray: Int) {
        val value = (((gray * 15 + 127) / 255) * 17).toByte()
        val left = x.coerceIn(0, width)
        val right = (x + w).coerceIn(left, width)
        for (row in y.coerceAtLeast(0) until minOf(height, y + h)) {
            pixels.fill(value, row * width + left, row * width + right)
        }
    }

    override fun text(text: String, x: Int, baseline: Int, gray: Int) {
        layout(text) { g, pen ->
            val off = 16 + 12 * g
            val bits = b.getInt(off)
            val w = b.get(off + 4).toInt() and 255
            val h = b.get(off + 5).toInt() and 255
            val gx = x + pen + b.getShort(off + 8)
            val gy = baseline + b.getShort(off + 10)
            for (row in 0 until h) for (col in 0 until w) {
                val bit = bits + row * w + col
                if (b.get(bit / 8).toInt() and (1 shl (7 - bit % 8)) != 0) fill(gx + col, gy + row, 1, 1, gray)
            }
        }
    }
}
