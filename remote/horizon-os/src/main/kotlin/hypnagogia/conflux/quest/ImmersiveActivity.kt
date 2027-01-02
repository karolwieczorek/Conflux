package hypnagogia.conflux.quest

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.app.AppOpsManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import com.meta.spatial.core.Color4
import com.meta.spatial.core.Entity
import com.meta.spatial.core.PerformanceLevel
import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.SpatialFeature
import com.meta.spatial.core.SpatialSDKExperimentalAPI
import com.meta.spatial.core.Vector2
import com.meta.spatial.core.Vector3
import com.meta.spatial.okhttp3.OkHttpAssetFetcher
import com.meta.spatial.runtime.NetworkedAssetLoader
import com.meta.spatial.runtime.PanelSceneObject
import com.meta.spatial.runtime.ReferenceSpace
import com.meta.spatial.runtime.SceneObject
import com.meta.spatial.runtime.SessionState
import com.meta.spatial.toolkit.AppSystemActivity
import com.meta.spatial.toolkit.Box
import com.meta.spatial.toolkit.DpDisplayOptions
import com.meta.spatial.toolkit.Grabbable
import com.meta.spatial.toolkit.Hittable
import com.meta.spatial.toolkit.Material
import com.meta.spatial.toolkit.MediaPanelRenderOptions
import com.meta.spatial.toolkit.MediaPanelSettings
import com.meta.spatial.toolkit.Mesh
import com.meta.spatial.toolkit.MeshCollision
import com.meta.spatial.toolkit.Panel
import com.meta.spatial.toolkit.PanelDimensions
import com.meta.spatial.toolkit.PanelRegistration
import com.meta.spatial.toolkit.PixelDisplayOptions
import com.meta.spatial.toolkit.QuadShapeOptions
import com.meta.spatial.toolkit.Scale
import com.meta.spatial.toolkit.SceneObjectSystem
import com.meta.spatial.toolkit.Transform
import com.meta.spatial.toolkit.TransformParent
import com.meta.spatial.toolkit.UIPanelSettings
import com.meta.spatial.toolkit.VideoSurfacePanelRegistration
import com.meta.spatial.toolkit.Visible
import com.meta.spatial.toolkit.ViewPanelRegistration
import com.meta.spatial.toolkit.getAbsoluteTransform
import com.meta.spatial.vr.VRFeature
import hypnagogia.conflux.shared.AudioLink
import hypnagogia.conflux.shared.InputLink
import hypnagogia.conflux.shared.InputProtocol
import hypnagogia.conflux.shared.KeyForwarder
import hypnagogia.conflux.shared.Pc
import hypnagogia.conflux.shared.Pcs
import hypnagogia.conflux.shared.RemoteLog
import hypnagogia.conflux.shared.SecureLink
import hypnagogia.conflux.shared.VideoLink
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The immersive activity of Remote Horizon OS, built with Meta Spatial SDK.
 *
 * Every monitor that is switched on, of every joined PC, has a panel of its
 * own in space: a video panel whose surface the H.264 decoder of a
 * [VideoLink] writes to directly. Two more panels hold plain Android views:
 * the control panel with the state, and the settings panel, in which the
 * monitors, the input and the sound of each PC are switched on and off.
 *
 * Every panel is made once, when the scene is ready, as the samples of the
 * SDK do. A panel that is not in use is hidden, and showing a monitor shows
 * one of them.
 *
 * The screens of the PC that has the input stand in a frame. It is made of
 * plain objects of the scene, which are not panels. A screen of another PC
 * gets a frame of its own colour while the user looks at it.
 *
 * There is no cable to the headset, so every step that can fail is logged to
 * the node.
 *
 * What the tests on the headset showed, and what the input below is built
 * on: a mouse connected to the headset sends its events to the window of the
 * activity, never to a panel. That window is granted pointer capture while
 * it holds the focus. A press on a panel with a controller or a hand moves
 * the focus to that panel, which ends the capture.
 */
class ImmersiveActivity : AppSystemActivity(), SettingsHost {

    /**
     * A video panel, and the monitor it shows while it is in use. The panels
     * are made once and hidden, and a monitor that is switched on takes a
     * free one and shows it.
     */
    private class MonitorSlot(val number: Int, val panelId: Int, val angleDegrees: Float) {
        val name = "panel$number"
        var pc: Pc? = null
        var monitor = 0
        var entity: Entity? = null
        var surface: Surface? = null
        var link: VideoLink? = null

        /** Height of the picture divided by its width. */
        var aspect = 9f / 16f

        /** The size its panel is to have. The panel and its frame both follow it. */
        val size: PanelSize
            get() = PanelSize.of(RemoteSettings.panelWidthM, aspect)

        var picturesBefore = 0L
        var picturesPerSecond = 0f
        var fallbackLogged = false

        /** The bars of the frame around the panel, a set of four for each state in which a frame is shown. */
        var frames: Map<FrameState, List<Entity>> = emptyMap()

        /** What the frame shows now. */
        var frameState = FrameState.OFF

        /** The size of the panel and the width of the bars they were last laid out for. */
        var frameLaidOut = ""

        /** The name under which the place of the panel of this monitor is stored. */
        val place: String
            get() = "monitor@${pc?.endpoint}#$monitor"
    }

    /** What the frame around a monitor panel says about the input of its PC. */
    private enum class FrameState(val label: String) {
        /** The PC does not have the input, so its screens have no frame. */
        OFF("off"),

        /** The PC has the input, but the mouse and the keyboard do not go to it now. */
        PAUSED("paused"),

        /** The mouse and the keyboard go to the PC. */
        LIVE("live"),

        /** The user looks at this screen of a PC without the input, and a click or a tap of Ctrl moves the input there. */
        TARGET("target"),
    }

    private val handler = Handler(Looper.getMainLooper())

    // In the starting layout the first panel stands straight ahead and the
    // others to its right and left in turn, all turned to the user.
    private val slots = listOf(
        MonitorSlot(1, R.id.monitor_panel_1, 0f),
        MonitorSlot(2, R.id.monitor_panel_2, 55f),
        MonitorSlot(3, R.id.monitor_panel_3, -55f),
        MonitorSlot(4, R.id.monitor_panel_4, 110f),
        MonitorSlot(5, R.id.monitor_panel_5, -110f),
        MonitorSlot(6, R.id.monitor_panel_6, 165f),
    )

    private var sceneReady = false

    private var controls: ControlPanel? = null
    private var settings: SettingsPanel? = null
    private var settingsEntity: Entity? = null
    private var settingsShown = false

    /** The panels that are shown, by the name their place is stored under. */
    private val placed = HashMap<String, Entity>()

    /** Where each of them was when it was last looked at. */
    private val lastPlace = HashMap<String, FloatArray>()

    /** True while the mouse and the keyboard go to the PC. */
    private var inputOn = false

    /** True between onResume and onPause, which is when keys from the key service are for this app. */
    private var resumed = false

    /** True while neither the menu of the headset nor its keyboard is open. */
    private var sessionFocused = false

    /** Where the user looks, while that can matter. */
    private val look = LookTracker()

    /** The last reading of it, for the log. */
    private var lookRay: LookRay? = null

    /** True while the direction of the head is read again and again. */
    private var looking = false

    /** The panel that stands in the frame of a target, and since when. */
    private var targetSlot: MonitorSlot? = null
    private var targetSinceMs = 0L

    private var settingsAppLogged = false

    /** The last key event the key service handed over, so that the same event is not handled again when it arrives through the window. */
    private var serviceEvent: KeyEvent? = null
    private var pointerCaptured = false

    /** Capture is wanted and waits for the window of the activity to have the focus. */
    private var capturePending = false
    private var windowTargetReady = false
    private var buttonState = 0

    /** Keeps a click that turned input on or moved it from every PC. */
    private val leftClick = LeftClick()

    /** Notices a tap of Ctrl, which moves the input as a click does. */
    private val ctrlTap = CtrlTap()

    /** Movement comes in fractions of a pixel once it is scaled; what is left of them is carried over. */
    private var carryX = 0f
    private var carryY = 0f

    private var capturedMoves = 0L
    private var forwardedMoves = 0L
    private var uncapturedMoves = 0L
    private var keysWindow = 0L
    private var keysPanel = 0L
    private var lastEvent = "none"
    private var ticks = 0

    /** From [SettingsHost]: the battery of the headset as it was last read. */
    override val battery = BatteryWatch()
    private var batteryReader: BatteryReader? = null

    /** From [SettingsHost]: how much of the processor this app uses. */
    override val processor = ProcessorWatch()

    /** The thread that reads the processor times. */
    private var processorReads: ScheduledExecutorService? = null

    /** What the headset made of the last request for a performance level, in words. */
    private var performanceNote = ""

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

        Pcs.onChanged = { onPcsChanged() }
        Pcs.onSwitched = { onInputPcChanged() }
        // The shortcut showed the next monitor while there was one main panel.
        KeyForwarder.onScreenSwitch = { step("Ctrl+Alt+F2 does nothing: every monitor has a switch in the settings") }
        // With the service turned on, keys come here before the system acts
        // on them. It sees the keys of every app, so only those pressed while
        // this one is in front are looked at.
        KeyCaptureService.onKey = { event -> resumed && onKey(event, ROUTE_SERVICE) }
        step("key service running=${KeyCaptureService.running}")
        chooseSoundPc()
        applySound("start")
        step(
            "settings width_m=${RemoteSettings.panelWidthM} distance_m=${RemoteSettings.distanceM} " +
                "keep_places=${RemoteSettings.keepPlaces} show_room=${RemoteSettings.showRoom} " +
                "input_enabled=${RemoteSettings.inputEnabled} click_turns_input_on=${RemoteSettings.clickTurnsInputOn} " +
                "look_and_click=${RemoteSettings.lookAndClick} " +
                "pointer_speed=${RemoteSettings.pointerSpeed} sound_on=${RemoteSettings.soundOn} " +
                "sound_pc=${RemoteSettings.soundPc} sound_follows_input=${RemoteSettings.soundFollowsInput} " +
                "max_fps=${RemoteSettings.maxFps} max_bitrate_kbps=${RemoteSettings.maxBitrateKbps} " +
                "lower_rate_without_input=${RemoteSettings.lowerRateWithoutInput} " +
                "frame_on=${RemoteSettings.frameOn} frame_mm=${RemoteSettings.frameMm} " +
                "battery_in_header=${RemoteSettings.batteryInHeader} battery_low_percent=${RemoteSettings.batteryLowPercent} " +
                "battery_warn_losing=${RemoteSettings.batteryWarnLosing} battery_log=${RemoteSettings.batteryLog} " +
                "performance_level=${RemoteSettings.performanceLevel}",
        )
        guarded("battery reader") { batteryReader = BatteryReader(applicationContext) }
        guarded("processor reader") { startProcessorReads() }
        // The SDK has just asked for the high level. A lower one that was
        // chosen in the settings is asked for after it.
        if (RemoteSettings.performanceLevel != RemoteSettings.PERFORMANCE_HIGH) applyPerformance("start")

        for (id in InputDevice.getDeviceIds()) {
            val device = InputDevice.getDevice(id) ?: continue
            RemoteLog.log("DEVICE", "present ${describe(device)}")
        }
        handler.post(refresh)
    }

    override fun registerPanels(): List<PanelRegistration> {
        step("registerPanels")
        val registrations = ArrayList<PanelRegistration>()
        for (slot in slots) registrations += monitorRegistration(slot)
        registrations += ViewPanelRegistration(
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
        )
        registrations += ViewPanelRegistration(
            R.id.settings_panel,
            { _, context ->
                step("settings panel view asked")
                buildSettings(SettingsPanel(context, this))
            },
            {
                UIPanelSettings(
                    shape = QuadShapeOptions(width = SETTINGS_WIDTH_M, height = SETTINGS_HEIGHT_M),
                    display = DpDisplayOptions(width = SETTINGS_WIDTH_DP, height = SETTINGS_HEIGHT_DP),
                )
            },
        )
        return registrations
    }

    private fun monitorRegistration(slot: MonitorSlot) = VideoSurfacePanelRegistration(
        slot.panelId,
        // The tests showed the main thread here; the SDK does not promise it.
        surfaceConsumer = { entity, surface ->
            val thread = Thread.currentThread().name
            handler.post { guarded("${slot.name} surface") { onMonitorSurface(slot, entity, surface, thread) } }
        },
        settingsCreator = {
            val (width, height) = slot.size
            step("${slot.name}: settings asked size_m=${width}x$height")
            MediaPanelSettings(
                shape = QuadShapeOptions(width = width, height = height),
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
            scene.enablePassthrough(RemoteSettings.showRoom)
            step("scene set up, passthrough=${RemoteSettings.showRoom}")
        }
        // Every panel is made now, and those not in use are hidden. Up to
        // v0.1.2 the panels were made here as well, and the MediaPlayer
        // sample of the SDK makes its video panel hidden and shows it later.
        guarded("control entity") {
            val entity = Entity.create(Panel(R.id.control_panel), Transform(controlPose()), Grabbable())
            showPanel(PLACE_CONTROL, entity, controlPose())
            step("control entity created size_m=${CONTROL_WIDTH_M}x$CONTROL_HEIGHT_M")
        }
        for (slot in slots) {
            guarded("${slot.name} entity") {
                val entity = Entity.create(
                    Panel(slot.panelId),
                    Transform(startPose(slot)),
                    Grabbable(enabled = false),
                    Visible(false),
                )
                slot.entity = entity
                step("${slot.name}: entity=${entity.id} created hidden")
            }
            // Apart from the panel, so that a frame that cannot be made costs the frame only.
            guarded("${slot.name} frame") { slot.entity?.let { createFrames(slot, it) } }
        }
        guarded("settings entity") {
            val entity = Entity.create(
                Panel(R.id.settings_panel),
                Transform(settingsPose()),
                Grabbable(enabled = false),
                Visible(false),
            )
            settingsEntity = entity
            step("settings entity=${entity.id} created hidden size_m=${SETTINGS_WIDTH_M}x$SETTINGS_HEIGHT_M")
        }
        sceneReady = true
        // Once more, in case the headset takes the request only now.
        if (RemoteSettings.performanceLevel != RemoteSettings.PERFORMANCE_HIGH) applyPerformance("scene ready")
        syncMonitors("scene ready")
        if (RemoteSettings.settingsOpen) openSettings("start")
    }

    override fun onSessionStateChanged(state: SessionState) {
        super.onSessionStateChanged(state)
        RemoteLog.log("LIFECYCLE", "session=$state")
        sessionFocused = state == SessionState.FOCUSED
        // The menu of the headset or its keyboard is open, so the mouse and
        // the keyboard are wanted there and not on the PC.
        if (state != SessionState.FOCUSED && inputOn) inputOff("session=$state")
        if (state != SessionState.FOCUSED) ctrlTap.forget()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        RemoteLog.log("LIFECYCLE", "resume ${keyServiceState()}")
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        ctrlTap.forget()
        RemoteLog.log("LIFECYCLE", "pause")
    }

    override fun onStop() {
        super.onStop()
        RemoteLog.log("LIFECYCLE", "stop")
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        processorReads?.shutdownNow()
        Pcs.onChanged = null
        Pcs.onSwitched = null
        KeyForwarder.onScreenSwitch = null
        KeyCaptureService.onKey = null
        KeyForwarder.capturing = false
        Pcs.releaseAll()
        for (slot in slots) {
            slot.link?.let {
                it.onSizeChanged = null
                it.close()
            }
            slot.link = null
        }
        for (pc in Pcs.list) pc.audio.play(false)
        RemoteLog.log("LIFECYCLE", "destroy finishing=$isFinishing")
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        RemoteLog.log("FOCUS", "window=$hasFocus captured=$pointerCaptured input=$inputOn pending=$capturePending")
        if (hasFocus && inputOn && capturePending && !pointerCaptured) requestCapture("focus")
    }

    // --- Panels and their places -------------------------------------------

    /**
     * Shows [entity] where the panel [place] was last put, or at [start]
     * when no place is stored for it, and lets it be grabbed.
     */
    private fun showPanel(place: String, entity: Entity, start: Pose) {
        val pose = storedPose(place) ?: start
        entity.setComponents(Transform(pose), Grabbable(), Visible(true))
        placed[place] = entity
        lastPlace[place] = floats(pose)
        step("panel shown place=$place at=${describe(floats(pose))}")
    }

    /** Hides [entity]. A hidden panel is not to be grabbed either, which the samples of the SDK see to as well. */
    private fun hidePanel(place: String, entity: Entity) {
        placed.remove(place)
        lastPlace.remove(place)
        entity.setComponents(Grabbable(enabled = false), Visible(false))
    }

    private fun describe(place: FloatArray) = place.joinToString(",") { "%.2f".format(Locale.ROOT, it) }

    private fun storedPose(place: String): Pose? {
        if (!RemoteSettings.keepPlaces) return null
        val values = RemoteSettings.place(place) ?: return null
        return Pose(Vector3(values[0], values[1], values[2]), Quaternion(values[3], values[4], values[5], values[6]))
    }

    /** Stores the place of every panel that was moved since this last looked. */
    private fun savePlaces() {
        if (!RemoteSettings.keepPlaces) return
        for ((place, entity) in placed) {
            guarded("place of $place") {
                val now = floats(entity.getComponent<Transform>().transform)
                val before = lastPlace[place]
                if (before == null || before.indices.any { abs(before[it] - now[it]) > PLACE_TOLERANCE }) {
                    lastPlace[place] = now
                    RemoteSettings.setPlace(place, now)
                    step("panel moved place=$place to=${describe(now)}")
                    slots.firstOrNull { it.pc != null && it.place == place }?.let { logFrame(it, "the panel moved") }
                }
            }
        }
    }

    /** From [SettingsHost]: puts every panel back where the starting layout has it. */
    override fun resetLayout() {
        RemoteSettings.clearPlaces()
        step("layout reset distance_m=${RemoteSettings.distanceM}")
        for (slot in slots) {
            if (slot.pc != null) movePanel(slot.place, startPose(slot))
        }
        movePanel(PLACE_CONTROL, controlPose())
        movePanel(PLACE_SETTINGS, settingsPose())
        lastEvent = "layout reset"
    }

    private fun movePanel(place: String, pose: Pose) {
        val entity = placed[place] ?: return
        guarded("move of $place") {
            entity.setComponent(Transform(pose))
            lastPlace[place] = floats(pose)
        }
    }

    private fun startPose(slot: MonitorSlot) =
        poseAround(slot.angleDegrees, RemoteSettings.distanceM, MONITOR_CENTRE_HEIGHT_M)

    // --- The frame around the screens of the PC with the input -------------

    /**
     * Makes the frames of a monitor panel, hidden: one for each state in
     * which a frame is shown. A frame is four thin boxes around the panel.
     *
     * The boxes are plain objects of the scene and not panels, so they take
     * none of the layers the headset draws panels with. They lie next to the
     * panel and not behind it, so nothing depends on which of the two is
     * drawn in front. They hang on the panel, which is what moves them with
     * it when it is grabbed.
     *
     * Each state has boxes of its own, because a box keeps the colour it is
     * made with: the SDK builds a mesh again when its Mesh component
     * changes, and not when its material does.
     */
    private fun createFrames(slot: MonitorSlot, panel: Entity) {
        val frames = mapOf(
            FrameState.LIVE to createBars(panel, FRAME_LIVE),
            FrameState.PAUSED to createBars(panel, FRAME_PAUSED),
            FrameState.TARGET to createBars(panel, FRAME_TARGET),
        )
        slot.frames = frames
        step(
            "${slot.name}: frames created hidden " +
                frames.entries.joinToString(" ") { (state, bars) -> "${state.label}=${bars.joinToString(",") { it.id.toString() }}" },
        )
    }

    /** Top, bottom, left and right, in that order. */
    private fun createBars(panel: Entity, argb: Int): List<Entity> = List(4) {
        Entity.create(
            Mesh(Uri.parse("mesh://box")),
            // A box of one metre each way, which its scale turns into a bar.
            Box(Vector3(-0.5f), Vector3(0.5f)),
            Material().apply {
                baseColor = Color4(
                    red = (argb shr 16 and 0xFF) / 255f,
                    green = (argb shr 8 and 0xFF) / 255f,
                    blue = (argb and 0xFF) / 255f,
                    alpha = 1f,
                )
                // The colour is to be the same from every side and in every light.
                unlit = true
            },
            Transform(Pose(Vector3(0f))),
            Scale(Vector3(0.001f)),
            TransformParent(panel),
            // The ray of a hand that meets a bar goes on to what is behind it.
            Hittable(MeshCollision.NoCollision),
            Visible(false),
        )
    }

    /**
     * Shows a frame around every screen of the PC that has the input: the
     * bright one while the mouse and the keyboard go to that PC, the dim one
     * while they do not. The screen of another PC that a click would choose
     * has the frame of a target. Called whenever any of that may have changed.
     */
    private fun syncFrames() {
        if (!sceneReady) return
        for (slot in slots) {
            val pc = slot.pc
            val wanted = when {
                pc == null -> FrameState.OFF
                // Also when the settings have the other frames off: nothing
                // else would say that the next click is not for the PC that
                // has the input.
                slot === targetSlot -> FrameState.TARGET
                !RemoteSettings.frameOn || !isInputTarget(pc) -> FrameState.OFF
                inputOn -> FrameState.LIVE
                else -> FrameState.PAUSED
            }
            guarded("${slot.name} frame") {
                if (wanted != FrameState.OFF) layOutFrames(slot)
                if (wanted != slot.frameState) showFrame(slot, wanted)
            }
        }
    }

    /** Puts the bars around the panel of [slot], when its size or the width of the bars changed. */
    private fun layOutFrames(slot: MonitorSlot) {
        val (width, height) = slot.size
        val bar = RemoteSettings.frameMm / 1000f
        val laidOut = "${width}x$height bar=$bar"
        if (laidOut == slot.frameLaidOut) return
        // The middle of the panel is its origin. Its x axis runs along its
        // width and its y axis along its height.
        val x = width / 2 + bar / 2
        val y = height / 2 + bar / 2
        // The top and the bottom bar reach over the corners.
        val across = Vector3(width + 2 * bar, bar, FRAME_DEPTH_M)
        val upright = Vector3(bar, height, FRAME_DEPTH_M)
        for (bars in slot.frames.values) {
            if (bars.size != 4) continue
            bars[0].setComponents(Transform(Pose(Vector3(0f, y, 0f))), Scale(across))
            bars[1].setComponents(Transform(Pose(Vector3(0f, -y, 0f))), Scale(across))
            bars[2].setComponents(Transform(Pose(Vector3(-x, 0f, 0f))), Scale(upright))
            bars[3].setComponents(Transform(Pose(Vector3(x, 0f, 0f))), Scale(upright))
        }
        slot.frameLaidOut = laidOut
        step("${slot.name}: frame laid out panel_m=${width}x$height bar_mm=${RemoteSettings.frameMm}")
    }

    private fun showFrame(slot: MonitorSlot, state: FrameState) {
        val before = slot.frameState
        slot.frameState = state
        for ((of, bars) in slot.frames) {
            for (bar in bars) bar.setComponent(Visible(of == state))
        }
        step("${slot.name}: frame ${state.label} was=${before.label} pc=${slot.pc?.number} made=${slot.frames.isNotEmpty()}")
        logFrame(slot, "shown")
    }

    /**
     * Logs how far the top bar of the frame is from the middle of its panel,
     * next to how far it should be. The two agree while the bars follow the
     * panel they hang on, which a test cannot see in any other line.
     */
    private fun logFrame(slot: MonitorSlot, reason: String) {
        val bars = slot.frames[slot.frameState] ?: return
        val panel = slot.entity ?: return
        guarded("${slot.name} frame check") {
            val middle = getAbsoluteTransform(panel).t
            val top = getAbsoluteTransform(bars[0]).t
            val dx = top.x - middle.x
            val dy = top.y - middle.y
            val dz = top.z - middle.z
            val expected = slot.size.height / 2 + RemoteSettings.frameMm / 2000f
            step(
                String.format(
                    Locale.ROOT,
                    "%s: frame %s top_bar_from_middle_m=%.3f expected_m=%.3f reason=\"%s\"",
                    slot.name,
                    slot.frameState.label,
                    sqrt(dx * dx + dy * dy + dz * dz),
                    expected,
                    reason,
                ),
            )
        }
    }

    // --- Where the user looks ----------------------------------------------

    /** Whether the input of [pc] is connected, so that it can be moved there. */
    private fun canTakeInput(pc: Pc) = pc.input.state == InputLink.State.CONNECTED

    /**
     * Whether it makes a difference now where the user looks: a screen is
     * shown whose PC could get the input by a click. While input is off that
     * can be any PC, but only when a click may turn input on.
     */
    private fun lookMatters(): Boolean {
        if (!RemoteSettings.lookAndClick || !RemoteSettings.inputEnabled) return false
        if (!sceneReady || !resumed || !sessionFocused) return false
        if (!inputOn && !RemoteSettings.clickTurnsInputOn) return false
        return slots.any { slot ->
            val pc = slot.pc
            pc != null && canTakeInput(pc) && (!inputOn || pc !== Pcs.active)
        }
    }

    /** Begins to follow the look, or stops, whichever is due. */
    private fun syncLook() {
        val matters = lookMatters()
        if (matters == looking) return
        looking = matters
        handler.removeCallbacks(lookPoll)
        if (matters) {
            handler.post(lookPoll)
        } else {
            look.clear()
            syncTarget()
        }
    }

    /** Reads where the head points a few times per second, for as long as it matters. */
    private val lookPoll = object : Runnable {
        override fun run() {
            syncLook()
            if (!looking) return
            val read = takeLook(held = buttonState != 0)
            handler.postDelayed(this, if (read) LOOK_POLL_MS else LOOK_RETRY_MS)
        }
    }

    /**
     * Reads where the head points now. [held] says that a button of the mouse
     * is down, which keeps every PC from becoming the target. Returns false
     * when the headset did not tell.
     */
    private fun takeLook(held: Boolean): Boolean {
        var read = false
        guarded("look") {
            val ray = LookRay.ofHead(scene.getViewerPose())
            look.take(ray, lookPanels(), Pcs.active?.number, held, SystemClock.elapsedRealtime())
            lookRay = ray
            read = true
        }
        if (!read) look.clear()
        syncTarget()
        return read
    }

    /**
     * The panels that are shown. Those that are no screen only hide what is
     * behind them, and so does the screen of a PC that cannot get the input.
     */
    private fun lookPanels(): List<LookPanel> {
        val panels = ArrayList<LookPanel>()
        for (slot in slots) {
            val pc = slot.pc ?: continue
            val entity = slot.entity ?: continue
            val number = pc.number.takeIf { canTakeInput(pc) }
            panels += LookPanel(slot.name, number, getAbsoluteTransform(entity), slot.size)
        }
        placed[PLACE_CONTROL]?.let {
            val size = PanelSize(CONTROL_WIDTH_M, CONTROL_HEIGHT_M)
            panels += LookPanel(PLACE_CONTROL, null, getAbsoluteTransform(it), size)
        }
        placed[PLACE_SETTINGS]?.let {
            val size = PanelSize(SETTINGS_WIDTH_M, SETTINGS_HEIGHT_M)
            panels += LookPanel(PLACE_SETTINGS, null, getAbsoluteTransform(it), size)
        }
        return panels
    }

    /** Moves the frame of the target to the screen that is the target now, if that changed. */
    private fun syncTarget() {
        val target = look.target
        val slot = target?.let { hit -> slots.firstOrNull { it.pc != null && it.name == hit.panel.name } }
        if (slot === targetSlot) return
        val before = targetSlot
        val now = SystemClock.elapsedRealtime()
        if (before != null) {
            RemoteLog.log("LOOK", "target gone panel=${before.name} pc=${before.pc?.number} after_ms=${now - targetSinceMs}")
        }
        if (target != null) RemoteLog.log("LOOK", "target ${describe(target)} ${lookTimes()} $lookRay")
        targetSlot = slot
        targetSinceMs = now
        syncFrames()
    }

    private fun describe(hit: LookHit): String {
        val slot = slots.firstOrNull { it.name == hit.panel.name }
        return String.format(
            Locale.ROOT,
            "panel=%s pc=%s monitor=%s x=%.3f y=%.3f size_m=%.2fx%.2f distance_m=%.2f",
            hit.panel.name,
            slot?.pc?.number ?: "none",
            slot?.let { it.monitor + 1 } ?: "none",
            hit.x,
            hit.y,
            hit.panel.size.width,
            hit.panel.size.height,
            hit.distanceM,
        )
    }

    /**
     * Gives the input to the PC whose screen the user looks at, if a click or
     * a tap of Ctrl, named by [by], is to do that now. [held] says that
     * a button of the mouse is down, apart from the one that was just clicked,
     * and [tapMs] for how long Ctrl was. Returns whether it did.
     */
    private fun chooseByLook(by: String, held: Boolean, tapMs: Long? = null): Boolean {
        if (!lookMatters()) return false
        // The head may have turned since it was last read.
        if (!takeLook(held)) return false
        val how = "by=$by" + if (tapMs != null) " tap_ms=$tapMs" else ""
        val chosen = look.chosen(inputOn)
        val pc = chosen?.let { hit -> Pcs.list.firstOrNull { it.number == hit.panel.pc } }
        if (chosen == null || pc == null) {
            // Another PC was looked at, and too briefly or during a drag. How
            // often that happens shows whether the times are right.
            val passed = look.hit?.takeIf { it.panel.pc != null && it.panel.pc != Pcs.active?.number }
            if (passed != null) {
                RemoteLog.log(
                    "LOOK",
                    "kept on pc=${Pcs.active?.number} $how held=$held ${describe(passed)} ${lookTimes()} $lookRay",
                )
            }
            return false
        }
        val what = if (inputOn) "moved from=pc=${Pcs.active?.number}" else "started"
        RemoteLog.log("LOOK", "$what $how ${describe(chosen)} ${lookTimes()} $lookRay")
        // What was looked at is the PC with the input from now on, and no target.
        look.clear()
        syncTarget()
        if (pc !== Pcs.active) Pcs.switchTo(pc, by)
        if (!inputOn) inputOn(by)
        lastEvent = "input to PC ${pc.number} by looking at it"
        return true
    }

    private fun lookTimes() = "on_pc_ms=${look.onPcMs} on_panel_ms=${look.onPanelMs}"

    /**
     * For the STATE line: what the head points at, also when that is the
     * screen of the PC the user works on. This shows how far the direction of
     * the head is from what the eyes look at.
     */
    private fun lookState(): String {
        if (!RemoteSettings.lookAndClick || !sceneReady || !sessionFocused) return "off"
        return try {
            val ray = LookRay.ofHead(scene.getViewerPose())
            "${ray.nearest(lookPanels())?.let { describe(it) } ?: "panel=none"} $ray"
        } catch (e: Exception) {
            "failed:${e.javaClass.simpleName}"
        }
    }

    // --- The monitor panels ------------------------------------------------

    /** Indexes of the monitors of [pc] that are to be shown. */
    private fun wantedMonitors(pc: Pc): Set<Int> {
        val endpoint = pc.endpoint.toString()
        // Before anything was chosen for a PC its first monitor is shown,
        // which is also how the app learns which monitors the PC has.
        val chosen = RemoteSettings.monitorsOn(endpoint) ?: setOf(0)
        val count = RemoteSettings.knownMonitors(endpoint).size
        return if (count > 0) chosen.filter { it < count }.toSet() else chosen
    }

    private fun slotOf(pc: Pc, monitor: Int) = slots.firstOrNull { it.pc === pc && it.monitor == monitor }

    /** Gives every monitor that is on a panel and a stream, and takes both from the others. */
    private fun syncMonitors(reason: String) {
        if (!sceneReady) return
        for (slot in slots) {
            val pc = slot.pc ?: continue
            if (pc !in Pcs.list || slot.monitor !in wantedMonitors(pc)) closeSlot(slot, reason)
        }
        for (pc in Pcs.list) {
            for (monitor in wantedMonitors(pc).sorted()) {
                if (slotOf(pc, monitor) == null) openSlot(pc, monitor, reason)
            }
        }
        syncFrames()
    }

    /** Returns false when every panel is in use. */
    private fun openSlot(pc: Pc, monitor: Int, reason: String): Boolean {
        val slot = slots.firstOrNull { it.pc == null }
        if (slot == null) {
            step("no panel left for pc=${pc.number} monitor_index=$monitor, all ${slots.size} are in use")
            return false
        }
        slot.pc = pc
        slot.monitor = monitor
        slot.picturesBefore = 0
        slot.picturesPerSecond = 0f
        slot.fallbackLogged = false
        // The size the PC listed gives the panel its shape before the first picture.
        val known = RemoteSettings.knownMonitors(pc.endpoint.toString()).getOrNull(monitor)
        slot.aspect = if (known != null) known.height.toFloat() / known.width else 9f / 16f

        val link = VideoLink("pc=${pc.number} monitor=${monitor + 1}", pc.endpoint)
        link.maxFps = fpsFor(pc)
        link.maxBitrateKbps = RemoteSettings.maxBitrateKbps
        link.onSizeChanged = { onPictureSize(slot, link) }
        slot.link = link

        step(
            "${slot.name}: opened for pc=${pc.number} monitor_index=$monitor reason=\"$reason\" " +
                "surface=${slot.surface != null} max_fps=${link.maxFps} max_bitrate_kbps=${link.maxBitrateKbps}",
        )
        guarded("${slot.name} show") {
            val entity = slot.entity ?: throw IllegalStateException("the panel was never made")
            showPanel(slot.place, entity, startPose(slot))
            shapePanel(slot, "opened")
        }
        // The surface of a panel stays the same while it is hidden. A panel
        // that has none yet starts its stream when the surface arrives.
        slot.surface?.let { link.show(it, monitor) }
        return true
    }

    private fun closeSlot(slot: MonitorSlot, reason: String) {
        step("${slot.name}: closed, was pc=${slot.pc?.number} monitor_index=${slot.monitor} reason=\"$reason\"")
        slot.link?.let {
            it.onSizeChanged = null
            it.close()
        }
        slot.link = null
        slot.entity?.let { entity -> guarded("${slot.name} hide") { hidePanel(slot.place, entity) } }
        slot.pc = null
    }

    private fun onMonitorSurface(slot: MonitorSlot, entity: Entity, surface: Surface, thread: String) {
        slot.surface = surface
        step(
            "${slot.name}: surface received entity=${entity.id} valid=${surface.isValid} thread=\"$thread\" " +
                "in_use=${slot.pc != null}",
        )
        slot.link?.show(surface, slot.monitor)
    }

    /** The decoder reported the size of the picture, so the panel takes its shape. */
    private fun onPictureSize(slot: MonitorSlot, link: VideoLink) {
        if (slot.link !== link || link.width <= 0 || link.height <= 0) return
        val aspect = link.height.toFloat() / link.width
        // The coded size is what the decoder writes to the surface: the
        // picture and the padding of the codec. Where the two differ, the
        // panel shows the padding unless something crops it.
        step(
            "${slot.name}: picture size=${link.width}x${link.height} coded=${link.codedWidth}x${link.codedHeight} " +
                "decoder_monitor=${link.shownMonitor + 1}",
        )
        // Only on a real change: if resizing makes the SDK hand out a new
        // surface, the stream starts again and reports its size once more.
        if (abs(aspect - slot.aspect) < 0.001f) return
        slot.aspect = aspect
        resizePanel(slot)
    }

    private fun resizePanel(slot: MonitorSlot) {
        if (slot.pc == null) return
        guarded("${slot.name} resize") { shapePanel(slot, "resized") }
    }

    /**
     * Gives the panel of [slot] the shape of its monitor.
     *
     * Setting PanelDimensions does not do that by itself. The SDK reads that
     * component when it makes a panel, and these panels are made once, at
     * the start, all in the shape of a 16:9 monitor, which is how a monitor
     * of other proportions came to be shown stretched up to v0.1.8. The
     * panel that exists is reshaped instead: the SDK builds its shape anew
     * around the same surface, so the stream goes on.
     */
    private fun shapePanel(slot: MonitorSlot, reason: String) {
        val entity = slot.entity ?: return
        val (width, height) = slot.size
        // For a panel the SDK makes again, which does read it.
        entity.setComponent(PanelDimensions(Vector2(width, height)))
        val pending = systemManager.findSystem<SceneObjectSystem>().getSceneObject(entity)
        if (pending == null) {
            step("${slot.name}: no object of the scene to reshape reason=\"$reason\"")
            return
        }
        // The object is there once the SDK has made the panel. It is worked
        // on the main thread, like everything else of the scene in this app.
        pending.thenAccept { made -> handler.post { guarded("${slot.name} reshape") { reshape(slot, made, reason) } } }
    }

    private fun reshape(slot: MonitorSlot, made: SceneObject, reason: String) {
        // The monitor may have been switched off in the meantime.
        if (slot.pc == null) return
        val panel = made as? PanelSceneObject
        if (panel == null) {
            step("${slot.name}: not reshaped, its object is a ${made.javaClass.simpleName} reason=\"$reason\"")
            return
        }
        val (width, height) = slot.size
        val shape = panel.panelShapeConfig
        if (shape == null) {
            step("${slot.name}: not reshaped, the panel has no shape yet reason=\"$reason\"")
            return
        }
        val before = "${shape.width}x${shape.height}"
        if (abs(shape.width - width) < SHAPE_TOLERANCE_M && abs(shape.height - height) < SHAPE_TOLERANCE_M) {
            step("${slot.name}: shape kept size_m=$before reason=\"$reason\"")
            return
        }
        shape.width = width
        shape.height = height
        panel.reshape(shape)
        // Read back, so that the log says what the panel has and not what was asked.
        val after = panel.panelShapeConfig
        step("${slot.name}: reshaped from_m=$before to_m=${after?.width}x${after?.height} reason=\"$reason\"")
    }

    /**
     * Stores the monitors a PC listed, and switches all of them on for a PC
     * nothing was chosen for yet. A PC lists its monitors on every image
     * connection, so any panel of that PC can tell.
     */
    private fun learnMonitors() {
        var changed = false
        for (pc in Pcs.list) {
            val listed = slots.firstOrNull { it.pc === pc && it.link?.monitors?.isNotEmpty() == true }
                ?.link?.monitors ?: continue
            val endpoint = pc.endpoint.toString()
            val known = RemoteSettings.knownMonitors(endpoint)
            val same = known.size == listed.size && known.indices.all {
                known[it].width == listed[it].width && known[it].height == listed[it].height &&
                    known[it].primary == listed[it].primary
            }
            if (!same) {
                RemoteSettings.setKnownMonitors(endpoint, listed.map { KnownMonitor(it.width, it.height, it.primary) })
                step("pc=${pc.number} lists ${listed.size} monitors: ${listed.joinToString(" ") { "${it.width}x${it.height}" }}")
                changed = true
            }
            if (RemoteSettings.monitorsOn(endpoint) == null) {
                RemoteSettings.setMonitorsOn(endpoint, listed.indices.toSet())
                step("pc=${pc.number}: nothing was chosen yet, so all ${listed.size} monitors are switched on")
                changed = true
            }
        }
        if (changed) syncMonitors("monitors listed")
    }

    /** Counts the pictures of every panel, and notices a PC that shows another monitor than asked. */
    private fun measurePanels(seconds: Float) {
        for (slot in slots) {
            val link = slot.link ?: continue
            val pictures = link.pictures.get()
            slot.picturesPerSecond = (pictures - slot.picturesBefore) / seconds
            slot.picturesBefore = pictures
            if (link.state == VideoLink.State.STREAMING && link.shownMonitor != slot.monitor && !slot.fallbackLogged) {
                slot.fallbackLogged = true
                step("${slot.name}: the PC shows monitor_index=${link.shownMonitor} instead of ${slot.monitor}")
            }
        }
    }

    /** The frame rate asked for the monitors of [pc]. */
    private fun fpsFor(pc: Pc): Int =
        if (RemoteSettings.lowerRateWithoutInput && pc !== Pcs.active) RemoteSettings.LOWER_FPS else RemoteSettings.maxFps

    /** Starts again every stream whose frame rate or bit rate is no longer the one wanted. */
    private fun applyRates(reason: String) {
        for (slot in slots) {
            val link = slot.link ?: continue
            val pc = slot.pc ?: continue
            val fps = fpsFor(pc)
            val kbps = RemoteSettings.maxBitrateKbps
            if (link.maxFps == fps && link.maxBitrateKbps == kbps) continue
            link.maxFps = fps
            link.maxBitrateKbps = kbps
            link.restart()
            step("${slot.name}: stream asked again max_fps=$fps max_bitrate_kbps=$kbps reason=\"$reason\"")
        }
    }

    private fun applyWidth() {
        for (slot in slots) resizePanel(slot)
    }

    // --- From the settings panel: monitors ---------------------------------

    override fun isMonitorOn(pc: Pc, monitor: Int) = monitor in wantedMonitors(pc)

    override fun setMonitorOn(pc: Pc, monitor: Int, on: Boolean) {
        val endpoint = pc.endpoint.toString()
        val chosen = wantedMonitors(pc).toMutableSet()
        if (on) chosen += monitor else chosen -= monitor
        RemoteSettings.setMonitorsOn(endpoint, chosen)
        step("setting pc=${pc.number} monitor_index=$monitor on=$on, now on: ${Stored.encodeIndexes(chosen)}")
        syncMonitors("settings")
        if (on && slotOf(pc, monitor) == null) {
            // No panel was free, so the switch goes back.
            RemoteSettings.setMonitorsOn(endpoint, chosen - monitor)
            lastEvent = "all ${slots.size} monitor panels are in use"
        }
        render()
    }

    override fun monitorStatus(pc: Pc, monitor: Int): String {
        if (!isMonitorOn(pc, monitor)) return ""
        val slot = slotOf(pc, monitor) ?: return "no panel is free"
        val link = slot.link ?: return ""
        return when {
            slot.surface == null -> "waiting for its panel"
            link.state == VideoLink.State.STREAMING ->
                String.format(Locale.ROOT, "%.0f pictures per second", slot.picturesPerSecond)
            else -> "connecting" + (link.lastError?.let { " · $it" } ?: "")
        }
    }

    // --- From the settings panel: connections ------------------------------

    override fun leave(pc: Pc) {
        step("leave pc=${pc.number} asked in the settings")
        if (isInputTarget(pc)) {
            // Otherwise the next click of the mouse would go to another PC,
            // which nobody chose for the input.
            RemoteSettings.inputEnabled = false
            if (inputOn) inputOff("the PC is left")
        }
        Pcs.leave(pc)
    }

    /** A PC was joined or left. */
    private fun onPcsChanged() {
        syncMonitors("pcs changed")
        chooseSoundPc()
        applySound("pcs changed")
        applyRates("pcs changed")
        render()
    }

    /** The PC that gets the input changed: by the settings, by Ctrl+Alt+F1, or by looking at its screen. */
    private fun onInputPcChanged() {
        val pc = Pcs.active
        step("input pc=${pc?.number} enabled=${RemoteSettings.inputEnabled} on=$inputOn")
        // Not while input is switched off for every PC: the PC that is first
        // in the list after another was left is nobody's choice.
        if (pc != null && RemoteSettings.inputEnabled && RemoteSettings.soundOn && RemoteSettings.soundFollowsInput) {
            RemoteSettings.soundPc = pc.endpoint.toString()
        }
        applySound("input moved")
        applyRates("input moved")
        render()
    }

    // --- Sound -------------------------------------------------------------

    /** Before a PC was chosen for the sound, it is the one that has the input, as it was in v0.1.2. */
    private fun chooseSoundPc() {
        if (RemoteSettings.soundPc == null) Pcs.active?.let { RemoteSettings.soundPc = it.endpoint.toString() }
    }

    override fun isSoundOn(pc: Pc) = RemoteSettings.soundOn && RemoteSettings.soundPc == pc.endpoint.toString()

    override fun setSoundOn(pc: Pc, on: Boolean) {
        // One PC is heard at a time, so switching one on switches the other off.
        if (on) {
            RemoteSettings.soundOn = true
            RemoteSettings.soundPc = pc.endpoint.toString()
        } else if (isSoundOn(pc)) {
            RemoteSettings.soundOn = false
        }
        step("setting sound pc=${pc.number} on=$on")
        applySound("settings")
        render()
    }

    override fun soundStatus(pc: Pc): String = when (pc.audio.state) {
        AudioLink.State.PLAYING -> "Playing" + if (pc.audio.sampleRate > 0) " · ${pc.audio.sampleRate} Hz" else ""
        AudioLink.State.CONNECTING -> "Connecting" + (pc.audio.lastError?.let { " · $it" } ?: "")
        AudioLink.State.UNSUPPORTED -> "The node of this PC is older than v0.1.2 and sends no sound."
        AudioLink.State.OFF -> if (isSoundOn(pc)) "Starting" else "Off"
    }

    /** Plays the sound of the PC it is switched on for, and of no other. */
    private fun applySound(reason: String) {
        for (pc in Pcs.list) {
            val play = isSoundOn(pc)
            if (play && pc.audio.state == AudioLink.State.OFF) step("sound: play pc=${pc.number} reason=\"$reason\"")
            pc.audio.play(play)
        }
    }

    // --- From the settings panel: values that apply to all ------------------

    /**
     * Opens the accessibility settings of Android, where the user turns the
     * key service on. Whether the headset shows them is not known, so both
     * outcomes are logged.
     */
    /**
     * How Android treats the restricted settings of this app, which is what
     * decides whether the key service can be turned on:
     * `allowed`, `ignored` when Android has shown its dialog and now offers
     * "Allow restricted settings" in the app info, `errored` when it blocks
     * the setting and has not shown the dialog since the app was installed,
     * or `default`. Android sets it again on every install from a file.
     */
    override fun restrictedSettings(): String = try {
        val appOps = getSystemService(AppOpsManager::class.java)
        when (val mode = appOps.unsafeCheckOpNoThrow(OP_RESTRICTED_SETTINGS, Process.myUid(), packageName)) {
            AppOpsManager.MODE_ALLOWED -> "allowed"
            AppOpsManager.MODE_IGNORED -> "ignored"
            AppOpsManager.MODE_ERRORED -> "errored"
            AppOpsManager.MODE_DEFAULT -> "default"
            else -> "mode$mode"
        }
    } catch (e: Exception) {
        "unknown:${e.javaClass.simpleName}"
    }

    /** Whether Android lists the key service among those that are switched on, running or not. */
    private fun keyServiceListed(): Boolean = try {
        Settings.Secure.getString(contentResolver, "enabled_accessibility_services").orEmpty()
            .contains("$packageName/")
    } catch (e: Exception) {
        false
    }

    /**
     * For the logs: everything that says why the key service is or is not
     * working. It is logged when the app comes to the front and when one of
     * the two buttons that open a page of Android's settings is pressed, so
     * the log holds the state before and after every visit there.
     */
    private fun keyServiceState(): String =
        "keyservice=${KeyCaptureService.running} listed=${keyServiceListed()} restricted_settings=${restrictedSettings()}"

    override fun openKeyServiceSettings() {
        step("opening the accessibility settings ${keyServiceState()}")
        logSettingsApp()
        // The headset answers the usual request for these settings with its
        // own settings, as the first test showed. So the pages of Android's
        // settings app are named outright, the one for accessibility first.
        val handlers = handlersOf(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            .filter { it.packageName == ANDROID_SETTINGS }
        openFirst(
            "accessibility settings",
            // The first page of that app is not among them: on the headset it
            // is closed to other apps.
            handlers + listOf(
                ComponentName(ANDROID_SETTINGS, "$ANDROID_SETTINGS.Settings\$AccessibilitySettingsActivity"),
            ),
            data = null,
        )
    }

    /** Opens the page of Android about this app, where a phone keeps "Allow restricted settings". */
    override fun openAppInfo() {
        startAppInfo()
    }

    private fun startAppInfo(): Boolean {
        step("opening the app info ${keyServiceState()}")
        val request = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        return openFirst(
            "app info",
            handlersOf(request).filter { it.packageName == ANDROID_SETTINGS } + listOf(
                ComponentName(ANDROID_SETTINGS, "$ANDROID_SETTINGS.applications.InstalledAppDetails"),
            ),
            data = request.data,
        )
    }

    /**
     * From [SettingsHost]: opens the page of Android's settings that says
     * how much of the battery each app used. Android requires a device to
     * have it. Whether the headset shows it is not known before a test.
     */
    override fun openBatteryUsage(): Boolean {
        step("opening the battery usage")
        logSettingsApp()
        val request = Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
        return openFirst(
            "battery usage",
            // After what the settings app itself answers with, the names this
            // page has had in Android, in case the question finds nothing.
            handlersOf(request).filter { it.packageName == ANDROID_SETTINGS } + listOf(
                ComponentName(ANDROID_SETTINGS, "$ANDROID_SETTINGS.Settings\$PowerUsageSummaryActivity"),
                ComponentName(ANDROID_SETTINGS, "$ANDROID_SETTINGS.fuelgauge.PowerUsageSummary"),
            ),
            data = null,
            action = request.action,
        )
    }

    /**
     * From [SettingsHost]: opens the page of Android's settings about the
     * battery use of this app. Should the headset not have it, the page
     * about this app is opened, which has the entry "App battery usage".
     */
    override fun openAppBatteryUsage(): Boolean {
        step("opening the battery usage of this app")
        logSettingsApp()
        val request = Intent(ACTION_APP_BATTERY_USAGE, Uri.parse("package:$packageName"))
        val opened = openFirst(
            "app battery usage",
            handlersOf(request).filter { it.packageName == ANDROID_SETTINGS } + listOf(
                ComponentName(ANDROID_SETTINGS, "$ANDROID_SETTINGS.fuelgauge.AdvancedPowerUsageDetailActivity"),
            ),
            data = request.data,
            action = request.action,
        )
        return opened || startAppInfo()
    }

    /** The activities that answer [request], whoever they belong to. Logged, because the test cannot look. */
    private fun handlersOf(request: Intent): List<ComponentName> {
        val found = ArrayList<ComponentName>()
        guarded("query ${request.action}") {
            for (info in packageManager.queryIntentActivities(request, PackageManager.MATCH_ALL)) {
                val activity = info.activityInfo ?: continue
                found += ComponentName(activity.packageName, activity.name)
                step("handler of ${request.action}: ${activity.packageName}/${activity.name} exported=${activity.exported}")
            }
            if (found.isEmpty()) step("handler of ${request.action}: none visible")
        }
        return found
    }

    /**
     * Starts the first of [candidates] that the system accepts, and logs what
     * happened to each. An accepted start is no proof that the page is shown,
     * so the user has the last word. Returns whether one was started.
     */
    private fun openFirst(
        what: String,
        candidates: List<ComponentName>,
        data: Uri?,
        action: String? = Intent.ACTION_MAIN,
    ): Boolean {
        for (component in candidates.distinct()) {
            try {
                val intent = Intent(action).setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (data != null) intent.setData(data)
                startActivity(intent)
                step("$what: started ${component.flattenToShortString()}")
                return true
            } catch (e: Exception) {
                step("$what: ${component.flattenToShortString()} refused: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        step("$what: nothing could be started")
        return false
    }

    /**
     * Logs which pages Android's settings app has for accessibility, for its
     * start and for the battery, once per run of the app. Their names differ
     * between versions of Android, and the log is the only way to learn them
     * from a headset.
     */
    private fun logSettingsApp() {
        if (settingsAppLogged) return
        settingsAppLogged = true
        guarded("list $ANDROID_SETTINGS") {
            val flags = PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS
            val activities = packageManager.getPackageInfo(ANDROID_SETTINGS, flags).activities.orEmpty()
            step("$ANDROID_SETTINGS has ${activities.size} activities")
            val wanted = activities.filter {
                it.name.contains("ccessib") || it.name.endsWith(".Settings") || it.name.contains("Homepage") ||
                    it.name.contains("InstalledAppDetails") || it.name.contains("ower") ||
                    it.name.contains("attery") || it.name.contains("fuelgauge")
            }
            for (activity in wanted.take(60)) {
                step("$ANDROID_SETTINGS activity ${activity.name} exported=${activity.exported} enabled=${activity.enabled}")
            }
        }
    }

    override fun settingChanged(what: String) {
        step("setting $what")
        guarded("setting $what") {
            when {
                what.startsWith("panel_width_m") -> applyWidth()
                what.startsWith("show_room") -> scene.enablePassthrough(RemoteSettings.showRoom)
                what.startsWith("image_") -> applyRates("settings")
                // Every panel counts as moved, so that its place is stored now.
                what.startsWith("keep_places") -> lastPlace.clear()
                // So that a warning follows the settings at once.
                what.startsWith("battery_") -> readBattery()
                what.startsWith("performance_level") -> applyPerformance("settings")
            }
        }
        render()
    }

    /**
     * Reads the processor times every five seconds on a thread of its own
     * and hands each reading to the main thread.
     */
    private fun startProcessorReads() {
        val reader = ProcessorReader()
        val reads = Executors.newSingleThreadScheduledExecutor { run ->
            Thread(run, "processor-read").apply { isDaemon = true }
        }
        processorReads = reads
        reads.scheduleWithFixedDelay(
            {
                try {
                    val sample = reader.read()
                    handler.post {
                        processor.take(sample, log = RemoteSettings.batteryLog)?.let { RemoteLog.log("CPU", it) }
                    }
                } catch (e: Exception) {
                    // Logged once, and no reading follows: an exception ends the schedule.
                    RemoteLog.log("ERROR", "processor read failed: ${e.javaClass.name}: ${e.message}")
                    throw e
                }
            },
            0,
            PROCESSOR_READ_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    /**
     * Asks the headset for the performance level of the settings. It is an
     * experiment: whether the headset takes the request, and what the lower
     * level saves, is for a test to show. The SDK marks the call as
     * experimental as well.
     */
    @OptIn(SpatialSDKExperimentalAPI::class)
    private fun applyPerformance(why: String) {
        val level = when (RemoteSettings.performanceLevel) {
            RemoteSettings.PERFORMANCE_LOW -> PerformanceLevel.SUSTAINED_LOW
            else -> PerformanceLevel.SUSTAINED_HIGH
        }
        performanceNote = try {
            val taken = spatial.setPerformanceLevel(level)
            step("performance level asked=$level taken=$taken why=\"$why\"")
            if (taken) "The headset took the request." else "The headset refused the request."
        } catch (e: Exception) {
            step("performance level asked=$level failed: ${e.javaClass.simpleName}: ${e.message} why=\"$why\"")
            "The request failed."
        }
    }

    /** From [SettingsHost]. */
    override fun performanceAnswer(): String = performanceNote

    /** Reads the battery and writes what the reading is worth to the log. */
    private fun readBattery() {
        val reader = batteryReader ?: return
        val lines = battery.take(
            reader.read(),
            SystemClock.elapsedRealtime(),
            lowPercent = RemoteSettings.batteryLowPercent,
            warnLosing = RemoteSettings.batteryWarnLosing,
            log = RemoteSettings.batteryLog,
        )
        for (line in lines) RemoteLog.log("BATTERY", line)
    }

    // --- The control panel and the settings panel --------------------------

    private fun buildControls(panel: ControlPanel): View {
        controls = panel
        watch(panel, "control")
        panel.settingsButton.setOnClickListener {
            if (settingsShown) closeSettings() else openSettings("button")
        }
        render()
        return panel
    }

    private fun buildSettings(panel: SettingsPanel): View {
        settings = panel
        watch(panel, "settings")
        return panel
    }

    /** Logs what reaches a panel: its keys, its pointer events and its focus. */
    private fun watch(panel: PanelRoot, name: String) {
        panel.onKey = { onKey(it, name) }
        panel.onPointer = { onUncapturedEvent(it, name) }
        panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                step(
                    "$name panel attached density=${view.resources.displayMetrics.density} " +
                        "windowFocus=${view.hasWindowFocus()}",
                )
            }

            override fun onViewDetachedFromWindow(view: View) = step("$name panel detached")
        })
        panel.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            RemoteLog.log("FOCUS", "$name=$focused captured=$pointerCaptured input=$inputOn")
        }
    }

    private fun openSettings(by: String) {
        val entity = settingsEntity ?: return
        if (settingsShown) return
        guarded("settings show") {
            showPanel(PLACE_SETTINGS, entity, settingsPose())
            settingsShown = true
            RemoteSettings.settingsOpen = true
            step("settings opened by=$by")
        }
        render()
    }

    /** From [SettingsHost], and from the button of the control panel. */
    override fun closeSettings() {
        val entity = settingsEntity ?: return
        if (!settingsShown) return
        settingsShown = false
        RemoteSettings.settingsOpen = false
        step("settings closed")
        guarded("settings hide") { hidePanel(PLACE_SETTINGS, entity) }
        render()
    }

    private val refresh = object : Runnable {
        override fun run() {
            ticks++
            // Every two seconds, starting with the first run.
            if (ticks % 4 == 1) guarded("battery") { readBattery() }
            guarded("refresh") {
                learnMonitors()
                if (ticks % 4 == 0) {
                    measurePanels(seconds = 4 * REFRESH_MS / 1000f)
                    savePlaces()
                }
                render()
            }
            // Every five seconds the state goes to the log as well, so that a
            // test leaves a trace even when nothing is pressed.
            if (ticks % 10 == 0) {
                val panels = slots.filter { it.pc != null }.joinToString(" ") { slot ->
                    "${slot.name}=pc${slot.pc?.number}/m${slot.monitor + 1}:${slot.link?.state}:" +
                        "${slot.link?.pictures?.get()}"
                }
                RemoteLog.log(
                    "STATE",
                    "input=$inputOn enabled=${RemoteSettings.inputEnabled} input_pc=${Pcs.active?.number} " +
                        "keyservice=${KeyCaptureService.running} " +
                        "captured=$pointerCaptured pending=$capturePending activityFocus=${hasWindowFocus()} " +
                        "controlFocus=${controls?.hasWindowFocus()} settingsFocus=${settings?.hasWindowFocus()} " +
                        "pcs=${Pcs.list.size} panels=[$panels] " +
                        "frames=[${slots.filter { it.pc != null }.joinToString(" ") { "${it.name}:${it.frameState.label}" }}] " +
                        "look=[${lookState()}] " +
                        "sound=${RemoteSettings.soundOn} sound_pc=${RemoteSettings.soundPc} " +
                        "cap_moves=$capturedMoves forwarded_moves=$forwardedMoves uncap_moves=$uncapturedMoves " +
                        "keys_window=$keysWindow keys_panel=$keysPanel dropped_log_lines=${RemoteLog.droppedLines.get()}",
                )
            }
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    private fun render() {
        syncLook()
        syncFrames()
        if (settingsShown) settings?.refresh()
        val panel = controls ?: return
        val text = StringBuilder()
        text.append("Conflux Remote v").append(RemoteApp.version)
        text.append("   logs: ").append(RemoteLog.state).append(' ').append(RemoteLog.endpoint ?: "-").append('\n')
        if (Pcs.list.isEmpty()) text.append("No PC joined. Open the settings and join one.\n")
        for (pc in Pcs.list) {
            // The marked PC is the one the mouse and the keyboard are for.
            text.append(if (isInputTarget(pc)) "> " else "  ")
            text.append("PC ").append(pc.number).append("  ").append(pc.endpoint).append('\n')
            // In the last day of a pairing this line says when it ends.
            text.append("    pairing: ").append(SecureLink.describe(pc.endpoint)).append('\n')
            text.append("    input: ").append(pc.input.state)
            if (pc.input.roundTripMs >= 0) text.append("  ").append("%.1f".format(pc.input.roundTripMs)).append(" ms")
            pc.input.lastError?.let { text.append("  ").append(it) }
            text.append('\n')
            for (slot in slots) {
                if (slot.pc !== pc) continue
                text.append("    monitor ").append(slot.monitor + 1).append(": ")
                slot.link?.let { text.append(describe(it)) }
                text.append('\n')
            }
            text.append("    sound: ").append(pc.audio.state)
            if (pc.audio.sampleRate > 0) text.append("  ").append(pc.audio.sampleRate).append(" Hz")
            pc.audio.lastError?.let { text.append("  ").append(it) }
            text.append('\n')
        }
        text.append("input to the PC: ")
        text.append(
            when {
                !RemoteSettings.inputEnabled -> "switched off for every PC in the settings."
                !inputOn && RemoteSettings.clickTurnsInputOn -> "OFF. Click the left mouse button to turn it on."
                !inputOn -> "OFF. Ctrl+Alt+F3 turns it on."
                pointerCaptured -> "ON, mouse captured. Ctrl+Alt+F3 turns it off."
                else -> "ON, mouse not captured. Ctrl+Alt+F3 turns it off."
            },
        )
        text.append('\n').append("last event: ").append(lastEvent)
        panel.status.text = text
        panel.settingsButton.text = if (settingsShown) "Close the settings" else "Settings"
        panel.explain(RemoteSettings.lookAndClick)
    }

    private fun describe(link: VideoLink): String = buildString {
        append(link.state)
        if (link.width > 0) append("  ").append(link.width).append('x').append(link.height)
        append("  pictures ").append(link.pictures.get())
        link.lastError?.let { append("  ").append(it) }
    }

    // --- Input -------------------------------------------------------------

    /** Whether [pc] is the PC the mouse and the keyboard are for, now or with the next click. */
    override fun isInputTarget(pc: Pc) = RemoteSettings.inputEnabled && Pcs.active === pc

    /**
     * From [SettingsHost]. Switching a PC on makes it the one that gets the
     * input, and switching it off leaves none. The press on the switch has
     * moved the focus to the settings panel, so this does not start the
     * input itself: the next click of the mouse does, and is not sent.
     */
    override fun setInputTarget(pc: Pc, on: Boolean) {
        step("setting input pc=${pc.number} on=$on")
        if (on) {
            RemoteSettings.inputEnabled = true
            if (Pcs.active !== pc) Pcs.switchTo(pc, "settings") else onInputPcChanged()
        } else if (isInputTarget(pc)) {
            RemoteSettings.inputEnabled = false
            if (inputOn) inputOff("switched off in the settings")
        }
        render()
    }

    override fun inputStatus(pc: Pc): String = when {
        !isInputTarget(pc) -> "Off"
        inputOn && pointerCaptured -> "On. Ctrl+Alt+F3 turns it off."
        inputOn -> "On, the mouse is not captured yet."
        RemoteSettings.clickTurnsInputOn -> "Ready. A left click of the mouse starts it."
        else -> "Ready. Ctrl+Alt+F3 starts it."
    }

    /**
     * Sends the mouse and the keys to the PC from now on, and asks for
     * pointer capture through the window of the activity. Until capture is
     * granted, and when it never is, the movement the mouse reports without
     * capture is sent.
     */
    private fun inputOn(by: String) {
        inputOn = true
        carryX = 0f
        carryY = 0f
        KeyForwarder.capturing = true
        RemoteLog.log("CAPTURE", "input on pc=${Pcs.active?.number} by=\"$by\"")
        requestCapture(by)
        syncFrames()
    }

    private fun requestCapture(by: String) {
        // The window of the activity is refused capture while a panel holds
        // the focus, which is the case right after a press on a panel. The
        // request is made when the focus is back.
        if (!hasWindowFocus()) {
            capturePending = true
            RemoteLog.log("CAPTURE", "deferred by=\"$by\" until the window of the activity has the focus")
            return
        }
        capturePending = false
        val target = captureTarget()
        guarded("capture request") {
            val focused = target.requestFocus()
            RemoteLog.log(
                "CAPTURE",
                "request by=\"$by\" viewFocus=$focused attached=${target.isAttachedToWindow} " +
                    "activityWindowFocus=${hasWindowFocus()}",
            )
            target.requestPointerCapture()
        }
        handler.removeCallbacks(captureCheck)
        handler.postDelayed(captureCheck, CAPTURE_ANSWER_MS)
    }

    private fun inputOff(reason: String) {
        inputOn = false
        capturePending = false
        KeyForwarder.capturing = false
        // The PC will not see the release of what is held now.
        Pcs.releaseAll()
        handler.removeCallbacks(captureCheck)
        RemoteLog.log("CAPTURE", "input off reason=\"$reason\" captured=$pointerCaptured")
        lastEvent = "input off: $reason"
        if (pointerCaptured) guarded("capture release") { captureTarget().releasePointerCapture() }
        syncFrames()
    }

    /** A refused capture has no callback, so its absence is logged after a while. */
    private val captureCheck = Runnable {
        if (inputOn && !pointerCaptured) {
            RemoteLog.log("CAPTURE", "not granted after_ms=$CAPTURE_ANSWER_MS, the mouse is forwarded uncaptured")
        }
    }

    /**
     * The top view of the window of the activity. It is made focusable,
     * because captured events go to the view that holds the focus.
     */
    private fun captureTarget(): View {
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
        pointerCaptured = hasCapture
        handler.removeCallbacks(captureCheck)
        // heldButtons shows whether the system released the buttons before capture ended.
        RemoteLog.log(
            "CAPTURE",
            "state=${if (hasCapture) "on" else "off"} heldButtons=0x${hex(buttonState)} " +
                "input=$inputOn activityWindowFocus=${hasWindowFocus()}",
        )
        lastEvent = "CAPTURE ${if (hasCapture) "on" else "off"}"
        if (!hasCapture) {
            buttonState = 0
            // Capture taken away by the system, for example by a press on a
            // panel, ends the input as a whole, as it does in Remote Android.
            if (inputOn) inputOff("capture ended")
        }
        render()
    }

    private fun onCapturedEvent(e: MotionEvent, route: String): Boolean {
        noteMouse(e)
        val action = e.actionMasked
        var forPc = true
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
            sendMove(dx, dy)
        } else if (action == MotionEvent.ACTION_SCROLL) {
            sendScroll(e)
        } else if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) {
            forPc = sendButton(e)
        }
        RemoteLog.log("CAP", "${describe(e)} route=$route${if (forPc) "" else " forwarded=false"}")
        if (!isMove) lastEvent = "CAP ${MotionEvent.actionToString(action)}"
        return true
    }

    /**
     * A pointer event in the window of the activity. Those of a mouse are
     * for the PC while input is on, and a left click turns input on. The
     * rest is logged only. Returns whether the event was taken.
     */
    private fun onWindowPointerEvent(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_MOUSE)) {
            // A captured event comes by here as well, before it reaches onCapturedEvent.
            onUncapturedEvent(e, ROUTE_WINDOW)
            return false
        }
        noteMouse(e)
        if (inputOn) {
            forwardUncaptured(e)
            return true
        }
        onUncapturedEvent(e, ROUTE_WINDOW)
        if (e.actionMasked != MotionEvent.ACTION_BUTTON_PRESS) return false
        // The click itself is not for the PC, and neither is its release.
        return !leftClick.isForPc(e.actionButton == MotionEvent.BUTTON_PRIMARY, pressed = true) { startByClick(e) }
    }

    /**
     * A left click while input is off: turns input on, for the PC whose
     * screen the user looks at, or else for the one that had it last.
     * Returns false when a click is not to do that.
     */
    private fun startByClick(e: MotionEvent): Boolean {
        if (!RemoteSettings.inputEnabled || !RemoteSettings.clickTurnsInputOn || Pcs.active == null) return false
        if (!chooseByLook(BY_CLICK, held = othersHeld(e))) inputOn("mouse click")
        return true
    }

    /** Whether a button is down besides the left one. */
    private fun othersHeld(e: MotionEvent) = (e.buttonState and MotionEvent.BUTTON_PRIMARY.inv()) != 0

    /**
     * Notes what matters in every event of the mouse, with and without
     * capture: which buttons are down, and that a Ctrl is used with the mouse.
     */
    private fun noteMouse(e: MotionEvent) {
        buttonState = e.buttonState
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_SCROLL) ctrlTap.onMouse()
    }

    /**
     * Sends a mouse event that arrived without pointer capture. Its relative
     * axes carry the movement, and they go on doing so when the cursor of the
     * headset has reached an edge, so this works as captured movement does.
     */
    private fun forwardUncaptured(e: MotionEvent) {
        val action = e.actionMasked
        when (action) {
            MotionEvent.ACTION_HOVER_MOVE, MotionEvent.ACTION_MOVE -> {
                var dx = e.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                var dy = e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                for (i in 0 until e.historySize) {
                    dx += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, i)
                    dy += e.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, i)
                }
                sendMove(dx, dy)
                // Of the movement every twentieth event is logged.
                if (forwardedMoves++ % 20 == 0L) RemoteLog.log("UNCAP", "${describe(e)} via=window forwarded=true")
            }
            MotionEvent.ACTION_SCROLL -> {
                sendScroll(e)
                RemoteLog.log("UNCAP", "${describe(e)} via=window forwarded=true")
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                val forPc = sendButton(e)
                RemoteLog.log("UNCAP", "${describe(e)} via=window forwarded=$forPc")
                lastEvent = "mouse ${MotionEvent.actionToString(action)} without capture"
            }
            // ACTION_DOWN, ACTION_UP and the hover enter and exit repeat what the above say.
            else -> {}
        }
    }

    /** Sends a movement, scaled by the pointer speed of the settings. Whole pixels go, the rest waits. */
    private fun sendMove(dx: Float, dy: Float) {
        val speed = RemoteSettings.pointerSpeed
        carryX += dx * speed
        carryY += dy * speed
        val wholeX = carryX.toInt()
        val wholeY = carryY.toInt()
        carryX -= wholeX
        carryY -= wholeY
        Pcs.active?.input?.move(wholeX, wholeY)
    }

    private fun sendScroll(e: MotionEvent) {
        Pcs.active?.input?.scroll(
            (e.getAxisValue(MotionEvent.AXIS_VSCROLL) * InputProtocol.WHEEL_STEP).roundToInt(),
            (e.getAxisValue(MotionEvent.AXIS_HSCROLL) * InputProtocol.WHEEL_STEP).roundToInt(),
        )
    }

    /**
     * Sends the press or the release of a button, unless it belongs to a
     * click that moves the input to the PC the user looks at. Returns whether
     * it was for the PC.
     *
     * ACTION_DOWN and ACTION_UP are not sent for every button change, the button actions are.
     */
    private fun sendButton(e: MotionEvent): Boolean {
        val pressed = e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS
        val forPc = leftClick.isForPc(e.actionButton == MotionEvent.BUTTON_PRIMARY, pressed) {
            inputOn && chooseByLook(BY_CLICK, held = othersHeld(e))
        }
        if (forPc) wireButton(e.actionButton)?.let { Pcs.active?.input?.button(it, pressed) }
        return forPc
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
     * A key event from the window of the activity or from a panel.
     * [KeyForwarder] sends it to the PC while input is on, and logs it without
     * saying which character it types. Returns whether the key was taken.
     */
    private fun onKey(e: KeyEvent, via: String): Boolean {
        if (via == ROUTE_SERVICE) {
            serviceEvent = KeyEvent(e)
        } else {
            // A key the service saw and left to the system comes again
            // through the window. It was dealt with the first time.
            val seen = serviceEvent
            if (seen != null && seen.eventTime == e.eventTime && seen.keyCode == e.keyCode &&
                seen.action == e.action && seen.repeatCount == e.repeatCount
            ) {
                return false
            }
        }
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
            if (via == ROUTE_WINDOW) keysWindow++ else keysPanel++
        }
        val tapMs = ctrlTapMs(e)
        // Ctrl+Alt+F3 belongs to this app and reaches no PC. It works without
        // the mouse, which cannot press a switch while it is captured.
        if (e.keyCode == KeyEvent.KEYCODE_F3 && e.isCtrlPressed && e.isAltPressed) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                RemoteLog.log("KEY", "act=DOWN code=KEYCODE_F3 command=toggle-input via=$via t=${e.eventTime}")
                if (inputOn) {
                    inputOff("user by=key")
                } else if (Pcs.active != null) {
                    // The shortcut also switches the input back on after it
                    // was switched off for every PC in the settings.
                    RemoteSettings.inputEnabled = true
                    inputOn("key")
                }
                render()
            }
            return true
        }
        val result = KeyForwarder.handle(e, via)
        if (e.repeatCount == 0) lastEvent = "KEY ${result.description.substringBefore(" src=")} via=$via"
        // Only now, so that the PC that is left gets the release of Ctrl and the new one gets neither half.
        if (tapMs != null) chooseByLook(BY_CTRL, held = buttonState != 0, tapMs)
        return result.consumed
    }

    /** For how long Ctrl was down, when [e] ends a tap of it, and null otherwise. */
    private fun ctrlTapMs(e: KeyEvent): Long? {
        if (e.action != KeyEvent.ACTION_DOWN && e.action != KeyEvent.ACTION_UP) return null
        if (e.isCanceled) {
            ctrlTap.forget()
            return null
        }
        val isCtrl = e.keyCode == KeyEvent.KEYCODE_CTRL_LEFT || e.keyCode == KeyEvent.KEYCODE_CTRL_RIGHT
        return ctrlTap.onKey(
            e.keyCode,
            pressed = e.action == KeyEvent.ACTION_DOWN,
            repeat = e.repeatCount > 0,
            // A Ctrl that stands in for the Windows key is no Ctrl.
            ctrl = isCtrl && e.scanCode != KeyForwarder.windowsKeyStandIn,
            held = buttonState != 0,
            atMs = e.eventTime,
        )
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

    // The same fields as in Remote Android, so that the logs of both read alike.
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
        /** Says in the logs that an event came through the window of the activity and not through a panel. */
        const val ROUTE_WINDOW = "window"

        /** Says in the logs that a key came from the key service, before the system saw it. */
        const val ROUTE_SERVICE = "service"

        /** What moved the input to the PC the user looks at, for the logs. */
        const val BY_CLICK = "look-click"
        const val BY_CTRL = "look-ctrl"

        /** The settings app of Android itself, which the headset has but does not show in its menus. */
        const val ANDROID_SETTINGS = "com.android.settings"

        /** The request for the battery use of one app. Android has it, and the SDK for apps does not name it. */
        const val ACTION_APP_BATTERY_USAGE = "android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL"

        /** The name under which Android keeps whether an app may have settings such as an accessibility service. */
        const val OP_RESTRICTED_SETTINGS = "android:access_restricted_settings"

        const val PLACE_CONTROL = "control"
        const val PLACE_SETTINGS = "settings"

        const val MONITOR_CENTRE_HEIGHT_M = 1.3f

        const val CONTROL_WIDTH_M = 0.8f
        const val CONTROL_HEIGHT_M = 0.5f
        const val CONTROL_WIDTH_DP = 800f
        const val CONTROL_HEIGHT_DP = 500f

        const val SETTINGS_WIDTH_M = 1.0f
        const val SETTINGS_HEIGHT_M = 0.65f
        const val SETTINGS_WIDTH_DP = 1000f
        const val SETTINGS_HEIGHT_DP = 650f

        const val REFRESH_MS = 500L
        const val PROCESSOR_READ_MS = 5_000L
        const val CAPTURE_ANSWER_MS = 1_000L

        /** How often the direction of the head is read while it matters. A click and a tap of Ctrl read it once more. */
        const val LOOK_POLL_MS = 150L

        /** The next try after a reading that failed. Each one that fails is a line in the log. */
        const val LOOK_RETRY_MS = 5_000L

        /** A panel that moved by less than this, in metres or in parts of a turn, did not move. */
        const val PLACE_TOLERANCE = 0.005f

        /** A panel whose width and height are within this of what is wanted has the right shape. */
        const val SHAPE_TOLERANCE_M = 0.0005f

        /** The frame while the mouse and the keyboard go to the PC: the accent colour of the settings. */
        const val FRAME_LIVE = 0xFF378ADD.toInt()

        /** The frame of the PC that has the input while the input is off. */
        const val FRAME_PAUSED = 0xFF6B7482.toInt()

        /** The frame of a screen whose PC a click would choose: a dark amber, apart from the blue and the grey of the others. */
        const val FRAME_TARGET = 0xFF8A5F14.toInt()

        /** How thick a bar of the frame is from front to back. */
        const val FRAME_DEPTH_M = 0.004f

        // The user sits at the origin and looks along +z. Heights are from the floor.
        // Each call makes a pose of its own, because a pose can be changed in place.
        fun controlPose() = Pose(Vector3(0f, 0.6f, 1.3f))

        /** To the left of the control panel, within reach of a controller, turned to the user. */
        fun settingsPose() = poseAround(-48f, 1.25f, 0.85f)

        fun floats(pose: Pose) = floatArrayOf(pose.t.x, pose.t.y, pose.t.z, pose.q.w, pose.q.x, pose.q.y, pose.q.z)

        /**
         * The place of a panel that stands [degrees] to the right of straight
         * ahead, [distance] metres away at [height], and faces the origin.
         *
         * A panel without rotation, straight ahead, faces the user, and its
         * +z axis points away from them. Turned by the angle around the
         * vertical axis, that axis points from the user to the new place.
         */
        fun poseAround(degrees: Float, distance: Float, height: Float): Pose {
            val angle = Math.toRadians(degrees.toDouble())
            val x = (distance * sin(angle)).toFloat()
            val z = (distance * cos(angle)).toFloat()
            val half = (angle / 2).toFloat()
            return Pose(Vector3(x, height, z), Quaternion(cos(half), 0f, sin(half), 0f))
        }
    }
}
