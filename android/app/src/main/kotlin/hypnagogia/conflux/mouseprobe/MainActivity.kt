package hypnagogia.conflux.mouseprobe


import hypnagogia.conflux.shared.CaptureView
import hypnagogia.conflux.shared.CodeInput
import hypnagogia.conflux.shared.InputLink
import hypnagogia.conflux.shared.InputProtocol
import hypnagogia.conflux.shared.KeyForwarder
import hypnagogia.conflux.shared.Pc
import hypnagogia.conflux.shared.Pcs
import hypnagogia.conflux.shared.ReceiverInfo
import hypnagogia.conflux.shared.RemoteLog
import hypnagogia.conflux.shared.SecureLink
import hypnagogia.conflux.shared.VideoLink
import android.app.Activity
import android.content.Intent
import android.graphics.SurfaceTexture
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
import android.view.TextureView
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
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class MainActivity : Activity(), InputManager.InputDeviceListener {

    private lateinit var inputManager: InputManager
    private lateinit var captureView: CaptureView
    private lateinit var statusView: TextView
    private lateinit var root: FrameLayout
    private lateinit var controls: View
    private lateinit var connections: View
    private lateinit var connectionsList: LinearLayout
    private lateinit var imageLayer: FrameLayout
    private lateinit var screenButton: Button
    private lateinit var monitorButton: Button
    private lateinit var switchButton: Button
    private lateinit var screenSwitchButton: Button
    private lateinit var previewButton: Button
    private lateinit var captureButton: Button
    private lateinit var addressField: EditText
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

    // The images of the PCs. Every PC has a view of its own, and its image is
    // shown when the user turned the image on and the view has a surface.
    private var imageEnabled = false

    /** Whether the PCs that are not active are shown as previews. They send their image either way. */
    private var previewsEnabled = true
    private val imageViews = HashMap<Pc, FrameLayout>()

    /** Lies over the picture of a PC while there is none to show, and says why. */
    private val imageNotes = HashMap<Pc, TextView>()
    private val imageSurfaces = HashMap<Pc, Surface>()
    private val imageRates = HashMap<Pc, ImageRate>()

    /**
     * What lies over the image: nothing, the controls or the connections.
     * Without the image there is nothing to uncover, so one of the two stays.
     */
    private enum class Panel { NONE, CONTROLS, CONNECTIONS }

    private var panel = Panel.CONTROLS

    /** The status text of every joined PC in the connections panel. */
    private val connectionRows = HashMap<Pc, TextView>()

    /** What the last try to pair with a PC came to, in words. */
    private val pairingResults = HashMap<RemoteLog.Endpoint, String>()

    /** What a PC sent up to the last look, and the rates that follow from it. */
    private class ImageRate {
        var pictures = 0L
        var bytes = 0L
        var fps = 0f
        var mbit = 0f
    }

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
        Pcs.onSwitched = { onPcSwitched() }
        Pcs.onChanged = { onPcsChanged() }
        KeyForwarder.onScreenSwitch = { showNextMonitor() }
        val prefs = getSharedPreferences(ProbeApp.PREFS, MODE_PRIVATE)
        previewsEnabled = prefs.getBoolean(ProbeApp.KEY_PREVIEWS_ENABLED, true)
        syncImageViews()
        rebuildConnections()
        if (prefs.getBoolean(ProbeApp.KEY_IMAGE_ENABLED, false)) setImageEnabled(true)
        // With no PC the first thing to do is to join one.
        if (Pcs.list.isEmpty()) showPanel(Panel.CONNECTIONS)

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
        Pcs.onSwitched = null
        Pcs.onChanged = null
        KeyForwarder.onScreenSwitch = null
        for (pc in Pcs.list) {
            pc.video.onSizeChanged = null
            pc.video.hide()
        }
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
            Pcs.releaseAll()
        }
        captureButton.text = if (hasCapture) "Release input" else "Capture input"
        // A focused text field would take the captured events away from captureView.
        addressField.isEnabled = !hasCapture
        // From here on the mouse and the keyboard are for the PC, so the panel
        // gives way to its screen. Without the image it stays, as always.
        if (hasCapture) showPanel(Panel.NONE)
    }

    private fun onCapturedEvent(e: MotionEvent): Boolean {
        buttonState = e.buttonState
        val input = Pcs.active?.input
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
            input?.move(dx.roundToInt(), dy.roundToInt())
        } else if (action == MotionEvent.ACTION_SCROLL) {
            val vertical = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val horizontal = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            scrollVertical += vertical
            scrollHorizontal += horizontal
            input?.scroll(
                (vertical * InputProtocol.WHEEL_STEP).roundToInt(),
                (horizontal * InputProtocol.WHEEL_STEP).roundToInt(),
            )
        } else if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            // ACTION_DOWN and ACTION_UP are not sent for every button change, these are.
            wireButton(e.actionButton)?.let {
                input?.button(it, pressed = action == MotionEvent.ACTION_BUTTON_PRESS)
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
        Pcs.releaseAll()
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

    // --- Connections to the PCs --------------------------------------------

    /** Joins the PCs whose addresses are in the address field. */
    private fun joinFromField() {
        val targets = RemoteLog.parseEndpoints(addressField.text.toString())
        if (targets == null) {
            addressField.error = "Enter an address as host or host:port"
            return
        }
        addressField.text.clear()
        hideKeyboard()
        for (target in targets) Pcs.join(target)
    }

    /** A PC was joined or left, or the history changed. */
    private fun onPcsChanged() {
        syncImageViews()
        rebuildConnections()
        render()
    }

    /** The active PC changed, by touch or by key. */
    private fun onPcSwitched() {
        showOnScreen("SWITCH", "active PC ${Pcs.active?.number}")
        layoutImages()
        orderImages()
        rebuildConnections()
        render()
    }

    private fun pcStatus(pc: Pc): String =
        // The marked PC is the active one: it gets the input.
        (if (pc === Pcs.active) "> " else "  ") + "PC ${pc.number}  ${pc.endpoint}" +
            (if (pc === Pcs.logPc) "  (logs)\n" else "\n") +
            "    pairing: ${pairingStatus(pc)}\n" +
            "    receiver: ${receiverStatus(pc)}\n" +
            "    input: ${inputStatus(pc)}\n" +
            "    image: ${imageStatus(pc)}"

    /** How this phone stands with the receiver of [pc], and what the last try to pair came to. */
    private fun pairingStatus(pc: Pc): String =
        SecureLink.describe(pc.endpoint) + (pairingResults[pc.endpoint]?.let { "\n      last try: $it" } ?: "")

    private fun receiverStatus(pc: Pc): String {
        val info = pc.input.receiver
        return when {
            pc.input.state != InputLink.State.CONNECTED -> "–"
            info == null && !pc.input.receiverAsked -> "asking"
            // A receiver from before v0.1.1 does not know the question.
            info == null -> "does not say its version"
            ReceiverInfo.sameSeries(info.version, ProbeApp.version) -> "v${info.version}"
            // docs/versioning.md: only the same X.Y is sure to work together.
            else -> "v${info.version}, this app is v${ProbeApp.version}: update the older one"
        }
    }

    private fun inputStatus(pc: Pc): String = when (pc.input.state) {
        InputLink.State.CONNECTING -> "connecting" + (pc.input.lastError?.let { " ($it)" } ?: "")
        InputLink.State.CONNECTED -> {
            val roundTrip = pc.input.roundTripMs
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
            for (pc in Pcs.list) {
                val rate = imageRates.getOrPut(pc) { ImageRate() }
                val pictures = pc.video.pictures.get()
                val bytes = pc.video.bytes.get()
                rate.fps = (pictures - rate.pictures) * 1_000f / elapsed
                rate.mbit = (bytes - rate.bytes) * 8f / 1_000f / elapsed
                rate.pictures = pictures
                rate.bytes = bytes
            }
        }
        val active = Pcs.active
        statusView.text = buildString {
            append("Conflux Mouse Probe v").append(ProbeApp.version).append('\n')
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
            if (Pcs.list.isEmpty()) append("PCs: none joined\n")
            for (pc in Pcs.list) append(pcStatus(pc)).append('\n')
            append("Logs: ").append(logStatus())
        }
        if (panel == Panel.CONNECTIONS) {
            for ((pc, view) in connectionRows) view.text = pcStatus(pc)
        }
        for ((pc, note) in imageNotes) {
            val missing = pc.video.state != VideoLink.State.STREAMING
            note.visibility = if (missing) View.VISIBLE else View.GONE
            if (!missing) continue
            val text = "PC ${pc.number}  ${pc.endpoint}\nNo image: ${pc.video.lastError ?: "connecting"}"
            // Setting the same text again would lay the view out ten times a second.
            if (note.text.toString() != text) note.text = text
        }
        screenButton.text = if (imageEnabled) "Hide PC screen" else "Show PC screen"
        val monitors = active?.video?.monitors.orEmpty()
        val shownIndex = active?.video?.shownMonitor ?: 0
        val shown = monitors.getOrNull(shownIndex)
        monitorButton.visibility = if (imageEnabled && monitors.size > 1 && shown != null) View.VISIBLE else View.GONE
        if (shown != null) {
            monitorButton.text = "Monitor ${shownIndex + 1} of ${monitors.size} " +
                "(${shown.width}x${shown.height}): show the next one"
        }
        switchButton.visibility = if (Pcs.list.size > 1) View.VISIBLE else View.GONE
        screenSwitchButton.visibility = monitorButton.visibility
        previewButton.visibility = if (imageEnabled && Pcs.list.size > 1) View.VISIBLE else View.GONE
        previewButton.text = if (previewsEnabled) "Hide the previews of the other PCs" else "Show the previews of the other PCs"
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

    /**
     * Logs how many pixels the window has. On a headset the app is a panel,
     * and its size in pixels limits how sharp the image of a PC can be.
     */
    private fun logDisplay(width: Int, height: Int) {
        val metrics = resources.displayMetrics
        val refresh = if (Build.VERSION.SDK_INT >= 30) display?.refreshRate else null
        event(
            "DISPLAY",
            "window=${width}x$height screen=${metrics.widthPixels}x${metrics.heightPixels} " +
                "density=${metrics.density} refresh=${refresh ?: "?"}",
            show = false,
        )
    }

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

        // Holds one view per PC, which syncImageViews puts there.
        imageLayer = FrameLayout(this).apply { visibility = View.GONE }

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

        // Shown only with more than one PC. A PC that is not the active one
        // goes on sending its image either way, so that a switch stays instant.
        previewButton = Button(this).apply {
            isAllCaps = false
            isFocusable = false
            visibility = View.GONE
            setOnClickListener { setPreviewsEnabled(!previewsEnabled) }
        }

        eventLog = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
        }

        // The panels end above the buttons that stay on top.
        val navHeight = dp(NAV_HEIGHT_DP)
        // The buttons come first, so that they are at hand without scrolling
        // when the phone lies on its side and the status is long.
        val controlsContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(captureRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(monitorButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(previewButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(shortcutButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(statusView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(eventLog, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        // The whole panel scrolls, because the status of several PCs does not
        // fit the height of a phone that lies on its side.
        controls = ScrollView(this).apply {
            isFocusable = false
            isFillViewport = true
            setPadding(pad, pad, pad, navHeight)
            addView(controlsContent, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        // The connections panel: a field to join a new PC, the joined PCs and
        // the history. rebuildConnections fills the list.
        addressField = EditText(this).apply {
            hint = "New PC, e.g. 192.168.1.10 or 192.168.1.10:${RemoteLog.DEFAULT_PORT}"
            // Not the URI keyboard, which makes a space hard to reach.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
            textSize = 14f
        }
        val joinButton = Button(this).apply {
            text = "Join"
            isAllCaps = false
            isFocusable = false
            setOnClickListener { joinFromField() }
        }
        val joinRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(addressField, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(joinButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
        connectionsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val connectionsScroll = ScrollView(this).apply {
            isFocusable = false
            addView(connectionsList)
        }
        connections = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(pad, pad, pad, navHeight)
            addView(joinRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(connectionsScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }

        // Always on top, so that a panel can be brought back by touch after
        // the image took the window. Touching the button of the panel that is
        // shown puts it away.
        val connectionsButton = overlayButton("Connections") {
            showPanel(if (panel == Panel.CONNECTIONS) Panel.NONE else Panel.CONNECTIONS)
        }
        val controlsButton = overlayButton("Controls") {
            showPanel(if (panel == Panel.CONTROLS) Panel.NONE else Panel.CONTROLS)
        }
        val panelButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(connectionsButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(controlsButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        // Always on top as well, so that the PC and its monitor can be
        // switched by touch while the image covers the window. The first is
        // shown only with more than one PC, the second only while the image
        // is on and the active PC has more than one monitor.
        switchButton = overlayButton("Switch PC") { Pcs.switchToNext("touch") }
        switchButton.visibility = View.GONE
        screenSwitchButton = overlayButton("Switch screen") { showNextMonitor() }
        screenSwitchButton.visibility = View.GONE
        val switchButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(switchButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(screenSwitchButton, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }

        // From the bottom up: the images, the transparent capture target, the
        // two panels and the buttons that stay on top. The padding from
        // fitsSystemWindows replaces a view's own padding, hence the wrapper.
        root = FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(imageLayer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(captureView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(controls, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(connections, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(panelButtons, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
            addView(switchButtons, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                    layoutImages()
                    logDisplay(right - left, bottom - top)
                }
            }
        }
        return root
    }

    /**
     * A button that stays on top of the image and the panels. It is compact,
     * so that four of them fit side by side on a phone held upright, and
     * see-through, because it covers a piece of the PC screen.
     */
    private fun overlayButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        isFocusable = false
        alpha = 0.7f
        textSize = 12f
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(8), paddingTop, dp(8), paddingBottom)
        setOnClickListener { onClick() }
    }

    // --- Panels ------------------------------------------------------------

    private fun showPanel(wanted: Panel) {
        panel = if (wanted == Panel.NONE && !imageEnabled) Panel.CONTROLS else wanted
        controls.visibility = if (panel == Panel.CONTROLS) View.VISIBLE else View.GONE
        connections.visibility = if (panel == Panel.CONNECTIONS) View.VISIBLE else View.GONE
        // The address field must not keep the focus, or the keyboard, behind a hidden panel.
        if (panel != Panel.CONNECTIONS) hideKeyboard()
        render()
    }

    /**
     * Fills the connections panel: the joined PCs, then the addresses of the
     * history that are not joined now. Called when either of them or the
     * active PC changed. The status texts are kept up to date by render.
     */
    private fun rebuildConnections() {
        connectionsList.removeAllViews()
        connectionRows.clear()

        connectionsList.addView(listHeading("Joined"))
        if (Pcs.list.isEmpty()) connectionsList.addView(listText("No PC. Join one from the history, or enter its address above."))
        for (pc in Pcs.list) {
            val status = listText(pcStatus(pc))
            connectionRows[pc] = status
            val row = listRow(status)
            // The active PC is the one being controlled already.
            if (pc !== Pcs.active) row.addView(listButton("Control") { Pcs.switchTo(pc, "touch") })
            if (pc !== Pcs.logPc) row.addView(listButton("Logs") { Pcs.sendLogsTo(pc) })
            row.addView(listButton("Leave") { Pcs.leave(pc) })
            connectionsList.addView(row)
            connectionsList.addView(pairingRow(pc))
        }

        val past = Pcs.history.filter { endpoint -> Pcs.list.none { it.endpoint == endpoint } }
        connectionsList.addView(listHeading("History"))
        if (past.isEmpty()) connectionsList.addView(listText("No other address yet."))
        for (endpoint in past) {
            val row = listRow(listText(endpoint.toString()))
            row.addView(listButton("Join") { Pcs.join(endpoint) })
            row.addView(listButton("Forget") { Pcs.forget(endpoint) })
            connectionsList.addView(row)
        }

        connectionsList.addView(listHeading("This app"))
        connectionsList.addView(listText("Conflux Mouse Probe v${ProbeApp.version}"))
    }

    /**
     * The row under a PC that pairs this phone with it: a field for the code
     * its receiver shows, and a button that forgets the pairing.
     */
    private fun pairingRow(pc: Pc): LinearLayout {
        val codeField = EditText(this).apply {
            hint = "Code from the receiver of PC ${pc.number}"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setSingleLine()
            textSize = 14f
            typeface = Typeface.MONOSPACE
        }
        CodeInput.attach(codeField)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(codeField, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(listButton("Pair") { pair(pc, codeField) })
            addView(
                listButton("Unpair") {
                    SecureLink.forget(pc.endpoint)
                    pairingResults[pc.endpoint] = "forgotten on this phone"
                    event("UI", "unpaired pc=${pc.number}")
                    render()
                },
            )
        }
    }

    /** Pairs with [pc], with the code in [codeField]. The code itself is never logged or shown again. */
    private fun pair(pc: Pc, codeField: EditText) {
        val typed = codeField.text.toString()
        hideKeyboard()
        pairingResults[pc.endpoint] = "pairing"
        render()
        thread(name = "pair pc=${pc.number}", isDaemon = true) {
            val result = SecureLink.pair(pc.endpoint, typed, SecureLink.PAIR_TIMEOUT_MS)
            runOnUiThread {
                pairingResults[pc.endpoint] = SecureLink.explain(result)
                // A code that did not work is left in the field to be corrected.
                if (result is SecureLink.PairResult.Paired) codeField.text.clear()
                render()
            }
        }
    }

    private fun listHeading(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(12), 0, dp(4))
    }

    private fun listText(text: String) = TextView(this).apply {
        this.text = text
        typeface = Typeface.MONOSPACE
        textSize = 13f
    }

    /** A row of the list: [text] takes the room the buttons added later leave. */
    private fun listRow(text: TextView) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(text, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun listButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        isFocusable = false
        setOnClickListener { onClick() }
    }

    // --- Image of the PC ---------------------------------------------------

    private fun setImageEnabled(enabled: Boolean) {
        imageEnabled = enabled
        getSharedPreferences(ProbeApp.PREFS, MODE_PRIVATE).edit()
            .putBoolean(ProbeApp.KEY_IMAGE_ENABLED, enabled)
            .apply()
        event("UI", "image ${if (enabled) "on" else "off"}")
        // Showing the views creates their surfaces, which starts the streams.
        imageLayer.visibility = if (enabled) View.VISIBLE else View.GONE
        // Over the image the panels are see-through, and they step aside at
        // first so that the screen of the PC is what appears.
        val background = if (enabled) 0xD0101418.toInt() else 0
        controls.setBackgroundColor(background)
        connections.setBackgroundColor(background)
        showPanel(if (enabled) Panel.NONE else panel)
        updateImages()
    }

    /**
     * Gives every joined PC a view for its image and removes the views of the
     * PCs that were left. The views of the PCs that stay are not touched, so
     * their streams go on. Called when the list of PCs changed.
     *
     * A TextureView keeps the last picture it got and can be resized and
     * stacked like any view. That is what lets the image of every PC stay on
     * while the PCs swap places.
     */
    private fun syncImageViews() {
        for (pc in imageViews.keys.filter { it !in Pcs.list }) {
            // Removing the view destroys its surface. Its listener drops the
            // surface if it is told at once, and otherwise this does.
            imageLayer.removeView(imageViews.remove(pc))
            imageNotes.remove(pc)
            imageSurfaces.remove(pc)?.release()
            imageRates.remove(pc)
            pc.video.onSizeChanged = null
        }
        for (pc in Pcs.list) {
            if (pc in imageViews) continue
            val picture = TextureView(this)
            picture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                    imageSurfaces[pc] = Surface(texture)
                    updateImages()
                }

                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}

                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    val surface = imageSurfaces.remove(pc)
                    updateImages()
                    surface?.release()
                    return true
                }

                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
            }
            pc.video.onSizeChanged = { layoutImages() }
            // Without it a PC that sends no image would leave an empty place,
            // and one that stopped would leave its last picture standing.
            val note = TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 12f
                setTextColor(0xFFE6EDF3.toInt())
                setBackgroundColor(0xFF1E2A38.toInt())
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            val view = FrameLayout(this).apply {
                addView(picture, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(note, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            imageViews[pc] = view
            imageNotes[pc] = note
            imageLayer.addView(view, FrameLayout.LayoutParams(1, 1))
        }
        layoutImages()
        orderImages()
        updateImages()
    }

    private fun setPreviewsEnabled(enabled: Boolean) {
        previewsEnabled = enabled
        getSharedPreferences(ProbeApp.PREFS, MODE_PRIVATE).edit()
            .putBoolean(ProbeApp.KEY_PREVIEWS_ENABLED, enabled)
            .apply()
        event("UI", "previews ${if (enabled) "on" else "off"}")
        layoutImages()
        render()
    }

    /** Starts or stops the stream of every PC according to what is wanted and possible. */
    private fun updateImages() {
        for (pc in Pcs.list) {
            val surface = imageSurfaces[pc]
            if (imageEnabled && surface != null) pc.video.show(surface, pc.monitor) else pc.video.hide()
        }
    }

    /** Moves on to the next monitor of the active PC, and from the last back to the first. */
    private fun showNextMonitor() {
        val pc = Pcs.active ?: return
        val count = pc.video.monitors.size
        if (count < 2) return
        Pcs.setMonitor(pc, (pc.video.shownMonitor + 1) % count)
        event("UI", "image pc=${pc.number} monitor=${pc.monitor + 1}/$count")
        updateImages()
    }

    /**
     * Places the images. The active PC fills the window while keeping the
     * proportions of its screen, and the others are small previews in a row
     * at the top.
     */
    private fun layoutImages() {
        val availableWidth = root.width - root.paddingLeft - root.paddingRight
        val availableHeight = root.height - root.paddingTop - root.paddingBottom
        if (availableWidth <= 0 || availableHeight <= 0) return
        val active = Pcs.active
        val previews = Pcs.list.size - 1
        val previewWidth = availableWidth / PREVIEW_FRACTION
        val gap = dp(4)
        var left = (availableWidth - previews * previewWidth - (previews - 1) * gap) / 2
        for (pc in Pcs.list) {
            val view = imageViews[pc] ?: continue
            // Until the decoder reports the size, assume the usual shape of a monitor.
            val known = pc.video.width > 0 && pc.video.height > 0
            val pictureWidth = if (known) pc.video.width else 16
            val pictureHeight = if (known) pc.video.height else 9
            val width: Int
            val height: Int
            val gravity: Int
            val margin: Int
            if (pc === active) {
                val scale = minOf(availableWidth.toFloat() / pictureWidth, availableHeight.toFloat() / pictureHeight)
                width = (pictureWidth * scale).roundToInt()
                height = (pictureHeight * scale).roundToInt()
                gravity = Gravity.CENTER
                margin = 0
            } else if (previewsEnabled) {
                width = previewWidth
                height = previewWidth * pictureHeight / pictureWidth
                gravity = Gravity.TOP or Gravity.START
                margin = left
                left += previewWidth + gap
            } else {
                // One pixel instead of hidden: a view that is not drawn takes
                // no pictures, and the stream of its PC would stall.
                width = 1
                height = 1
                gravity = Gravity.TOP or Gravity.START
                margin = 0
            }
            val params = view.layoutParams as FrameLayout.LayoutParams
            if (params.width != width || params.height != height || params.gravity != gravity ||
                params.leftMargin != margin
            ) {
                params.width = width
                params.height = height
                params.gravity = gravity
                params.leftMargin = margin
                view.layoutParams = params
            }
        }
    }

    /** Puts the previews on top of the image of the active PC. */
    private fun orderImages() {
        val active = Pcs.active
        for (pc in Pcs.list) {
            if (pc !== active) imageViews[pc]?.bringToFront()
        }
    }

    private fun imageStatus(pc: Pc): String {
        val video = pc.video
        val rate = imageRates[pc]
        return when {
            !imageEnabled -> "off"
            video.state == VideoLink.State.STREAMING -> String.format(
                Locale.ROOT, "%dx%d, %.0f fps, %.1f Mbit/s", video.width, video.height, rate?.fps ?: 0f, rate?.mbit ?: 0f,
            )
            else -> "connecting" + (video.lastError?.let { " ($it)" } ?: "")
        }
    }

    private companion object {
        const val REFRESH_MS = 100L
        const val MAX_RECENT_LINES = 200

        /** The window is this many times as wide as a preview. */
        const val PREVIEW_FRACTION = 4

        /** Room at the bottom of a panel for the buttons that stay on top. */
        const val NAV_HEIGHT_DP = 56
    }
}
