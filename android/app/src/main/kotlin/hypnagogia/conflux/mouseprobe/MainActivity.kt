package hypnagogia.conflux.mouseprobe

import android.app.Activity
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity(), InputManager.InputDeviceListener {

    private lateinit var inputManager: InputManager
    private lateinit var captureView: CaptureView
    private lateinit var captureButton: Button
    private lateinit var addressField: EditText
    private lateinit var connectButton: Button
    private lateinit var eventLog: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    private val recentLines = ArrayDeque<String>()
    private var recentDirty = false
    private val knownDevices = HashMap<Int, String>()

    // Counters for captured relative movement.
    private var sumX = 0.0
    private var sumY = 0.0
    private var lastDx = 0f
    private var lastDy = 0f
    private var moveEvents = 0L
    private var moveSamples = 0L
    private var scrollVertical = 0f
    private var scrollHorizontal = 0f
    private var buttonState = 0
    private var keysSent = 0L
    private var rateCount = 0
    private var rateWindowStart = 0L
    private var ratePerSecond = 0f

    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        inputManager = getSystemService(InputManager::class.java)
        setContentView(buildUi())

        // A mouse right-click arrives as "back" when the pointer is not captured.
        // Ignoring it keeps the app open, so the event can be observed.
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { onBack() }
        }

        event("LIFECYCLE", "create")
        for (id in InputDevice.getDeviceIds()) {
            val device = InputDevice.getDevice(id) ?: continue
            val description = describe(device)
            knownDevices[id] = description
            event("DEVICE", "present $description", show = isPointer(device))
        }
        inputManager.registerInputDeviceListener(this, handler)
    }

    override fun onResume() {
        super.onResume()
        event("LIFECYCLE", "resume")
        rateWindowStart = SystemClock.elapsedRealtime()
        rateCount = 0
        handler.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        event("LIFECYCLE", "pause")
        handler.removeCallbacks(refresh)
    }

    override fun onStop() {
        super.onStop()
        event("LIFECYCLE", "stop")
    }

    override fun onDestroy() {
        super.onDestroy()
        inputManager.unregisterInputDeviceListener(this)
        event("LIFECYCLE", "destroy finishing=$isFinishing")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        event("FOCUS", "window=$hasFocus captured=${captureView.hasPointerCapture()}")
    }

    @Deprecated("Used only below API 33, where the back callback is not available.")
    override fun onBackPressed() {
        onBack()
    }

    private fun onBack() {
        event("BACK", "invoked ignored=true")
    }

    // --- Pointer capture ---------------------------------------------------

    private fun toggleCapture() {
        if (captureView.hasPointerCapture()) {
            // Without this line a release by the user cannot be told apart from
            // one by the system, which only shows up as "state=off".
            event("CAPTURE", "release requested by user")
            captureView.releasePointerCapture()
            return
        }
        hideKeyboard()
        val focused = captureView.requestFocus()
        event("CAPTURE", "request viewFocus=$focused windowFocus=${hasWindowFocus()}")
        captureView.requestPointerCapture()
    }

    private fun onCaptureChanged(hasCapture: Boolean) {
        // heldButtons shows whether the system released the buttons before capture ended.
        event(
            "CAPTURE",
            "state=${if (hasCapture) "on" else "off"} heldButtons=0x${hex(buttonState)} " +
                "windowFocus=${hasWindowFocus()}",
        )
        if (!hasCapture) {
            buttonState = 0
            // The app will not see the release of a button that is still down.
            InputLink.releaseAll()
        }
        captureButton.text = if (hasCapture) "Release input" else "Capture input"
        // A focused text field would take the captured events away from captureView.
        addressField.isEnabled = !hasCapture
    }

    private fun onCapturedEvent(e: MotionEvent): Boolean {
        buttonState = e.buttonState
        val action = e.actionMasked
        val isMove = action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE
        if (isMove && e.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            // The system batches samples; the deltas of all of them add up to the movement.
            var dx = e.x
            var dy = e.y
            for (i in 0 until e.historySize) {
                dx += e.getHistoricalX(i)
                dy += e.getHistoricalY(i)
            }
            sumX += dx
            sumY += dy
            lastDx = dx
            lastDy = dy
            moveEvents++
            moveSamples += e.historySize + 1
            rateCount++
            InputLink.move(dx.roundToInt(), dy.roundToInt())
        } else if (action == MotionEvent.ACTION_SCROLL) {
            val vertical = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val horizontal = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            scrollVertical += vertical
            scrollHorizontal += horizontal
            InputLink.scroll(
                (vertical * InputProtocol.WHEEL_STEP).roundToInt(),
                (horizontal * InputProtocol.WHEEL_STEP).roundToInt(),
            )
        } else if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            // ACTION_DOWN and ACTION_UP are not sent for every button change, these are.
            wireButton(e.actionButton)?.let {
                InputLink.button(it, pressed = action == MotionEvent.ACTION_BUTTON_PRESS)
            }
        }
        event("CAP", describe(e), show = !isMove)
        return true
    }

    // --- Events that arrive without capture --------------------------------

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (isPointer(e)) {
            buttonState = e.buttonState
            event("UNCAP", describe(e), show = e.actionMasked != MotionEvent.ACTION_HOVER_MOVE)
        }
        return super.dispatchGenericMotionEvent(e)
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (isPointer(e)) {
            buttonState = e.buttonState
            event("UNCAP", describe(e), show = e.actionMasked != MotionEvent.ACTION_MOVE)
        }
        return super.dispatchTouchEvent(e)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val pressed = e.action == KeyEvent.ACTION_DOWN
        // While input is captured, a physical keyboard types on the PC and not in this app.
        val forward = captureView.hasPointerCapture() && isPhysicalKeyboard(e) &&
            (pressed || e.action == KeyEvent.ACTION_UP)
        if (forward) {
            InputLink.key(e.scanCode, pressed)
            if (pressed && e.repeatCount == 0) keysSent++
        }

        // A key that types a character is logged without saying which one, so
        // that typed text, passwords included, never reaches a log file.
        val typesCharacter = e.isPrintingKey || e.keyCode == KeyEvent.KEYCODE_SPACE
        event(
            "KEY",
            "act=${if (pressed) "DOWN" else "UP"} " +
                "code=${if (typesCharacter) "(character)" else KeyEvent.keyCodeToString(e.keyCode)} " +
                "scan=${if (typesCharacter) "-" else e.scanCode.toString()} " +
                "src=0x${hex(e.source)} dev=${e.deviceId} meta=0x${hex(e.metaState)} " +
                "repeat=${e.repeatCount} forwarded=$forward t=${e.eventTime}",
            show = e.repeatCount == 0,
        )
        // A forwarded key is consumed, so that it does nothing on the phone.
        return forward || super.dispatchKeyEvent(e)
    }

    /** True for keys of a keyboard connected to the phone, not its own buttons or the on-screen keyboard. */
    private fun isPhysicalKeyboard(e: KeyEvent): Boolean {
        val device = e.device ?: return false
        val external = if (Build.VERSION.SDK_INT >= 29) device.isExternal else !device.isVirtual
        return external && e.scanCode != 0 && e.isFromSource(InputDevice.SOURCE_KEYBOARD)
    }

    // --- Input devices -----------------------------------------------------

    override fun onInputDeviceAdded(deviceId: Int) {
        val device = InputDevice.getDevice(deviceId) ?: return
        val description = describe(device)
        knownDevices[deviceId] = description
        event("DEVICE", "added $description")
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        val description = knownDevices.remove(deviceId) ?: "id=$deviceId"
        // A mouse that is gone cannot report the release of its buttons.
        InputLink.releaseAll()
        event("DEVICE", "removed $description captured=${captureView.hasPointerCapture()}")
    }

    override fun onInputDeviceChanged(deviceId: Int) {
        val device = InputDevice.getDevice(deviceId) ?: return
        val description = describe(device)
        knownDevices[deviceId] = description
        event("DEVICE", "changed $description")
    }

    private fun isPointer(device: InputDevice) =
        device.supportsSource(InputDevice.SOURCE_MOUSE) ||
            device.supportsSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            device.supportsSource(InputDevice.SOURCE_TOUCHPAD)

    private fun isPointer(e: MotionEvent) =
        e.isFromSource(InputDevice.SOURCE_MOUSE) ||
            e.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE) ||
            e.isFromSource(InputDevice.SOURCE_TOUCHPAD)

    private fun mouseSummary(): String {
        val names = InputDevice.getDeviceIds().toList()
            .mapNotNull { InputDevice.getDevice(it) }
            .filter { it.supportsSource(InputDevice.SOURCE_MOUSE) }
            .map { it.name }
        return if (names.isEmpty()) "none" else names.joinToString(", ")
    }

    // --- Log connection ----------------------------------------------------

    private fun toggleConnection() {
        val prefs = getSharedPreferences(ProbeApp.PREFS, MODE_PRIVATE)
        if (RemoteLog.endpoint != null) {
            RemoteLog.disconnect()
            InputLink.disconnect()
            prefs.edit().putBoolean(ProbeApp.KEY_LOG_ENABLED, false).apply()
            return
        }
        val target = RemoteLog.parseEndpoint(addressField.text.toString())
        if (target == null) {
            addressField.error = "Enter the address as host:port"
            return
        }
        prefs.edit()
            .putString(ProbeApp.KEY_LOG_TARGET, target.toString())
            .putBoolean(ProbeApp.KEY_LOG_ENABLED, true)
            .apply()
        hideKeyboard()
        RemoteLog.connect(target)
        InputLink.connect(target)
    }

    private fun inputStatus(): String = when (InputLink.state) {
        InputLink.State.OFF -> "off"
        InputLink.State.CONNECTING -> "connecting" + (InputLink.lastError?.let { " ($it)" } ?: "")
        InputLink.State.CONNECTED -> {
            val roundTrip = InputLink.roundTripMs
            if (roundTrip < 0) "connected" else String.format(Locale.ROOT, "connected, round trip %.1f ms", roundTrip)
        }
    }

    /** The button number of the input protocol, or null for a button it does not carry. */
    private fun wireButton(actionButton: Int): Int? = when (actionButton) {
        MotionEvent.BUTTON_PRIMARY -> InputProtocol.BUTTON_LEFT
        MotionEvent.BUTTON_SECONDARY -> InputProtocol.BUTTON_RIGHT
        MotionEvent.BUTTON_TERTIARY -> InputProtocol.BUTTON_MIDDLE
        MotionEvent.BUTTON_BACK -> InputProtocol.BUTTON_BACK
        MotionEvent.BUTTON_FORWARD -> InputProtocol.BUTTON_FORWARD
        else -> null
    }

    private fun logStatus(): String {
        val target = RemoteLog.endpoint
        val connection = when (RemoteLog.state) {
            RemoteLog.State.OFF -> "off"
            RemoteLog.State.CONNECTING ->
                "connecting to $target" + (RemoteLog.lastError?.let { " ($it)" } ?: "")
            RemoteLog.State.CONNECTED -> "connected to $target"
        }
        val dropped = RemoteLog.droppedLines.get()
        return connection + ", buffer ${RemoteLog.spoolBytes.get() / 1024} KB" +
            if (dropped > 0) ", $dropped lines lost" else ""
    }

    // --- Formatting --------------------------------------------------------

    private fun describe(device: InputDevice): String =
        "id=${device.id} name=\"${device.name}\" vid=0x${hex(device.vendorId)} " +
            "pid=0x${hex(device.productId)} sources=0x${hex(device.sources)} " +
            "external=${if (Build.VERSION.SDK_INT >= 29) device.isExternal else "?"}"

    private fun describe(e: MotionEvent): String = buildString(160) {
        append("act=").append(MotionEvent.actionToString(e.actionMasked))
        append(" src=0x").append(hex(e.source))
        append(" dev=").append(e.deviceId)
        append(" tool=").append(e.getToolType(0))
        append(" t=").append(e.eventTime)
        if (Build.VERSION.SDK_INT >= 34) append(" tn=").append(e.eventTimeNanos)
        append(" x=").append(e.x).append(" y=").append(e.y)
        append(" relx=").append(e.getAxisValue(MotionEvent.AXIS_RELATIVE_X))
        append(" rely=").append(e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y))
        append(" btn=0x").append(hex(e.buttonState))
        if (e.actionButton != 0) append(" ab=0x").append(hex(e.actionButton))
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            append(" vscroll=").append(e.getAxisValue(MotionEvent.AXIS_VSCROLL))
            append(" hscroll=").append(e.getAxisValue(MotionEvent.AXIS_HSCROLL))
        }
        if (e.historySize > 0) {
            // Earlier samples of the same batch as time:x:y.
            append(" hist=")
            for (i in 0 until e.historySize) {
                if (i > 0) append(',')
                append(e.getHistoricalEventTime(i)).append(':')
                append(e.getHistoricalX(i)).append(':')
                append(e.getHistoricalY(i))
            }
        }
    }

    private fun buttonNames(state: Int): String {
        if (state == 0) return "–"
        val names = ArrayList<String>()
        if (state and MotionEvent.BUTTON_PRIMARY != 0) names += "left"
        if (state and MotionEvent.BUTTON_SECONDARY != 0) names += "right"
        if (state and MotionEvent.BUTTON_TERTIARY != 0) names += "middle"
        if (state and MotionEvent.BUTTON_BACK != 0) names += "back"
        if (state and MotionEvent.BUTTON_FORWARD != 0) names += "forward"
        return names.joinToString("+") + " (0x${hex(state)})"
    }

    private fun hex(value: Int): String = Integer.toHexString(value)

    private fun event(tag: String, message: String, show: Boolean = true) {
        RemoteLog.log(tag, message)
        if (!show) return
        recentLines.addFirst("${clock.format(Date())} $tag $message")
        while (recentLines.size > MAX_RECENT_LINES) recentLines.removeLast()
        recentDirty = true
    }

    // --- UI ----------------------------------------------------------------

    private fun render() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - rateWindowStart
        if (elapsed >= 1_000) {
            ratePerSecond = rateCount * 1_000f / elapsed
            rateCount = 0
            rateWindowStart = now
        }
        captureView.text = buildString {
            append("Capture: ")
            append(if (captureView.hasPointerCapture()) "ON" else "off")
            append("   window focus: ").append(if (hasWindowFocus()) "yes" else "no").append('\n')
            append("Mouse: ").append(mouseSummary()).append('\n')
            append(String.format(Locale.ROOT, "Movement: Σx=%.0f Σy=%.0f   last dx=%.1f dy=%.1f\n", sumX, sumY, lastDx, lastDy))
            append(String.format(Locale.ROOT, "Move events: %d (%d samples), %.0f/s\n", moveEvents, moveSamples, ratePerSecond))
            append("Buttons: ").append(buttonNames(buttonState)).append('\n')
            append(String.format(Locale.ROOT, "Scroll: Σvertical=%.1f Σhorizontal=%.1f\n", scrollVertical, scrollHorizontal))
            append("Key presses sent: ").append(keysSent).append('\n')
            append("Input to PC: ").append(inputStatus()).append('\n')
            append("Logs: ").append(logStatus())
        }
        connectButton.text = if (RemoteLog.endpoint != null) "Disconnect" else "Connect"
        if (recentDirty) {
            eventLog.text = recentLines.joinToString("\n")
            recentDirty = false
        }
    }

    private fun clearCounters() {
        sumX = 0.0
        sumY = 0.0
        lastDx = 0f
        lastDy = 0f
        moveEvents = 0
        moveSamples = 0
        scrollVertical = 0f
        scrollHorizontal = 0f
        keysSent = 0
        recentLines.clear()
        event("UI", "counters cleared")
    }

    private fun hideKeyboard() {
        addressField.clearFocus()
        getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(addressField.windowToken, 0)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun buildUi(): View {
        val pad = dp(12)

        captureView = CaptureView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(0xFFE6EDF3.toInt())
            setBackgroundColor(0xFF1E2A38.toInt())
            setPadding(pad, pad, pad, pad)
            captureListener = { onCaptureChanged(it) }
            eventListener = { onCapturedEvent(it) }
        }

        // Buttons stay unfocusable so that focus, and with it the captured events,
        // remains on captureView.
        captureButton = Button(this).apply {
            text = "Capture input"
            isAllCaps = false
            isFocusable = false
            setOnClickListener { toggleCapture() }
        }
        val clearButton = Button(this).apply {
            text = "Clear"
            isAllCaps = false
            isFocusable = false
            setOnClickListener { clearCounters() }
        }
        val captureRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(captureButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(clearButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        val prefs = getSharedPreferences(ProbeApp.PREFS, MODE_PRIVATE)
        addressField = EditText(this).apply {
            hint = "PC address, e.g. 192.168.1.10:${RemoteLog.DEFAULT_PORT}"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            textSize = 14f
            setText(prefs.getString(ProbeApp.KEY_LOG_TARGET, ""))
        }
        connectButton = Button(this).apply {
            text = "Connect"
            isAllCaps = false
            isFocusable = false
            setOnClickListener { toggleConnection() }
        }
        val networkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(addressField, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(connectButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        eventLog = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
        }
        val logScroll = ScrollView(this).apply {
            isFocusable = false
            addView(eventLog)
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(captureView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(captureRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(networkRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        // The padding from fitsSystemWindows replaces a view's own padding, hence the wrapper.
        return FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(column)
        }
    }

    private companion object {
        const val REFRESH_MS = 100L
        const val MAX_RECENT_LINES = 200
    }
}
