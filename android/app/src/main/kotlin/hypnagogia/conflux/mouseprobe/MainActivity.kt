package hypnagogia.conflux.mouseprobe

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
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
    private lateinit var statusView: TextView
    private lateinit var root: FrameLayout
    private lateinit var controls: View
    private lateinit var videoView: SurfaceView
    private lateinit var screenButton: Button
    private lateinit var monitorButton: Button
    private lateinit var menuButton: Button
    private lateinit var captureButton: Button
    private lateinit var addressField: EditText
    private lateinit var connectButton: Button
    private lateinit var eventLog: TextView
    private lateinit var shortcutButton: Button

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
    private var rateCount = 0
    private var rateWindowStart = 0L
    private var ratePerSecond = 0f

    // The image of the PC. It is shown when the user turned it on, an address
    // is connected and the surface exists.
    private var imageEnabled = false
    private var imageMonitor = 0
    private var imageSurface: Surface? = null
    private var imagePictures = 0L
    private var imageBytes = 0L
    private var imageFps = 0f
    private var imageMbit = 0f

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
        VideoLink.onSizeChanged = { _, _ -> layoutImage() }
        val prefs = getSharedPreferences(ProbeApp.PREFS, MODE_PRIVATE)
        imageMonitor = prefs.getInt(ProbeApp.KEY_IMAGE_MONITOR, 0)
        if (prefs.getBoolean(ProbeApp.KEY_IMAGE_ENABLED, false)) setImageEnabled(true)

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
        VideoLink.onSizeChanged = null
        VideoLink.hide()
        KeyForwarder.capturing = false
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
        KeyForwarder.capturing = hasCapture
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
        // Keys arrive here only when the accessibility service did not take
        // them first, which is always the case while it is turned off.
        val result = KeyForwarder.handle(e, "activity")
        if (e.repeatCount == 0) showOnScreen("KEY", result.description)
        // A forwarded key is consumed, so that it does nothing on the phone.
        return result.consumed || super.dispatchKeyEvent(e)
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
            updateImage()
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
        updateImage()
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
        if (show) showOnScreen(tag, message)
    }

    /** Adds a line to the list on the screen without logging it. */
    private fun showOnScreen(tag: String, message: String) {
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
            val pictures = VideoLink.pictures.get()
            val bytes = VideoLink.bytes.get()
            imageFps = (pictures - imagePictures) * 1_000f / elapsed
            imageMbit = (bytes - imageBytes) * 8f / 1_000f / elapsed
            imagePictures = pictures
            imageBytes = bytes
        }
        statusView.text = buildString {
            append("Capture: ")
            append(if (captureView.hasPointerCapture()) "ON" else "off")
            append("   window focus: ").append(if (hasWindowFocus()) "yes" else "no").append('\n')
            append("Mouse: ").append(mouseSummary()).append('\n')
            append(String.format(Locale.ROOT, "Movement: Σx=%.0f Σy=%.0f   last dx=%.1f dy=%.1f\n", sumX, sumY, lastDx, lastDy))
            append(String.format(Locale.ROOT, "Move events: %d (%d samples), %.0f/s\n", moveEvents, moveSamples, ratePerSecond))
            append("Buttons: ").append(buttonNames(buttonState)).append('\n')
            append(String.format(Locale.ROOT, "Scroll: Σvertical=%.1f Σhorizontal=%.1f\n", scrollVertical, scrollHorizontal))
            append("Key presses sent: ").append(KeyForwarder.keysSent.get()).append('\n')
            append("System shortcuts: ")
            append(if (KeyCaptureService.running) "sent to the PC" else "handled by the phone")
            append('\n')
            append("Input to PC: ").append(inputStatus()).append('\n')
            append("Image from PC: ").append(imageStatus()).append('\n')
            append("Logs: ").append(logStatus())
        }
        connectButton.text = if (RemoteLog.endpoint != null) "Disconnect" else "Connect"
        screenButton.text = if (imageEnabled) "Hide PC screen" else "Show PC screen"
        val monitors = VideoLink.monitors
        val shown = monitors.getOrNull(VideoLink.shownMonitor)
        monitorButton.visibility = if (imageEnabled && monitors.size > 1 && shown != null) View.VISIBLE else View.GONE
        if (shown != null) {
            monitorButton.text = "Monitor ${VideoLink.shownMonitor + 1} of ${monitors.size} " +
                "(${shown.width}x${shown.height}): show the next one"
        }
        shortcutButton.visibility = if (KeyCaptureService.running) View.GONE else View.VISIBLE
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
        KeyForwarder.keysSent.set(0)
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
            captureListener = { onCaptureChanged(it) }
            eventListener = { onCapturedEvent(it) }
        }
        statusView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(0xFFE6EDF3.toInt())
            setBackgroundColor(0xFF1E2A38.toInt())
            setPadding(pad, pad, pad, pad)
        }

        videoView = SurfaceView(this).apply {
            visibility = View.GONE
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    imageSurface = holder.surface
                    updateImage()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    imageSurface = null
                    updateImage()
                }
            })
        }

        // Buttons stay unfocusable so that focus, and with it the captured events,
        // remains on captureView.
        captureButton = Button(this).apply {
            text = "Capture input"
            isAllCaps = false
            isFocusable = false
            setOnClickListener { toggleCapture() }
        }
        screenButton = Button(this).apply {
            text = "Show PC screen"
            isAllCaps = false
            isFocusable = false
            setOnClickListener { setImageEnabled(!imageEnabled) }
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
            addView(screenButton, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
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

        // Shown only while the image is on and the PC has more than one monitor.
        monitorButton = Button(this).apply {
            isAllCaps = false
            isFocusable = false
            visibility = View.GONE
            setOnClickListener { showNextMonitor() }
        }

        // Shown only while the accessibility service is off. Only the user can
        // turn it on, in the system settings.
        shortcutButton = Button(this).apply {
            text = "Send system shortcuts to the PC: turn on Conflux key capture"
            isAllCaps = false
            isFocusable = false
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        eventLog = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
        }
        val logScroll = ScrollView(this).apply {
            isFocusable = false
            addView(eventLog)
        }

        controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(statusView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(captureRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(networkRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(monitorButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(shortcutButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(logScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }

        // Always on top while the image is shown, so that the controls can be
        // brought back by touch after they were hidden.
        menuButton = Button(this).apply {
            text = "Controls"
            isAllCaps = false
            isFocusable = false
            visibility = View.GONE
            alpha = 0.7f
            setOnClickListener {
                controls.visibility = if (controls.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }

        // From the bottom up: the image, the transparent capture target, the
        // controls and the button that shows and hides them. The padding from
        // fitsSystemWindows replaces a view's own padding, hence the wrapper.
        root = FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(videoView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
            addView(captureView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(controls, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(menuButton, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) layoutImage()
            }
        }
        return root
    }

    // --- Image of the PC ---------------------------------------------------

    private fun setImageEnabled(enabled: Boolean) {
        imageEnabled = enabled
        getSharedPreferences(ProbeApp.PREFS, MODE_PRIVATE).edit()
            .putBoolean(ProbeApp.KEY_IMAGE_ENABLED, enabled)
            .apply()
        event("UI", "image ${if (enabled) "on" else "off"}")
        // Showing the view creates its surface, which starts the stream.
        videoView.visibility = if (enabled) View.VISIBLE else View.GONE
        menuButton.visibility = if (enabled) View.VISIBLE else View.GONE
        // Over the image the controls are see-through, and they step aside at
        // first so that the screen of the PC is what appears.
        controls.setBackgroundColor(if (enabled) 0xD0101418.toInt() else 0)
        controls.visibility = if (enabled) View.GONE else View.VISIBLE
        updateImage()
    }

    /** Starts or stops the stream according to what is wanted and possible. */
    private fun updateImage() {
        val endpoint = RemoteLog.endpoint
        val surface = imageSurface
        if (imageEnabled && endpoint != null && surface != null) {
            VideoLink.show(endpoint, surface, imageMonitor)
        } else {
            VideoLink.hide()
        }
    }

    /** Moves on to the next monitor of the PC, and from the last back to the first. */
    private fun showNextMonitor() {
        val count = VideoLink.monitors.size
        if (count < 2) return
        imageMonitor = (VideoLink.shownMonitor + 1) % count
        getSharedPreferences(ProbeApp.PREFS, MODE_PRIVATE).edit()
            .putInt(ProbeApp.KEY_IMAGE_MONITOR, imageMonitor)
            .apply()
        event("UI", "image monitor=${imageMonitor + 1}/$count")
        updateImage()
    }

    /** Sizes the image to fill the window while keeping the proportions of the PC screen. */
    private fun layoutImage() {
        val pictureWidth = VideoLink.width
        val pictureHeight = VideoLink.height
        val availableWidth = root.width - root.paddingLeft - root.paddingRight
        val availableHeight = root.height - root.paddingTop - root.paddingBottom
        if (pictureWidth <= 0 || pictureHeight <= 0 || availableWidth <= 0 || availableHeight <= 0) return
        val scale = minOf(availableWidth.toFloat() / pictureWidth, availableHeight.toFloat() / pictureHeight)
        val params = videoView.layoutParams as FrameLayout.LayoutParams
        val width = (pictureWidth * scale).roundToInt()
        val height = (pictureHeight * scale).roundToInt()
        if (params.width != width || params.height != height) {
            params.width = width
            params.height = height
            videoView.layoutParams = params
        }
    }

    private fun imageStatus(): String = when {
        !imageEnabled -> "off"
        RemoteLog.endpoint == null -> "waiting for a connection"
        VideoLink.state == VideoLink.State.STREAMING -> String.format(
            Locale.ROOT, "%dx%d, %.0f fps, %.1f Mbit/s", VideoLink.width, VideoLink.height, imageFps, imageMbit,
        )
        else -> "connecting" + (VideoLink.lastError?.let { " ($it)" } ?: "")
    }

    private companion object {
        const val REFRESH_MS = 100L
        const val MAX_RECENT_LINES = 200
    }
}
