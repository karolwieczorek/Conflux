package hypnagogia.conflux.quest

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import hypnagogia.conflux.shared.CaptureView

/**
 * The views of the control panel: the state, the address of a PC to join, and
 * the buttons. Plain Android views, which Spatial SDK shows as a panel in space.
 *
 * It passes every key and pointer event it gets to the activity, which logs
 * them. That is how a test shows what reaches a panel of an immersive app.
 */
class ControlPanel(context: Context) : LinearLayout(context) {

    /** Returns whether the key was taken for the PC. */
    var onKey: ((KeyEvent) -> Boolean)? = null

    /** Sees pointer events that arrive without capture. */
    var onPointer: ((MotionEvent) -> Unit)? = null

    val status = TextView(context)
    val address = EditText(context)
    val joinButton = button("Join")
    val panelInputButton = button("Input: this panel")
    val windowInputButton = button("Input: app window")
    val monitorButton = button("Next monitor")
    val pcButton = button("Next PC")
    val soundButton = button("Sound: on")

    /** The pointer capture target of this panel. It has to hold the focus to get captured events. */
    val captureView = CaptureView(context)

    init {
        orientation = VERTICAL
        setBackgroundColor(0xF01B1F24.toInt())
        val pad = dp(20)
        setPadding(pad, pad, pad, pad)

        status.typeface = Typeface.MONOSPACE
        status.textSize = 13f
        status.setTextColor(0xFFE6E6E6.toInt())
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        address.hint = "host or host:port"
        address.isSingleLine = true
        address.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        address.setTextColor(0xFFFFFFFF.toInt())
        address.setHintTextColor(0xFF8A8F98.toInt())
        val addressRow = LinearLayout(context)
        addressRow.addView(address, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addressRow.addView(joinButton)
        addView(addressRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val buttonRow = LinearLayout(context)
        for (button in listOf(panelInputButton, windowInputButton, monitorButton, pcButton, soundButton)) {
            buttonRow.addView(button, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        addView(buttonRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val hint = TextView(context)
        hint.text = "A left click of the mouse turns input to the PC on, Ctrl+Alt+F3 turns it off. " +
            "Ctrl+Alt+F2: swap the monitors. Ctrl+Alt+F1: next PC."
        hint.textSize = 11f
        hint.setTextColor(0xFF8A8F98.toInt())
        hint.gravity = Gravity.CENTER
        addView(hint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        captureView.setBackgroundColor(0xFF2C3440.toInt())
        addView(captureView, LayoutParams(LayoutParams.MATCH_PARENT, dp(24)))
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        onKey?.invoke(event) == true || super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        onPointer?.invoke(event)
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        onPointer?.invoke(event)
        return super.dispatchTouchEvent(event)
    }

    private fun button(label: String) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 12f
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
