package hypnagogia.conflux.mouseprobe


import hypnagogia.conflux.shared.KeyForwarder
import hypnagogia.conflux.shared.RemoteLog
import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Receives key events before the system handles them. Without it Android keeps
 * shortcuts such as Alt+Tab and the Windows key for itself, and an app has no
 * other way to get them.
 *
 * The user turns it on in the accessibility settings. It asks for key events
 * only: no accessibility events and no window content.
 */
class KeyCaptureService : AccessibilityService() {

    override fun onServiceConnected() {
        running = true
        RemoteLog.log("KEYSERVICE", "connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        running = false
        RemoteLog.log("KEYSERVICE", "disconnected")
        return super.onUnbind(intent)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = KeyForwarder.handle(event, "service").consumed

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    companion object {
        /** True while the user has the service turned on. */
        @Volatile
        var running = false
            private set
    }
}
