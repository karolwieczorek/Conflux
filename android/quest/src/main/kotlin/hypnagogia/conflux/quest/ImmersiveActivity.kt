package hypnagogia.conflux.quest

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.SpatialFeature
import com.meta.spatial.core.Vector2
import com.meta.spatial.core.Vector3
import com.meta.spatial.okhttp3.OkHttpAssetFetcher
import com.meta.spatial.runtime.NetworkedAssetLoader
import com.meta.spatial.runtime.ReferenceSpace
import com.meta.spatial.runtime.SessionState
import com.meta.spatial.toolkit.AppSystemActivity
import com.meta.spatial.toolkit.DpDisplayOptions
import com.meta.spatial.toolkit.Grabbable
import com.meta.spatial.toolkit.MediaPanelRenderOptions
import com.meta.spatial.toolkit.MediaPanelSettings
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelDimensions
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.PixelDisplayOptions
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.UIPanelSettings
import com.meta.spatial.toolkit.VideoSurfacePanelRegistration
import com.meta.spatial.toolkit.ViewPanelRegistration
import com.meta.spatial.vr.VRFeature
import hypnagogia.conflux.shared.InputProtocol
import hypnagogia.conflux.shared.KeyForwarder
import hypnagogia.conflux.shared.Pc
import hypnagogia.conflux.shared.Pcs
import hypnagogia.conflux.shared.RemoteLog
import hypnagogia.conflux.shared.VideoLink
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The immersive activity of the Quest client, built with Meta Spatial SDK.
 *
 * It puts two panels in space. The monitor panel is a video panel whose
 * surface the H.264 decoder of [VideoLink] writes to directly. The control
 * panel holds plain Android views.
 *
 * Nothing here was run on a headset when it was written, and there is no
 * cable to the headset. So every step that can fail is logged to the receiver,
 * and what is not known yet is tried in more than one way: input can be taken
 * through the control panel or through the window of the activity, and keys
 * and pointer events are logged from both.
 */
class ImmersiveActivity : AppSystemActivity() {

    private val handler = Handler(Looper.getMainLooper())

    private var monitorEntity: Entity? = null
    private var monitorSurface: Surface? = null
    private var monitorHeightM = MONITOR_HEIGHT_M

    private var controls: ControlPanel? = null

    /** True while the keyboard is for the PC, and the mouse too once capture is granted. */
    private var inputOn = false

    /** Where pointer capture was last asked for: [ROUTE_PANEL] or [ROUTE_WINDOW]. */
    private var captureRoute = ROUTE_PANEL
    private var pointerCaptured = false
    private var windowTargetReady = false
    private var buttonState = 0

    private var capturedMoves = 0L
    private var uncapturedMoves = 0L
    private var lastEvent = "none"
    private var ticks = 0

    // --- Start-up, in the order Spatial SDK calls it -----------------------

    override fun registerFeatures(): List<SpatialFeature> {
        step("registerFeatures")
        return listOf(VRFeature(this))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // A crash inside the SDK may be a native one, which leaves no CRASH
        // lines. The last of these steps in the log then shows where it was.
        step("onCreate before the SDK")
        super.onCreate(savedInstanceState)
        step("onCreate after the SDK")

        // The client loads nothing from the network through the SDK. Every
        // sample of the SDK makes this call in onCreate all the same, and no
        // document says what happens without it.
        guarded("asset loader") {
            NetworkedAssetLoader.init(File(applicationContext.cacheDir.canonicalPath), OkHttpAssetFetcher())
            step("asset loader set up")
        }

        Pcs.onChanged = { showMonitor("pcs changed") }
        Pcs.onSwitched = { showMonitor("switch") }
        KeyForwarder.onScreenSwitch = { showNextMonitor("key") }

        for (id in InputDevice.getDeviceIds()) {
            val device = InputDevice.getDevice(id) ?: continue
            RemoteLog.log("DEVICE", "present ${describe(device)}")
        }
        handler.post(refresh)
    }

    override fun registerPanels(): List<PanelRegistration> {
        step("registerPanels")
        return listOf(
            VideoSurfacePanelRegistration(
                R.id.monitor_panel,
                // The SDK does not say on which thread it calls this.
                surfaceConsumer = { _, surface ->
                    val thread = Thread.currentThread().name
                    handler.post { guarded("monitor surface") { onMonitorSurface(surface, thread) } }
                },
                settingsCreator = {
                    step("monitor panel settings asked")
                    MediaPanelSettings(
                        shape = QuadShapeOptions(width = MONITOR_WIDTH_M, height = MONITOR_HEIGHT_M),
                        // The samples say a surface panel ignores this. It is
                        // set to the size of the monitor in case it does not.
                        display = PixelDisplayOptions(width = 1920, height = 1080),
                        rendering = MediaPanelRenderOptions(),
                    )
                },
            ),
            ViewPanelRegistration(
                R.id.control_panel,
                { _, context ->
                    step("control panel view asked thread=\"${Thread.currentThread().name}\"")
                    buildControls(ControlPanel(context))
                },
                {
                    UIPanelSettings(
                        shape = QuadShapeOptions(width = CONTROL_WIDTH_M, height = CONTROL_HEIGHT_M),
                        display = DpDisplayOptions(width = CONTROL_WIDTH_DP, height = CONTROL_HEIGHT_DP),
                    )
                },
            ),
        )
    }

    override fun onSceneReady() {
        super.onSceneReady()
        step("onSceneReady")
        guarded("scene setup") {
            scene.setReferenceSpace(ReferenceSpace.LOCAL_FLOOR)
            scene.setLightingEnvironment(
                ambientColor = Vector3(1f),
                sunColor = Vector3(0f, 0f, 0f),
                sunDirection = -Vector3(1f, 3f, 2f),
            )
            // The room stays visible, and with it the keyboard and the mouse.
            scene.enablePassthrough(true)
            step("scene set up, passthrough asked for")
        }
        // The user sits at the origin and looks along +z. Heights are from the floor.
        guarded("monitor entity") {
            monitorEntity = Entity.create(
                Panel(R.id.monitor_panel),
                Transform(Pose(Vector3(0f, 1.3f, 1.6f))),
                Grabbable(),
            )
            step("monitor entity created size_m=${MONITOR_WIDTH_M}x$MONITOR_HEIGHT_M")
        }
        guarded("control entity") {
            Entity.create(
                Panel(R.id.control_panel),
                Transform(Pose(Vector3(0f, 0.6f, 1.3f))),
                Grabbable(),
            )
            step("control entity created size_m=${CONTROL_WIDTH_M}x$CONTROL_HEIGHT_M")
        }
    }

    override fun onSessionStateChanged(state: SessionState) {
        super.onSessionStateChanged(state)
        RemoteLog.log("LIFECYCLE", "session=$state")
    }

    override fun onResume() {
        super.onResume()
        RemoteLog.log("LIFECYCLE", "resume")
    }

    override fun onPause() {
        super.onPause()
        RemoteLog.log("LIFECYCLE", "pause")
    }

    override fun onStop() {
        super.onStop()
        RemoteLog.log("LIFECYCLE", "stop")
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        handler.removeCallbacks(captureCheck)
        Pcs.onChanged = null
        Pcs.onSwitched = null
        KeyForwarder.onScreenSwitch = null
        KeyForwarder.capturing = false
        Pcs.releaseAll()
        for (pc in Pcs.list) {
            pc.video.onSizeChanged = null
            pc.video.hide()
        }
        RemoteLog.log("LIFECYCLE", "destroy finishing=$isFinishing")
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        RemoteLog.log("FOCUS", "window=$hasFocus captured=$pointerCaptured input=$inputOn")
    }

    // --- The monitor panel -------------------------------------------------

    private fun onMonitorSurface(surface: Surface, thread: String) {
        monitorSurface = surface
        step("monitor panel surface received valid=${surface.isValid} thread=\"$thread\"")
        showMonitor("surface")
    }

    /** Shows the chosen monitor of the active PC on the monitor panel. */
    private fun showMonitor(reason: String) {
        val surface = monitorSurface
        val pc = Pcs.active
        if (surface == null || pc == null) {
            step("nothing shown reason=$reason surface=${surface != null} pc=${pc?.number}")
            return
        }
        // One video panel exists so far, so only the active PC streams.
        for (other in Pcs.list) {
            if (other === pc) continue
            other.video.onSizeChanged = null
            other.video.hide()
        }
        pc.video.onSizeChanged = { onPictureSize(pc) }
        step("show pc=${pc.number} monitor_index=${pc.monitor} reason=$reason image=${pc.video.state}")
        pc.video.show(surface, pc.monitor)
    }

    private fun showNextMonitor(by: String) {
        val pc = Pcs.active ?: return
        val count = pc.video.monitors.size
        if (count < 2) {
            step("next monitor asked by=$by, but the PC lists $count")
            return
        }
        Pcs.setMonitor(pc, (pc.video.shownMonitor + 1) % count)
        showMonitor("next monitor by=$by")
    }

    /** The decoder reported the size of the picture, so the panel takes its shape. */
    private fun onPictureSize(pc: Pc) {
        val width = pc.video.width
        val height = pc.video.height
        if (width <= 0 || height <= 0) return
        val heightM = MONITOR_WIDTH_M * height / width
        step("picture pc=${pc.number} size=${width}x$height panel_m=${MONITOR_WIDTH_M}x$heightM")
        // Only on a real change: if resizing makes the SDK hand out a new
        // surface, the stream starts again and reports its size once more.
        if (abs(heightM - monitorHeightM) < 0.001f) return
        guarded("panel resize") {
            monitorHeightM = heightM
            monitorEntity?.setComponent(PanelDimensions(Vector2(MONITOR_WIDTH_M, heightM)))
            step("monitor panel resized to_m=${MONITOR_WIDTH_M}x$heightM")
        }
    }

    // --- The control panel -------------------------------------------------

    private fun buildControls(panel: ControlPanel): View {
        controls = panel
        panel.onKey = { onKey(it, ROUTE_PANEL) }
        panel.onPointer = { onUncapturedEvent(it, ROUTE_PANEL) }
        panel.captureView.captureListener = { onCaptureChanged(it, ROUTE_PANEL) }
        panel.captureView.eventListener = { onCapturedEvent(it, ROUTE_PANEL) }
        panel.joinButton.setOnClickListener { guarded("join") { joinFromField(panel) } }
        panel.panelInputButton.setOnClickListener { toggleInput(ROUTE_PANEL, "button") }
        panel.windowInputButton.setOnClickListener { toggleInput(ROUTE_WINDOW, "button") }
        panel.monitorButton.setOnClickListener { showNextMonitor("button") }
        panel.pcButton.setOnClickListener { Pcs.switchToNext("button") }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                step(
                    "control panel attached size_px=${view.width}x${view.height} " +
                        "density=${view.resources.displayMetrics.density} windowFocus=${view.hasWindowFocus()}",
                )
            }

            override fun onViewDetachedFromWindow(view: View) = step("control panel detached")
        })
        panel.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            RemoteLog.log("FOCUS", "panel=$focused captured=$pointerCaptured input=$inputOn")
        }
        render()
        return panel
    }

    private fun joinFromField(panel: ControlPanel) {
        val targets = RemoteLog.parseEndpoints(panel.address.text.toString())
        if (targets == null) {
            panel.address.error = "Enter an address as host or host:port"
            return
        }
        panel.address.text.clear()
        for (target in targets) Pcs.join(target)
    }

    private val refresh = object : Runnable {
        override fun run() {
            render()
            // Every five seconds the state goes to the log as well, so that a
            // test leaves a trace even when nothing is pressed.
            if (++ticks % 10 == 0) {
                RemoteLog.log(
                    "STATE",
                    "input=$inputOn captured=$pointerCaptured route=$captureRoute " +
                        "activityFocus=${hasWindowFocus()} panelFocus=${controls?.hasWindowFocus()} " +
                        "pcs=${Pcs.list.size} active=${Pcs.active?.number} " +
                        "image=${Pcs.active?.video?.state} pictures=${Pcs.active?.video?.pictures?.get()} " +
                        "cap_moves=$capturedMoves uncap_moves=$uncapturedMoves dropped_log_lines=${RemoteLog.droppedLines.get()}",
                )
            }
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    private fun render() {
        val panel = controls ?: return
        val text = StringBuilder()
        text.append("Conflux Quest v").append(QuestApp.version)
        text.append("   logs: ").append(RemoteLog.state).append(' ').append(RemoteLog.endpoint ?: "-").append('\n')
        if (Pcs.list.isEmpty()) text.append("No PC joined. Type an address below and press Join.\n")
        for (pc in Pcs.list) {
            // The marked PC is the active one: it gets the input and is shown.
            text.append(if (pc === Pcs.active) "> " else "  ")
            text.append("PC ").append(pc.number).append("  ").append(pc.endpoint).append('\n')
            text.append("    input: ").append(pc.input.state)
            if (pc.input.roundTripMs >= 0) text.append("  ").append("%.1f".format(pc.input.roundTripMs)).append(" ms")
            pc.input.lastError?.let { text.append("  ").append(it) }
            text.append('\n')
            text.append("    image: ").append(pc.video.state)
            if (pc.video.width > 0) text.append("  ").append(pc.video.width).append('x').append(pc.video.height)
            if (pc.video.monitors.isNotEmpty()) {
                text.append("  monitor ").append(pc.video.shownMonitor + 1).append('/').append(pc.video.monitors.size)
            }
            text.append("  pictures ").append(pc.video.pictures.get())
            pc.video.lastError?.let { text.append("  ").append(it) }
            text.append('\n')
        }
        text.append("input to the PC: ")
        text.append(
            when {
                !inputOn -> "off"
                pointerCaptured -> "keys and mouse (capture through the $captureRoute)"
                else -> "keys only (no pointer capture through the $captureRoute)"
            },
        )
        text.append('\n').append("last event: ").append(lastEvent)
        panel.status.text = text
    }

    // --- Input -------------------------------------------------------------

    private fun toggleInput(route: String, by: String) {
        if (inputOn) inputOff("user by=$by") else inputOn(route, by)
    }

    /**
     * Sends the keys to the PC from now on and asks for pointer capture
     * through [route]. Whether an immersive app is granted capture, and
     * through which window, is what the first test has to show. Keys are
     * forwarded even when it is not.
     */
    private fun inputOn(route: String, by: String) {
        inputOn = true
        captureRoute = route
        KeyForwarder.capturing = true
        val target = captureTarget(route)
        guarded("capture request") {
            val focused = target?.requestFocus()
            RemoteLog.log(
                "CAPTURE",
                "request route=$route by=$by target=${target?.javaClass?.simpleName} viewFocus=$focused " +
                    "attached=${target?.isAttachedToWindow} targetWindowFocus=${target?.hasWindowFocus()} " +
                    "activityWindowFocus=${hasWindowFocus()}",
            )
            target?.requestPointerCapture()
        }
        handler.removeCallbacks(captureCheck)
        handler.postDelayed(captureCheck, CAPTURE_ANSWER_MS)
    }

    private fun inputOff(reason: String) {
        inputOn = false
        KeyForwarder.capturing = false
        // The PC will not see the release of what is held now.
        Pcs.releaseAll()
        handler.removeCallbacks(captureCheck)
        RemoteLog.log("CAPTURE", "input off reason=\"$reason\" captured=$pointerCaptured")
        if (pointerCaptured) guarded("capture release") { captureTarget(captureRoute)?.releasePointerCapture() }
    }

    /** A refused capture has no callback, so its absence is logged after a while. */
    private val captureCheck = Runnable {
        if (inputOn && !pointerCaptured) {
            RemoteLog.log("CAPTURE", "not granted route=$captureRoute after_ms=$CAPTURE_ANSWER_MS keys stay forwarded")
        }
    }

    private fun captureTarget(route: String): View? {
        if (route == ROUTE_PANEL) return controls?.captureView
        // The window of the activity itself. Its top view is made focusable,
        // because captured events go to the view that holds the focus.
        val decor = window.decorView
        if (!windowTargetReady) {
            windowTargetReady = true
            decor.isFocusable = true
            decor.isFocusableInTouchMode = true
            decor.setOnCapturedPointerListener { _, event -> onCapturedEvent(event, ROUTE_WINDOW) }
        }
        return decor
    }

    /** Capture of the window of the activity changed. */
    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        onCaptureChanged(hasCapture, ROUTE_WINDOW)
    }

    private fun onCaptureChanged(hasCapture: Boolean, route: String) {
        pointerCaptured = hasCapture
        handler.removeCallbacks(captureCheck)
        // heldButtons shows whether the system released the buttons before capture ended.
        RemoteLog.log(
            "CAPTURE",
            "state=${if (hasCapture) "on" else "off"} route=$route heldButtons=0x${hex(buttonState)} " +
                "input=$inputOn activityWindowFocus=${hasWindowFocus()}",
        )
        lastEvent = "CAPTURE ${if (hasCapture) "on" else "off"} through the $route"
        if (!hasCapture) {
            buttonState = 0
            // Capture taken away by the system, for example by the Windows
            // key, ends the input as a whole, as it does in the phone app.
            if (inputOn) inputOff("capture ended")
        }
    }

    private fun onCapturedEvent(e: MotionEvent, route: String): Boolean {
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
            capturedMoves++
            input?.move(dx.roundToInt(), dy.roundToInt())
        } else if (action == MotionEvent.ACTION_SCROLL) {
            input?.scroll(
                (e.getAxisValue(MotionEvent.AXIS_VSCROLL) * InputProtocol.WHEEL_STEP).roundToInt(),
                (e.getAxisValue(MotionEvent.AXIS_HSCROLL) * InputProtocol.WHEEL_STEP).roundToInt(),
            )
        } else if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            // ACTION_DOWN and ACTION_UP are not sent for every button change, these are.
            wireButton(e.actionButton)?.let {
                input?.button(it, pressed = action == MotionEvent.ACTION_BUTTON_PRESS)
            }
        }
        RemoteLog.log("CAP", "${describe(e)} route=$route")
        if (!isMove) lastEvent = "CAP ${MotionEvent.actionToString(action)} through the $route"
        return true
    }

    /**
     * Pointer events without capture, from a mouse or from whatever the SDK
     * turns a controller or a hand into. Logged only: the first test has to
     * show what arrives here. Of the movement every twentieth event is logged.
     */
    private fun onUncapturedEvent(e: MotionEvent, via: String) {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE) {
            if (uncapturedMoves++ % 20 != 0L) return
        }
        RemoteLog.log("UNCAP", "${describe(e)} via=$via")
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        onUncapturedEvent(event, ROUTE_WINDOW)
        return super.dispatchGenericMotionEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        onUncapturedEvent(event, ROUTE_WINDOW)
        return super.dispatchTouchEvent(event)
    }

    /** Captured relative movement that no view took ends up here. */
    override fun dispatchTrackballEvent(event: MotionEvent): Boolean {
        if (pointerCaptured && event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            return onCapturedEvent(event, "$ROUTE_WINDOW-trackball")
        }
        onUncapturedEvent(event, "$ROUTE_WINDOW-trackball")
        return super.dispatchTrackballEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        onKey(event, ROUTE_WINDOW) || super.dispatchKeyEvent(event)

    /**
     * A key event from the window of the activity or from the control panel.
     * [KeyForwarder] sends it to the PC while input is on, and logs it without
     * saying which character it types. Returns whether the key was taken.
     */
    private fun onKey(e: KeyEvent, via: String): Boolean {
        // Ctrl+Alt+F3 belongs to this app and reaches no PC. It works without
        // the mouse, which cannot press a button while it is captured.
        if (e.keyCode == KeyEvent.KEYCODE_F3 && e.isCtrlPressed && e.isAltPressed) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                RemoteLog.log("KEY", "act=DOWN code=KEYCODE_F3 command=toggle-input via=$via t=${e.eventTime}")
                toggleInput(if (inputOn) captureRoute else via, "key")
            }
            return true
        }
        val result = KeyForwarder.handle(e, via)
        if (e.repeatCount == 0) lastEvent = "KEY ${result.description.substringBefore(" src=")} via=$via"
        return result.consumed
    }

    // --- Helpers -----------------------------------------------------------

    private fun step(message: String) = RemoteLog.log("QUEST", message)

    /** Runs [block] and logs an exception instead of letting it end the app, so that a test goes on. */
    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            val where = e.stackTrace.take(6).joinToString(" < ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
            RemoteLog.log("ERROR", "$what failed: ${e.javaClass.name}: ${e.message} at $where")
            lastEvent = "ERROR $what: ${e.javaClass.simpleName}"
        }
    }

    private fun wireButton(actionButton: Int): Int? = when (actionButton) {
        MotionEvent.BUTTON_PRIMARY -> InputProtocol.BUTTON_LEFT
        MotionEvent.BUTTON_SECONDARY -> InputProtocol.BUTTON_RIGHT
        MotionEvent.BUTTON_TERTIARY -> InputProtocol.BUTTON_MIDDLE
        MotionEvent.BUTTON_BACK -> InputProtocol.BUTTON_BACK
        MotionEvent.BUTTON_FORWARD -> InputProtocol.BUTTON_FORWARD
        else -> null
    }

    private fun describe(device: InputDevice): String =
        "id=${device.id} name=\"${device.name}\" vid=0x${hex(device.vendorId)} " +
            "pid=0x${hex(device.productId)} sources=0x${hex(device.sources)} external=${device.isExternal}"

    // The same fields as in the phone app, so that the logs of both read alike.
    private fun describe(e: MotionEvent): String = buildString(160) {
        append("act=").append(MotionEvent.actionToString(e.actionMasked))
        append(" src=0x").append(hex(e.source))
        append(" dev=").append(e.deviceId)
        append(" tool=").append(e.getToolType(0))
        append(" t=").append(e.eventTime)
        append(" tn=").append(e.eventTimeNanos)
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

    private fun hex(value: Int): String = Integer.toHexString(value)

    private companion object {
        const val ROUTE_PANEL = "panel"
        const val ROUTE_WINDOW = "window"

        // 16:9, about the size of a 73-inch screen, 1.6 m from the user.
        const val MONITOR_WIDTH_M = 1.6f
        const val MONITOR_HEIGHT_M = 0.9f

        const val CONTROL_WIDTH_M = 0.8f
        const val CONTROL_HEIGHT_M = 0.5f
        const val CONTROL_WIDTH_DP = 800f
        const val CONTROL_HEIGHT_DP = 500f

        const val REFRESH_MS = 500L
        const val CAPTURE_ANSWER_MS = 1_000L
    }
}
