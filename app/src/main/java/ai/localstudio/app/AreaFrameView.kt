package ai.localstudio.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * The frame over the map that shows which area will be downloaded, like Google Maps'
 * "Download a map of this area": the map moves under it, the outside is dimmed.
 * Touches go through to the map.
 */
class AreaFrameView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** Space kept free at the top (the city card over the map), in pixels. */
    var topInset: Float = 0f
        set(value) { field = value; invalidate() }

    private val density = resources.displayMetrics.density
    private val dim = Paint().apply { color = Color.argb(90, 0, 0, 0) }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        color = Color.parseColor("#1e6fd9")
    }

    /** The frame, in this view's pixels (the same as the map's when both fill the screen). */
    val frame: RectF
        get() {
            val m = 24f * density
            // A fixed place, not under the city card's edge: the card grows and shrinks with its text, and a
            // frame that moved with it would no longer match the size worked out for it.
            val top = maxOf(height * 0.40f, minOf(topInset + 16f * density, height * 0.55f))
            return RectF(m, top, width - m, height - 48f * density)
        }

    override fun onDraw(canvas: Canvas) {
        val f = frame
        val outside = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            addRect(f, Path.Direction.CW)
        }
        canvas.drawPath(outside, dim)
        canvas.drawRect(f, border)
    }
}
