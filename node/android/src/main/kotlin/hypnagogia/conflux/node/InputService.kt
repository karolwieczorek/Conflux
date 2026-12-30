package hypnagogia.conflux.node

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.accessibilityservice.InputMethod
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo

/**
 * Lets the remotes operate the phone. An accessibility service is the one way
 * Android has for that, and only the user can turn it on, in the settings.
 *
 * It asks for no accessibility events and no window content. Which keys were
 * pressed goes nowhere but into the field they are typed into.
 */
class InputService : AccessibilityService(), InputTarget {

    private val handler = Handler(Looper.getMainLooper())
    private val layout = KeyLayout()
    private lateinit var pointer: Pointer
    private lateinit var wheel: Wheel

    private val finger = Finger(::play)
    private var stroke: StrokeDescription? = null

    /** Says once for each remote that a key had nowhere to go, and nothing about the key. */
    private var keyLost = false

    private val result = object : GestureResultCallback() {
        override fun onCompleted(gesture: GestureDescription?) = finger.played()
        override fun onCancelled(gesture: GestureDescription?) {
            NodeLog.log("INPUT", "Android ended a touch")
            finger.taken()
        }
    }

    private val wheelStill = Runnable { wheel.lift() }

    override fun onServiceConnected() {
        // Android may say this again for a service that is connected already.
        if (!::pointer.isInitialized) {
            pointer = Pointer(this)
            wheel = Wheel(finger, WHEEL_STEP_DP * resources.displayMetrics.density)
        }
        active = this
        NodeLog.log("INPUT", "service on")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        active = null
        if (::pointer.isInitialized) pointer.hide()
        NodeLog.log("INPUT", "service off")
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    // --- From the remotes, on the threads of their connections ------------------

    override fun move(dx: Int, dy: Int) = onMain {
        pointer.move(dx, dy)
        if (!wheel.turning) finger.move(pointer.x, pointer.y)
    }

    override fun button(button: Int, pressed: Boolean) = onMain {
        when {
            button == InputChannel.LEFT && pressed -> {
                wheel.lift()
                pointer.show()
                finger.down(pointer.x, pointer.y)
            }
            button == InputChannel.LEFT -> finger.up()
            // A touch screen has no right click, so the button goes back.
            pressed && (button == InputChannel.RIGHT || button == InputChannel.BACK) ->
                performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    override fun scroll(vertical: Int, horizontal: Int) = onMain {
        // While the button is held the finger is taken.
        if (finger.isDown && !wheel.turning) return@onMain
        pointer.show()
        val screen = pointer.screen()
        wheel.turn(vertical, horizontal, pointer.x, pointer.y, screen.x, screen.y)
        handler.removeCallbacks(wheelStill)
        handler.postDelayed(wheelStill, WHEEL_STILL_MS)
    }

    override fun key(code: Int, pressed: Boolean) = onMain {
        when (val action = layout.key(code, pressed)) {
            is KeyAction.Text -> type(action.text)
            is KeyAction.Press -> press(action)
            KeyAction.Back -> performGlobalAction(GLOBAL_ACTION_BACK)
            KeyAction.Home -> performGlobalAction(GLOBAL_ACTION_HOME)
            KeyAction.Recents -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            null -> Unit
        }
    }

    override fun rest() = onMain {
        handler.removeCallbacks(wheelStill)
        wheel.lift()
        pointer.hide()
        keyLost = false
    }

    private fun onMain(work: () -> Unit) {
        handler.post { if (active === this) work() }
    }

    // --- The touch ------------------------------------------------------------------

    private fun play(piece: Stroke): Boolean {
        val path = Path().apply {
            moveTo(piece.fromX.toFloat(), piece.fromY.toFloat())
            if (piece.toX != piece.fromX || piece.toY != piece.fromY) lineTo(piece.toX.toFloat(), piece.toY.toFloat())
        }
        val before = stroke
        val next = if (piece.begins || before == null) {
            StrokeDescription(path, 0, piece.durationMs, !piece.ends)
        } else {
            before.continueStroke(path, 0, piece.durationMs, !piece.ends)
        }
        stroke = if (piece.ends) null else next
        val taken = dispatchGesture(GestureDescription.Builder().addStroke(next).build(), result, handler)
        if (!taken) NodeLog.log("INPUT", "Android took no touch")
        return taken
    }

    // --- The keyboard ---------------------------------------------------------------

    private fun type(text: String) {
        val field = field() ?: return lost()
        if (Build.VERSION.SDK_INT >= 33) field.commitText(text, 1, null)
    }

    private fun press(key: KeyAction.Press) {
        if (Build.VERSION.SDK_INT < 33) return lost()
        val field = field()
        if (field == null) {
            // Without a field the arrows move what is selected, as those of a remote for a television do.
            val direction = when (key.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> GLOBAL_ACTION_DPAD_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> GLOBAL_ACTION_DPAD_DOWN
                KeyEvent.KEYCODE_DPAD_LEFT -> GLOBAL_ACTION_DPAD_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> GLOBAL_ACTION_DPAD_RIGHT
                KeyEvent.KEYCODE_ENTER -> GLOBAL_ACTION_DPAD_CENTER
                else -> return lost()
            }
            performGlobalAction(direction)
            return
        }
        if (key.keyCode == KeyEvent.KEYCODE_ENTER && !key.shift && !key.ctrl) {
            // A field for a search or a message says what Enter is to do in it.
            val options = inputMethod?.currentInputEditorInfo?.imeOptions ?: 0
            val action = options and EditorInfo.IME_MASK_ACTION
            if (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 &&
                action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED
            ) {
                field.performEditorAction(action)
                return
            }
        }
        var modifiers = 0
        if (key.shift) modifiers = modifiers or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (key.ctrl) modifiers = modifiers or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        val now = SystemClock.uptimeMillis()
        for (act in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            field.sendKeyEvent(
                KeyEvent(
                    now, now, act, key.keyCode, 0, modifiers, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                    KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE, InputDevice.SOURCE_KEYBOARD,
                ),
            )
        }
    }

    /** The text field that has the cursor, or null when there is none. */
    @SuppressLint("NewApi")
    private fun field(): InputMethod.AccessibilityInputConnection? =
        if (Build.VERSION.SDK_INT >= 33) inputMethod?.currentInputConnection else null

    private fun lost() {
        if (!keyLost) NodeLog.log("INPUT", "a key had nowhere to go: no text field has the cursor")
        keyLost = true
    }

    @TargetApi(33)
    override fun onCreateInputMethod(): InputMethod = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            if (restarting) return
            // What kind of field it is explains how it takes the keys. What is in it does not go here.
            NodeLog.log(
                "INPUT",
                "text field type=0x${attribute.inputType.toString(16)} options=0x${attribute.imeOptions.toString(16)}",
            )
        }
    }

    companion object {
        /** The service while the user has it turned on. */
        @Volatile
        var active: InputService? = null
            private set

        /** How far one step of the wheel pushes the content, which is what Android does for a mouse. */
        private const val WHEEL_STEP_DP = 64f

        /** How long the wheel has to stand before the finger goes up. */
        private const val WHEEL_STILL_MS = 100L
    }
}
