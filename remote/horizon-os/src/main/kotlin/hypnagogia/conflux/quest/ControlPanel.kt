package hypnagogia.conflux.quest

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The top view of a panel of this app. It passes every key and pointer event
 * it gets to the activity, which logs them. That is how a test shows what
 * reaches a panel of an immersive app.
 */
open class PanelRoot(context: Context) : LinearLayout(context) {

    /** Returns whether the key was taken for the PC. */
    var onKey: ((KeyEvent) -> Boolean)? = null

    /** Sees the pointer events of the panel. */
    var onPointer: ((MotionEvent) -> Unit)? = null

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

    protected fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

/**
 * The control panel: the state of the connections, of the monitor panels and
 * of the input as text, and the button that opens the settings. Everything
 * that can be changed is in [SettingsPanel].
 */
class ControlPanel(context: Context) : PanelRoot(context) {

    val status = TextView(context)
    val settingsButton = Button(context)
    private val hint = TextView(context)

    init {
        orientation = VERTICAL
        setBackgroundColor(0xF01B1F24.toInt())
        val pad = dp(20)
        setPadding(pad, pad, pad, pad)

        status.typeface = Typeface.MONOSPACE
        status.textSize = 13f
        status.setTextColor(0xFFE6E6E6.toInt())
        addView(status, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        settingsButton.isAllCaps = false
        settingsButton.textSize = 13f
        addView(settingsButton, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        explain(lookAndClick = false)
        hint.textSize = 11f
        hint.setTextColor(0xFF8A8F98.toInt())
        hint.gravity = Gravity.CENTER
        addView(hint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** Says below the button how the input is worked, with look and click if the settings have it on. */
    fun explain(lookAndClick: Boolean) {
        hint.text = "A left click of the mouse turns input to the PC on, Ctrl+Alt+F3 turns it off. " +
            "Ctrl+Alt+F1: input to the next PC." +
            if (lookAndClick) " A left click or a tap of Ctrl: input to the PC whose screen has the amber frame." else ""
    }
}
