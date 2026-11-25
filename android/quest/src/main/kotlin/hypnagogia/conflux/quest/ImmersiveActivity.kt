package hypnagogia.conflux.quest

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import com.meta.spatial.core.Entity
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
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
import hypnagogia.conflux.shared.AudioLink
import hypnagogia.conflux.shared.InputProtocol
import hypnagogia.conflux.shared.KeyForwarder
import hypnagogia.conflux.shared.Pc
import hypnagogia.conflux.shared.Pcs
import hypnagogia.conflux.shared.RemoteLog
import hypnagogia.conflux.shared.VideoLink
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The immersive activity of the Quest client, built with Meta Spatial SDK.
 *
 * It puts three panels in space. Two monitor panels are video panels whose
 * surfaces the H.264 decoders of two [VideoLink]s write to directly: the main
 * one shows the chosen monitor of the active PC, the side one the next
 * monitor of that PC. The control panel holds plain Android views.
 *
 * There is no cable to the headset, so every step that can fail is logged to
 * the receiver, and what is not known yet is tried in more than one way.
 *
 * What the first test of v0.1.0 showed, and what the input below is built on:
 * a mouse connected to the headset sends its events to the window of the
 * activity, never to a panel, and they carry relative movement also without
 * pointer capture. A press on a panel with a controller or a hand moves the
 * focus to that panel, and the window of the activity is then refused capture.
 */
class ImmersiveActivity : AppSystemActivity() {

    /** A video panel that shows one monitor. */
    private class MonitorPanel(val name: String, val panelId: Int, val pose: Pose) {
        var entity: Entity? = null
        var surface: Surface? = null
        var heightM = MONITOR_HEIGHT_M
    }

    private val handler = Handler(Looper.getMainLooper())

    // The user sits at the origin and looks along +z. Heights are from the floor.
    private val mainPanel = MonitorPanel("main", R.id.monitor_panel, Pose(Vector3(0f, 1.3f, MONITOR_DISTANCE_M)))
    private val sidePanel = MonitorPanel("side", R.id.monitor_panel_2, poseAround(SIDE_ANGLE_DEGREES))

    /**
     * The image of the side panel. [Pcs] holds one image connection per PC,
     * so the second monitor of the active PC has a connection of its own here.
     */
    private var sideLink: VideoLink? = null
    private var sideLinkPc: Pc? = null

    private var controls: ControlPanel? = null

    /** Whether the sound of the active PC is played. Kept across starts of the app. */
    private var soundOn = true

    /** True while the mouse and the keyboard are for the PC. */
    private var inputOn = false

    /** Where pointer capture was last asked for: [ROUTE_PANEL] or [ROUTE_WINDOW]. */
    private var captureRoute = ROUTE_WINDOW
    private var pointerCaptured = false

    /** Capture through the window of the activity is wanted and waits for that window to have the focus. */
    private var capturePending = false
    private var windowTargetReady = false
    private var buttonState = 0

    /** When input was last turned off, on the clock of SystemClock.elapsedRealtime. */
    private var inputOffAt = 0L

    /** The release of the click that turned input on is not for the PC. */
    private var swallowRelease = false

    /** Movement without capture comes in fractions of a pixel; what is left of them is carried over. */
    private var carryX = 0f
    private var carryY = 0f

    private var capturedMoves = 0L
    private var forwardedMoves = 0L
    private var uncapturedMoves = 0L
    private var keysWindow = 0L
    private var keysPanel = 0L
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

        Pcs.onChanged = { showMonitors("pcs changed") }
        Pcs.onSwitched = { showMonitors("switch") }
        KeyForwarder.onScreenSwitch = { showNextMonitor("key") }
        soundOn = getSharedPreferences(QuestApp.PREFS, MODE_PRIVATE).getBoolean(KEY_SOUND, true)
        applySound("start")

        for (id in InputDevice.getDeviceIds()) {
            val device = InputDevice.getDevice(id) ?: continue
            RemoteLog.log("DEVICE", "present ${describe(device)}")
        }
        handler.post(refresh)
    }

    override fun registerPanels(): List<PanelRegistration> {
        step("registerPanels")
        return listOf(
            monitorRegistration(mainPanel),
            monitorRegistration(sidePanel),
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

    private fun monitorRegistration(panel: MonitorPanel) = VideoSurfacePanelRegistration(
        panel.panelId,
        // The first test showed the main thread here; the SDK does not promise it.
        surfaceConsumer = { _, surface ->
            val thread = Thread.currentThread().name
            handler.post { guarded("${panel.name} surface") { onMonitorSurface(panel, surface, thread) } }
        },
        settingsCreator = {
            step("${panel.name} panel settings asked")
            MediaPanelSettings(
                shape = QuadShapeOptions(width = MONITOR_WIDTH_M, height = MONITOR_HEIGHT_M),
                // The reference says a surface panel ignores this. It is set
                // to the size of a monitor in case it does not.
                display = PixelDisplayOptions(width = 1920, height = 1080),
                rendering = MediaPanelRenderOptions(),
            )
        },
    )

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
        for (panel in listOf(mainPanel, sidePanel)) {
            guarded("${panel.name} entity") {
                panel.entity = Entity.create(Panel(panel.panelId), Transform(panel.pose), Grabbable())
                // `forward` shows afterwards whether the turned panel faces the user.
                step(
                    "${panel.name} entity created size_m=${MONITOR_WIDTH_M}x$MONITOR_HEIGHT_M " +
                        "at=${panel.pose.t} forward=${panel.pose.forward()}",
                )
            }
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
        // The menu of the headset or its keyboard is open, so the mouse and
        // the keyboard are wanted there and not on the PC.
        if (state != SessionState.FOCUSED && inputOn) inputOff("session=$state")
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
            pc.audio.play(false)
        }
        closeSideLink()
        RemoteLog.log("LIFECYCLE", "destroy finishing=$isFinishing")
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        RemoteLog.log("FOCUS", "window=$hasFocus captured=$pointerCaptured input=$inputOn pending=$capturePending")
        if (hasFocus && inputOn && capturePending && !pointerCaptured) requestCapture("focus")
    }

    // --- The monitor panels ------------------------------------------------

    private fun onMonitorSurface(panel: MonitorPanel, surface: Surface, thread: String) {
        panel.surface = surface
        step("${panel.name} panel surface received valid=${surface.isValid} thread=\"$thread\"")
        showMonitors("${panel.name} surface")
    }

    /** Shows the chosen monitor of the active PC on the main panel and its next monitor on the side panel. */
    private fun showMonitors(reason: String) {
        val pc = Pcs.active
        // The sound follows the active PC as the picture does.
        applySound(reason)
        // The image connections of [Pcs] are for the main panel, and only the active PC streams.
        for (other in Pcs.list) {
            if (other === pc) continue
            other.video.onSizeChanged = null
            other.video.hide()
        }
        val surface = mainPanel.surface
        if (surface == null || pc == null) {
            step("main: nothing shown reason=\"$reason\" surface=${surface != null} pc=${pc?.number}")
        } else {
            pc.video.onSizeChanged = {
                onPictureSize(mainPanel, pc.video, "pc=${pc.number}")
                // Only now is it known how many monitors the PC has.
                showSide("main picture")
            }
            step("main: show pc=${pc.number} monitor_index=${pc.monitor} reason=\"$reason\" image=${pc.video.state}")
            pc.video.show(surface, pc.monitor)
        }
        showSide(reason)
    }

    private fun showSide(reason: String) {
        val pc = Pcs.active
        if (sideLinkPc !== pc) closeSideLink()
        val surface = sidePanel.surface
        if (surface == null || pc == null) return
        val count = pc.video.monitors.size
        if (count < 2) {
            // Also before the PC has listed its monitors; this is called again then.
            sideLink?.hide()
            return
        }
        val index = (pc.monitor.coerceIn(0, count - 1) + 1) % count
        val link = sideLink ?: VideoLink("pc=${pc.number} side", pc.endpoint).also { created ->
            sideLink = created
            sideLinkPc = pc
            created.onSizeChanged = { onPictureSize(sidePanel, created, "pc=${pc.number} side") }
            step("side: second image connection to pc=${pc.number} created")
        }
        if (link.state == VideoLink.State.OFF || link.shownMonitor != index) {
            step("side: show pc=${pc.number} monitor_index=$index of=$count reason=\"$reason\" image=${link.state}")
        }
        link.show(surface, index)
    }

    /** Plays the sound of the active PC, and of no other, while sound is on. */
    private fun applySound(reason: String) {
        for (pc in Pcs.list) {
            val play = soundOn && pc === Pcs.active
            if (play && pc.audio.state == AudioLink.State.OFF) {
                step("sound: play pc=${pc.number} reason=\"$reason\"")
            }
            pc.audio.play(play)
        }
    }

    private fun toggleSound() {
        soundOn = !soundOn
        getSharedPreferences(QuestApp.PREFS, MODE_PRIVATE).edit().putBoolean(KEY_SOUND, soundOn).apply()
        step("sound: ${if (soundOn) "on" else "off"} by=button")
        applySound("button")
        render()
    }

    private fun closeSideLink() {
        sideLink?.let {
            it.onSizeChanged = null
            it.close()
            step("side: image connection closed")
        }
        sideLink = null
        sideLinkPc = null
    }

    private fun showNextMonitor(by: String) {
        val pc = Pcs.active ?: return
        val count = pc.video.monitors.size
        if (count < 2) {
            step("next monitor asked by=$by, but the PC lists $count")
            return
        }
        // With two monitors this swaps the main panel and the side panel.
        Pcs.setMonitor(pc, (pc.video.shownMonitor + 1) % count)
        showMonitors("next monitor by=$by")
    }

    /** The decoder reported the size of the picture, so the panel takes its shape. */
    private fun onPictureSize(panel: MonitorPanel, link: VideoLink, label: String) {
        val width = link.width
        val height = link.height
        if (width <= 0 || height <= 0) return
        val heightM = MONITOR_WIDTH_M * height / width
        step("${panel.name}: picture $label size=${width}x$height panel_m=${MONITOR_WIDTH_M}x$heightM")
        // Only on a real change: if resizing makes the SDK hand out a new
        // surface, the stream starts again and reports its size once more.
        if (abs(heightM - panel.heightM) < 0.001f) return
        guarded("${panel.name} panel resize") {
            panel.heightM = heightM
            panel.entity?.setComponent(PanelDimensions(Vector2(MONITOR_WIDTH_M, heightM)))
            step("${panel.name}: panel resized to_m=${MONITOR_WIDTH_M}x$heightM")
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
        panel.panelInputButton.setOnClickListener { onInputButton(ROUTE_PANEL) }
        panel.windowInputButton.setOnClickListener { onInputButton(ROUTE_WINDOW) }
        panel.monitorButton.setOnClickListener { showNextMonitor("button") }
        panel.pcButton.setOnClickListener { Pcs.switchToNext("button") }
        panel.soundButton.setOnClickListener { toggleSound() }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                step(
                    "control panel attached density=${view.resources.displayMetrics.density} " +
                        "windowFocus=${view.hasWindowFocus()}",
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
                    "input=$inputOn captured=$pointerCaptured pending=$capturePending route=$captureRoute " +
                        "activityFocus=${hasWindowFocus()} panelFocus=${controls?.hasWindowFocus()} " +
                        "pcs=${Pcs.list.size} active=${Pcs.active?.number} " +
                        "image=${Pcs.active?.video?.state} pictures=${Pcs.active?.video?.pictures?.get()} " +
                        "side_image=${sideLink?.state} side_pictures=${sideLink?.pictures?.get()} " +
                        "sound=$soundOn audio=${Pcs.active?.audio?.state} " +
                        "cap_moves=$capturedMoves forwarded_moves=$forwardedMoves uncap_moves=$uncapturedMoves " +
                        "keys_window=$keysWindow keys_panel=$keysPanel dropped_log_lines=${RemoteLog.droppedLines.get()}",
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
            text.append("    main:  ").append(describe(pc.video)).append('\n')
            if (pc === sideLinkPc) sideLink?.let { text.append("    side:  ").append(describe(it)).append('\n') }
            text.append("    sound: ").append(pc.audio.state)
            if (pc.audio.sampleRate > 0) text.append("  ").append(pc.audio.sampleRate).append(" Hz")
            pc.audio.lastError?.let { text.append("  ").append(it) }
            text.append('\n')
        }
        text.append("input to the PC: ")
        text.append(
            when {
                !inputOn -> "OFF. Click the left mouse button to turn it on."
                pointerCaptured -> "ON, mouse captured through the $captureRoute. Ctrl+Alt+F3 turns it off."
                else -> "ON, mouse not captured. Ctrl+Alt+F3 turns it off."
            },
        )
        text.append('\n').append("last event: ").append(lastEvent)
        panel.status.text = text
        // While input is on, either button turns it off, whichever way it came on.
        panel.panelInputButton.text = if (inputOn) "Input off" else "Input: this panel"
        panel.windowInputButton.text = if (inputOn) "Input off" else "Input: app window"
        panel.soundButton.text = if (soundOn) "Sound: on" else "Sound: off"
    }

    private fun describe(link: VideoLink): String = buildString {
        append(link.state)
        if (link.width > 0) append("  ").append(link.width).append('x').append(link.height)
        if (link.monitors.isNotEmpty()) {
            append("  monitor ").append(link.shownMonitor + 1).append('/').append(link.monitors.size)
        }
        append("  pictures ").append(link.pictures.get())
        link.lastError?.let { append("  ").append(it) }
    }

    // --- Input -------------------------------------------------------------

    private fun toggleInput(route: String, by: String) {
        if (inputOn) inputOff("user by=$by") else inputOn(route, by)
    }

    /**
     * A press on one of the input buttons of the control panel. The press
     * moves the focus to the panel first, which ends a capture through the
     * window and with it the input. The click that follows must not turn the
     * input on again.
     */
    private fun onInputButton(route: String) {
        if (!inputOn && SystemClock.elapsedRealtime() - inputOffAt < BUTTON_AFTER_OFF_MS) {
            RemoteLog.log("CAPTURE", "button ignored, its press has just turned the input off")
            return
        }
        toggleInput(route, "button")
    }

    /**
     * Sends the mouse and the keys to the PC from now on, and asks for
     * pointer capture through [route]. Until capture is granted, and when it
     * never is, the movement the mouse reports without capture is sent.
     */
    private fun inputOn(route: String, by: String) {
        inputOn = true
        captureRoute = route
        carryX = 0f
        carryY = 0f
        KeyForwarder.capturing = true
        RemoteLog.log("CAPTURE", "input on route=$route by=\"$by\"")
        requestCapture(by)
    }

    private fun requestCapture(by: String) {
        // The window of the activity is refused capture while a panel holds
        // the focus, which is the case right after a press on a panel. The
        // request is made when the focus is back.
        if (captureRoute == ROUTE_WINDOW && !hasWindowFocus()) {
            capturePending = true
            RemoteLog.log("CAPTURE", "deferred route=window by=\"$by\" until the window of the activity has the focus")
            return
        }
        capturePending = false
        val target = captureTarget(captureRoute)
        guarded("capture request") {
            val focused = target?.requestFocus()
            RemoteLog.log(
                "CAPTURE",
                "request route=$captureRoute by=\"$by\" target=${target?.javaClass?.simpleName} viewFocus=$focused " +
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
        inputOffAt = SystemClock.elapsedRealtime()
        capturePending = false
        swallowRelease = false
        KeyForwarder.capturing = false
        // The PC will not see the release of what is held now.
        Pcs.releaseAll()
        handler.removeCallbacks(captureCheck)
        RemoteLog.log("CAPTURE", "input off reason=\"$reason\" captured=$pointerCaptured")
        lastEvent = "input off: $reason"
        if (pointerCaptured) guarded("capture release") { captureTarget(captureRoute)?.releasePointerCapture() }
    }

    /** A refused capture has no callback, so its absence is logged after a while. */
    private val captureCheck = Runnable {
        if (inputOn && !pointerCaptured) {
            RemoteLog.log(
                "CAPTURE",
                "not granted route=$captureRoute after_ms=$CAPTURE_ANSWER_MS, the mouse is forwarded uncaptured",
            )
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
            sendScroll(e)
        } else if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            sendButton(e)
        }
        RemoteLog.log("CAP", "${describe(e)} route=$route")
        if (!isMove) lastEvent = "CAP ${MotionEvent.actionToString(action)} through the $route"
        return true
    }

    /**
     * A pointer event in the window of the activity. Those of a mouse are
     * for the PC while input is on, and a left click turns input on. The
     * rest is logged only. Returns whether the event was taken.
     */
    private fun onWindowPointerEvent(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_MOUSE)) {
            onUncapturedEvent(e, ROUTE_WINDOW)
            return false
        }
        if (inputOn) {
            forwardUncaptured(e)
            return true
        }
        onUncapturedEvent(e, ROUTE_WINDOW)
        if (e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS && e.actionButton == MotionEvent.BUTTON_PRIMARY) {
            // The click itself is not for the PC, and neither is its release.
            swallowRelease = true
            inputOn(ROUTE_WINDOW, "mouse click")
            return true
        }
        return false
    }

    /**
     * Sends a mouse event that arrived without pointer capture. Its relative
     * axes carry the movement, and they go on doing so when the cursor of the
     * headset has reached an edge, so this works as captured movement does.
     */
    private fun forwardUncaptured(e: MotionEvent) {
        buttonState = e.buttonState
        val action = e.actionMasked
        when (action) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE -> {
                var dx = e.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                var dy = e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                for (i in 0 until e.historySize) {
                    dx += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, i)
                    dy += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, i)
                }
                carryX += dx
                carryY += dy
                val wholeX = carryX.toInt()
                val wholeY = carryY.toInt()
                carryX -= wholeX
                carryY -= wholeY
                Pcs.active?.input?.move(wholeX, wholeY)
                // Of the movement every twentieth event is logged.
                if (forwardedMoves++ % 20 == 0L) RemoteLog.log("UNCAP", "${describe(e)} via=window forwarded=true")
            }
            MotionEvent.ACTION_SCROLL -> {
                sendScroll(e)
                RemoteLog.log("UNCAP", "${describe(e)} via=window forwarded=true")
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                val startedInput = swallowRelease && action == MotionEvent.ACTION_BUTTON_RELEASE &&
                    e.actionButton == MotionEvent.BUTTON_PRIMARY
                if (startedInput) swallowRelease = false else sendButton(e)
                RemoteLog.log("UNCAP", "${describe(e)} via=window forwarded=${!startedInput}")
                lastEvent = "mouse ${MotionEvent.actionToString(action)} without capture"
            }
            // ACTION_DOWN, ACTION_UP and the hover enter and exit repeat what the above say.
            else -> {}
        }
    }

    private fun sendScroll(e: MotionEvent) {
        Pcs.active?.input?.scroll(
            (e.getAxisValue(MotionEvent.AXIS_VSCROLL) * InputProtocol.WHEEL_STEP).roundToInt(),
            (e.getAxisValue(MotionEvent.AXIS_HSCROLL) * InputProtocol.WHEEL_STEP).roundToInt(),
        )
    }

    /** ACTION_DOWN and ACTION_UP are not sent for every button change, the button actions are. */
    private fun sendButton(e: MotionEvent) {
        wireButton(e.actionButton)?.let {
            Pcs.active?.input?.button(it, pressed = e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS)
        }
    }

    /**
     * A pointer event that is not for the PC, from a mouse or from what the
     * SDK turns a controller or a hand into. Logged only, and of the movement
     * every twentieth event.
     */
    private fun onUncapturedEvent(e: MotionEvent, via: String) {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE) {
            if (uncapturedMoves++ % 20 != 0L) return
        }
        RemoteLog.log("UNCAP", "${describe(e)} via=$via")
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        onWindowPointerEvent(event) || super.dispatchGenericMotionEvent(event)

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        onWindowPointerEvent(event) || super.dispatchTouchEvent(event)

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
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
            if (via == ROUTE_PANEL) keysPanel++ else keysWindow++
        }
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

        /** The key of the setting that says whether sound is played. */
        const val KEY_SOUND = "sound_on"

        // 16:9, about the size of a 73-inch screen.
        const val MONITOR_WIDTH_M = 1.6f
        const val MONITOR_HEIGHT_M = 0.9f
        const val MONITOR_DISTANCE_M = 1.6f
        const val MONITOR_CENTRE_HEIGHT_M = 1.3f

        // The side panel stands to the right, turned to the user, with its
        // edge next to that of the main panel.
        const val SIDE_ANGLE_DEGREES = 55f

        const val CONTROL_WIDTH_M = 0.8f
        const val CONTROL_HEIGHT_M = 0.5f
        const val CONTROL_WIDTH_DP = 800f
        const val CONTROL_HEIGHT_DP = 500f

        const val REFRESH_MS = 500L
        const val CAPTURE_ANSWER_MS = 1_000L
        const val BUTTON_AFTER_OFF_MS = 1_000L

        /**
         * The place of a panel that stands [degrees] to the right of straight
         * ahead, at the distance of the main panel, and faces the origin.
         *
         * A panel without rotation, straight ahead, faces the user, and its
         * +z axis points away from them. Turned by the angle around the
         * vertical axis, that axis points from the user to the new place.
         */
        fun poseAround(degrees: Float): Pose {
            val angle = Math.toRadians(degrees.toDouble())
            val x = (MONITOR_DISTANCE_M * sin(angle)).toFloat()
            val z = (MONITOR_DISTANCE_M * cos(angle)).toFloat()
            val half = atan2(x, z) / 2
            return Pose(Vector3(x, MONITOR_CENTRE_HEIGHT_M, z), Quaternion(cos(half), 0f, sin(half), 0f))
        }
    }
}
