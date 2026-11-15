package scouterkit.chewedfeed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.view.View
import scouterkit.chewedfeed.render.DisplayImage

// Fit the entire dashboard in either landscape direction, with black margins and unfiltered bitmap pixels.
class DashboardView(context: Context) : View(context) {
    private val destination = RectF()
    private var source: DisplayImage? = null
    private var bitmap: Bitmap? = null

    fun show(image: DisplayImage?) {
        if (source === image) return
        source = image
        bitmap = image?.let { im ->
            val colors = IntArray(im.pixels.size) { i -> Color.rgb(0, im.pixels[i].toInt() and 255, 0) }
            Bitmap.createBitmap(colors, im.width, im.height, Bitmap.Config.ARGB_8888)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val b = bitmap ?: return
        val scale = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * scale
        val h = b.height * scale
        val x = (width - w) / 2
        val y = (height - h) / 2
        destination.set(x, y, x + w, y + h)
        canvas.drawBitmap(b, null, destination, null)
    }
}
