package hypnagogia.conflux.node

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.os.Build
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.ceil

/**
 * The pointer of the remotes: where it is, and the arrow that shows it. The
 * arrow is a small window over everything else, so it is in the image too, and
 * touches go through it. Used from the main thread.
 */
class Pointer(private val service: AccessibilityService) {
    private val windows = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density

    var x = 0
        private set
    var y = 0
        private set

    /** The screen the place belongs to. A phone that was turned has another one. */
    private var on = Point()

    private var arrow: Arrow? = null
    private var moving = false

    private val place = WindowManager.LayoutParams(
        ceil(Arrow.WIDTH * density).toInt(),
        ceil(Arrow.HEIGHT * density).toInt(),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        title = "Conflux pointer"
        // The whole screen counts, with the bars of the system and the camera hole.
        if (Build.VERSION.SDK_INT >= 30) {
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        // Without this the arrow glides after the mouse instead of following it.
        if (Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
    }

    /** The size of the whole screen, the way the phone is held now. */
    fun screen(): Point {
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = windows.maximumWindowMetrics.bounds
            return Point(bounds.width(), bounds.height())
        }
        val size = Point()
        @Suppress("DEPRECATION")
        windows.defaultDisplay.getRealSize(size)
        return size
    }

    fun move(dx: Int, dy: Int) {
        val screen = screen()
        if (screen != on) {
            // The first time, or the phone was turned: the middle is easy to find.
            on = screen
            x = screen.x / 2
            y = screen.y / 2
        }
        x = (x + dx).coerceIn(0, screen.x - 1)
        y = (y + dy).coerceIn(0, screen.y - 1)
        show()
    }

    /** Shows the arrow where the pointer is now. */
    fun show() {
        if (on != screen()) return move(0, 0)
        if (arrow == null) {
            place.x = x
            place.y = y
            val made = Arrow(service, density)
            try {
                windows.addView(made, place)
            } catch (e: RuntimeException) {
                // The input works without an arrow as well.
                NodeLog.log("INPUT", "no pointer is shown: $e")
                return
            }
            arrow = made
            made.post {
                val at = IntArray(2)
                made.getLocationOnScreen(at)
                NodeLog.log("INPUT", "pointer shown at=${at[0]},${at[1]} asked=${place.x},${place.y} screen=${on.x}x${on.y}")
            }
            return
        }
        // A mouse moves more often than the screen is drawn.
        if (moving) return
        moving = true
        Choreographer.getInstance().postFrameCallback {
            moving = false
            val shown = arrow ?: return@postFrameCallback
            if (place.x == x && place.y == y) return@postFrameCallback
            place.x = x
            place.y = y
            windows.updateViewLayout(shown, place)
        }
    }

    fun hide() {
        val shown = arrow ?: return
        arrow = null
        windows.removeView(shown)
    }

    /** An arrow whose tip is the top left corner, white with a dark rim, to be seen on any ground. */
    private class Arrow(context: Context, density: Float) : View(context) {
        private val shape = Path().apply {
            val corners = floatArrayOf(1f, 1f, 1f, 18f, 5f, 14.2f, 7.8f, 20.6f, 10.6f, 19.4f, 7.9f, 13.2f, 13.2f, 13.2f)
            moveTo(corners[0] * density, corners[1] * density)
            for (at in 2 until corners.size step 2) lineTo(corners[at] * density, corners[at + 1] * density)
            close()
        }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 1.5f * density
            strokeJoin = Paint.Join.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawPath(shape, paint)
            paint.style = Paint.Style.STROKE
            paint.color = Color.BLACK
            canvas.drawPath(shape, paint)
        }

        companion object {
            const val WIDTH = 15f
            const val HEIGHT = 22f
        }
    }
}
