package hypnagogia.conflux.mouseprobe

import android.content.Context
import android.view.MotionEvent
import android.view.View

/**
 * The pointer capture target: a transparent view that covers the window.
 *
 * Captured events are delivered only to the focused view, and a view that is
 * hidden cannot hold focus. Keeping the target apart from the controls lets
 * them be hidden while input is captured.
 */
class CaptureView(context: Context) : View(context) {

    var captureListener: ((Boolean) -> Unit)? = null
    var eventListener: ((MotionEvent) -> Boolean)? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        captureListener?.invoke(hasCapture)
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean =
        eventListener?.invoke(event) ?: super.onCapturedPointerEvent(event)
}
