package hypnagogia.conflux.mouseprobe

import android.content.Context
import android.view.MotionEvent
import android.widget.TextView

/**
 * Status text that doubles as the pointer capture target. Captured events are
 * delivered only to the focused view, so this view has to hold focus while
 * capture is active.
 */
class CaptureView(context: Context) : TextView(context) {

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
