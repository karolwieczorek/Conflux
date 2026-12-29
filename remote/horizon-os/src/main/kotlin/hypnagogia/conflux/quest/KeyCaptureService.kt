package hypnagogia.conflux.quest

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import hypnagogia.conflux.shared.RemoteLog

/**
 * Receives key events before the system handles them. Without it the headset
 * acts on the Windows key itself: it opens its menu and takes the input away,
 * although the key reaches the app as well. A key this service takes never
 * reaches the system.
 *
 * The user turns it on in the accessibility settings. It asks for key events
 * only: no accessibility events and no window content. It is the service of
 * Remote Android, which keeps Alt+Tab and the Windows key from Android the same
 * way.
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

    /** Called on the main thread, like the key events of the activity. */
    override fun onKeyEvent(event: KeyEvent): Boolean = onKey?.invoke(event) ?: false

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    companion object {
        /** True while the user has the service turned on. */
        @Volatile
        var running = false
            private set

        /**
         * Takes a key and says whether it was used up. Set by the activity
         * while it exists. Without one every key goes on to the system.
         */
        var onKey: ((KeyEvent) -> Boolean)? = null
    }
}
