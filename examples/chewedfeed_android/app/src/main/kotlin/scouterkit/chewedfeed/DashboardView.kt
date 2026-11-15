package scouterkit.chewedfeed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ViewConfiguration
import scouterkit.chewedfeed.bluetooth.Cancellable
import scouterkit.chewedfeed.bluetooth.Scheduler
import android.view.View
import scouterkit.chewedfeed.render.DisplayImage

// Fit the entire dashboard in either landscape direction, with black margins and unfiltered bitmap pixels.
class DashboardView(context: Context) : View(context) {
    private val destination = RectF()
    private var source: DisplayImage? = null
    private var bitmap: Bitmap? = null

    var onGesture: ((arm: Int, taps: Int) -> Unit)? = null
    private val taps = TapSequence(object : Scheduler {
        override fun post(task: () -> Unit) { this@DashboardView.post(task) }
        override fun postDelayed(ms: Long, task: () -> Unit): Cancellable {
            val r = Runnable(task)
            this@DashboardView.postDelayed(r, ms)
            return object : Cancellable { override fun cancel() { removeCallbacks(r) } }
        }
    }, ViewConfiguration.getDoubleTapTimeout().toLong()) { arm, count -> onGesture?.invoke(arm, count) }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var arm = -1
    private var downX = 0f
    private var downY = 0f

    init {
        isClickable = true
        contentDescription = context.getString(R.string.display_touch_hint)
    }

    fun cancelGestures() {
        arm = -1
        taps.cancel()
    }

    private fun side(x: Float): Int {
        val b = bitmap
        val scale = minOf(width.toFloat() / (b?.width ?: 600), height.toFloat() / (b?.height ?: 400))
        val left = (width - (b?.width ?: 600) * scale) / 2
        return when {
            x < left -> 0
            x > width - left -> 1
            else -> -1
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                arm = side(event.x)
                if (arm < 0) taps.cancel() else taps.down(arm)
            }
            MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(event.x - downX) > slop ||
                kotlin.math.abs(event.y - downY) > slop) cancelGestures()
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> cancelGestures()
            MotionEvent.ACTION_UP -> {
                if (arm >= 0 && side(event.x) == arm &&
                    event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
                    performClick()
                    taps.tap(arm)
                } else taps.cancel()
                arm = -1
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        cancelGestures()
        super.onDetachedFromWindow()
    }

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
