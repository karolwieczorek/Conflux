package hypnagogia.conflux.quest

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import hypnagogia.conflux.shared.CodeInput
import hypnagogia.conflux.shared.InputLink
import hypnagogia.conflux.shared.KeyForwarder
import hypnagogia.conflux.shared.Pc
import hypnagogia.conflux.shared.Pcs
import hypnagogia.conflux.shared.RemoteLog
import hypnagogia.conflux.shared.SecureLink
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs

/** What the settings panel asks of the activity, which owns the panels, the input and the sound. */
interface SettingsHost {
    fun isMonitorOn(pc: Pc, monitor: Int): Boolean

    fun setMonitorOn(pc: Pc, monitor: Int, on: Boolean)

    /** The state of the stream of that monitor, empty while it is off. */
    fun monitorStatus(pc: Pc, monitor: Int): String

    /** Whether [pc] is the PC the mouse and the keyboard are for. */
    fun isInputTarget(pc: Pc): Boolean

    fun setInputTarget(pc: Pc, on: Boolean)

    fun inputStatus(pc: Pc): String

    fun isSoundOn(pc: Pc): Boolean

    fun setSoundOn(pc: Pc, on: Boolean)

    fun soundStatus(pc: Pc): String

    fun leave(pc: Pc)

    /** Opens the settings of the system in which the key service is turned on. */
    fun openKeyServiceSettings()

    /** Opens the page of the system about this app. */
    fun openAppInfo()

    /** How Android treats the restricted settings of this app: `allowed`, `ignored`, `errored` or another word. */
    fun restrictedSettings(): String

    /** A value of [RemoteSettings] changed and is to be applied. [what] names it for the log. */
    fun settingChanged(what: String)

    fun resetLayout()

    fun closeSettings()

    /** The battery of the headset as it was last read, with what follows from it. */
    val battery: BatteryWatch

    /**
     * Opens the page of Android's settings that says how much of the battery
     * each app used. False when the system started no such page.
     */
    fun openBatteryUsage(): Boolean

    /**
     * Opens the page of Android's settings about the battery use of this
     * app, or failing that the page about this app, which leads there.
     */
    fun openAppBatteryUsage(): Boolean

    /** How much of the processor this app uses, and which of its threads use it. */
    val processor: ProcessorWatch

    /** What the headset made of the last request for a performance level, empty before one was made. */
    fun performanceAnswer(): String
}

/**
 * The settings panel: plain Android views that Spatial SDK shows as a panel
 * in space.
 *
 * A column on the left chooses the page. Every joined PC has a page of its
 * own, with a switch for each of its monitors, one for the mouse and the
 * keyboard, and one for its sound. The page of the connections lists the PCs
 * and joins and leaves them, and the other pages hold what applies to all.
 *
 * Every control is a view that takes a plain click, because a click is what
 * a controller or a pinch of the hand delivers reliably. There is no slider
 * to drag and no list that opens in a window of its own.
 */
class SettingsPanel(context: Context, private val host: SettingsHost) : PanelRoot(context) {

    private val nav = LinearLayout(context)
    private val content = LinearLayout(context)

    /** The page shown: one of the PAGE names, or the address of a PC. */
    private var page = PAGE_CONNECTIONS

    /** What the page was built from. When it changes, the page is built again. */
    private var builtFrom = ""

    /** Bring the texts and the switches of the page up to date. */
    private val updaters = ArrayList<() -> Unit>()

    /** What the last try to pair with a PC came to, in words. */
    private val pairingResults = HashMap<RemoteLog.Endpoint, String>()

    /** Said on the page of the battery when a page of Android's settings did not open. */
    private var usageNote: String? = null

    /** The battery in the header, next to the button that closes the panel. */
    private val headerBattery = TextView(context)

    /** When the panel was last refreshed, which happens only while it is shown. */
    private var refreshedAtMs = 0L

    private var pulsing = false

    /**
     * Fades the battery in the header out and in while the battery is low.
     * It is stepped by hand and not by an animator, because Android can turn
     * animators off to save power, which is when this one is wanted.
     */
    private val pulse = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            if (host.battery.warning != BatteryWarning.LOW || now - refreshedAtMs > PULSE_ENDS_AFTER_MS) {
                pulsing = false
                headerBattery.alpha = 1f
                return
            }
            // From 1 down to 0 and back, once in a period.
            val wave = abs(2f * (now % PULSE_MS) / PULSE_MS - 1f)
            headerBattery.alpha = PULSE_DIM + (1f - PULSE_DIM) * wave
            postDelayed(this, PULSE_STEP_MS)
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(BACKGROUND)

        val header = LinearLayout(context)
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(20), dp(10), dp(12), dp(10))
        header.addView(text("Settings", 18f, TEXT, bold = true))
        header.addView(
            text("Conflux Remote v${RemoteApp.version}", 13f, MUTED).apply { setPadding(dp(12), 0, 0, 0) },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        headerBattery.textSize = 13f
        headerBattery.setTextColor(SECONDARY)
        headerBattery.setPadding(dp(12), 0, dp(12), 0)
        header.addView(headerBattery)
        header.addView(action("Close") { host.closeSettings() })
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(line(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))

        val body = LinearLayout(context)
        nav.orientation = VERTICAL
        nav.setPadding(dp(8), dp(8), dp(8), dp(8))
        body.addView(ScrollView(context).apply { addView(nav) }, LayoutParams(dp(210), LayoutParams.MATCH_PARENT))
        body.addView(line(), LayoutParams(dp(1), LayoutParams.MATCH_PARENT))
        content.orientation = VERTICAL
        content.setPadding(dp(20), dp(4), dp(20), dp(16))
        body.addView(ScrollView(context).apply { addView(content) }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        build()
    }

    /** Called twice a second, and after anything changed. */
    fun refresh() {
        showBattery()
        if (signature() != builtFrom) build() else for (update in updaters) update()
    }

    /**
     * The battery in the header. It is yellow while the headset is plugged
     * in and loses charge, and red and pulsing while the battery is low.
     */
    private fun showBattery() {
        val battery = host.battery
        headerBattery.text = battery.headerText(always = RemoteSettings.batteryInHeader)
        headerBattery.setTextColor(
            when (battery.warning) {
                BatteryWarning.LOW -> BATTERY_LOW
                BatteryWarning.LOSING -> BATTERY_LOSING
                BatteryWarning.NONE -> SECONDARY
            },
        )
        refreshedAtMs = SystemClock.uptimeMillis()
        if (battery.warning == BatteryWarning.LOW && !pulsing) {
            pulsing = true
            post(pulse)
        }
    }

    // --- Pages -------------------------------------------------------------

    /** Everything a page is built from, so that a change of it is noticed. */
    private fun signature(): String = buildString {
        append(page)
        for (pc in Pcs.list) {
            append('|').append(pc.number).append('@').append(pc.endpoint)
            append('#').append(RemoteSettings.knownMonitors(pc.endpoint.toString()).size)
        }
        append("|history=").append(Pcs.history.size)
    }

    private fun build() {
        // The page of a PC that was left gives way to the list of connections.
        if (!page.startsWith("page:") && Pcs.list.none { it.endpoint.toString() == page }) page = PAGE_CONNECTIONS
        builtFrom = signature()
        updaters.clear()

        nav.removeAllViews()
        navItem("Connections", PAGE_CONNECTIONS, null)
        for (pc in Pcs.list) navItem("PC ${pc.number}", pc.endpoint.toString(), pc)
        nav.addView(line(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1)).apply { setMargins(dp(4), dp(8), dp(4), dp(8)) })
        navItem("Layout", PAGE_LAYOUT, null)
        navItem("Input", PAGE_INPUT, null)
        navItem("Image", PAGE_IMAGE, null)
        navItem("Battery", PAGE_BATTERY, null)
        navItem("About", PAGE_ABOUT, null)

        content.removeAllViews()
        when (page) {
            PAGE_CONNECTIONS -> buildConnections()
            PAGE_LAYOUT -> buildLayout()
            PAGE_INPUT -> buildInput()
            PAGE_IMAGE -> buildImage()
            PAGE_BATTERY -> buildBattery()
            PAGE_ABOUT -> buildAbout()
            else -> Pcs.list.firstOrNull { it.endpoint.toString() == page }?.let { buildPc(it) }
        }
        for (update in updaters) update()
    }

    private fun navItem(label: String, target: String, pc: Pc?) {
        val item = LinearLayout(context)
        item.gravity = Gravity.CENTER_VERTICAL
        item.setPadding(dp(if (pc != null) 24 else 12), dp(10), dp(10), dp(10))
        val selected = page == target
        if (selected) item.background = rounded(SELECTED)
        item.addView(
            text(label, 15f, if (selected) TEXT else SECONDARY, bold = selected),
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        if (pc != null) {
            // Says without opening the page which PC has the input and which one is heard.
            val marks = text("", 11f, ACCENT)
            item.addView(marks)
            updaters += {
                marks.text = listOfNotNull(
                    "not paired".takeIf { SecureLink.standing(pc.endpoint)?.paired == false },
                    "pair again".takeIf { SecureLink.endsSoon(pc.endpoint) },
                    "input".takeIf { host.isInputTarget(pc) },
                    "sound".takeIf { host.isSoundOn(pc) },
                ).joinToString(" · ")
            }
        }
        item.setOnClickListener {
            page = target
            build()
        }
        nav.addView(item, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun buildConnections() {
        heading("Connected")
        if (Pcs.list.isEmpty()) note("No PC is joined. Type the address of one below.")
        for (pc in Pcs.list) {
            row("PC ${pc.number} · ${pc.endpoint}", { connection(pc) }, action("Leave") { host.leave(pc) })
        }

        heading("Join a PC")
        val address = EditText(context)
        address.hint = "host or host:port"
        address.isSingleLine = true
        address.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        address.textSize = 15f
        address.setTextColor(TEXT)
        address.setHintTextColor(MUTED)
        val joinRow = LinearLayout(context)
        joinRow.gravity = Gravity.CENTER_VERTICAL
        joinRow.setPadding(0, dp(6), 0, dp(6))
        joinRow.addView(address, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        joinRow.addView(
            action("Join") {
                val targets = RemoteLog.parseEndpoints(address.text.toString())
                if (targets == null) {
                    address.error = "Enter an address as host or host:port"
                } else {
                    address.text.clear()
                    for (target in targets) Pcs.join(target)
                    refresh()
                }
            },
        )
        content.addView(joinRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val before = Pcs.history.filter { endpoint -> Pcs.list.none { it.endpoint == endpoint } }
        if (before.isNotEmpty()) heading("History")
        for (endpoint in before) {
            row(
                endpoint.toString(),
                null,
                action("Join") {
                    Pcs.join(endpoint)
                    refresh()
                },
                action("Forget") {
                    Pcs.forget(endpoint)
                    refresh()
                },
            )
        }
    }

    private fun buildPc(pc: Pc) {
        row("PC ${pc.number} · ${pc.endpoint}", { connection(pc) })

        heading("Pairing")
        row(
            "This headset and the node of this PC",
            { pairingStatus(pc) },
            action("Unpair") {
                SecureLink.forget(pc.endpoint)
                pairingResults[pc.endpoint] = "forgotten on this headset"
                RemoteLog.log("QUEST", "unpaired pc=${pc.number}")
                refresh()
            },
        )
        // The code that the pairing window of the node shows. The field
        // groups it and makes the letters capital ones as it is typed.
        val code = EditText(context)
        code.hint = "Code from the node, as ABCD-EFGH-2345"
        code.isSingleLine = true
        code.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        code.textSize = 17f
        code.typeface = Typeface.MONOSPACE
        code.setTextColor(TEXT)
        code.setHintTextColor(MUTED)
        CodeInput.attach(code)
        val pairRow = LinearLayout(context)
        pairRow.gravity = Gravity.CENTER_VERTICAL
        pairRow.setPadding(0, dp(6), 0, dp(6))
        pairRow.addView(code, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        pairRow.addView(action("Pair") { pair(pc, code) })
        content.addView(pairRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content.addView(line(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))

        heading("Monitors")
        val monitors = RemoteSettings.knownMonitors(pc.endpoint.toString())
        if (monitors.isEmpty()) note("The PC lists its monitors with its first picture.")
        monitors.forEachIndexed { index, monitor ->
            val size = "${monitor.width}×${monitor.height}"
            row(
                "Monitor ${index + 1}" + if (monitor.primary) " · primary" else "",
                { listOf(size, host.monitorStatus(pc, index)).filter { it.isNotEmpty() }.joinToString(" · ") },
                toggle({ host.isMonitorOn(pc, index) }) { host.setMonitorOn(pc, index, it) },
            )
        }

        heading("Input")
        row(
            "Mouse and keyboard",
            { host.inputStatus(pc) },
            toggle({ host.isInputTarget(pc) }) { host.setInputTarget(pc, it) },
        )

        heading("Sound")
        row("Sound of this PC", { host.soundStatus(pc) }, toggle({ host.isSoundOn(pc) }) { host.setSoundOn(pc, it) })
    }

    private fun buildLayout() {
        heading("Panels")
        row(
            "Width of a monitor panel",
            null,
            stepper({ RemoteSettings.panelWidthM }, RemoteSettings.WIDTH_MIN_M, RemoteSettings.WIDTH_MAX_M, "%.1f m") {
                RemoteSettings.panelWidthM = it
                host.settingChanged("panel_width_m=$it")
            },
        )
        row(
            "Distance of the starting layout",
            { "Used by Reset layout and for a panel shown for the first time." },
            stepper({ RemoteSettings.distanceM }, RemoteSettings.DISTANCE_MIN_M, RemoteSettings.DISTANCE_MAX_M, "%.1f m") {
                RemoteSettings.distanceM = it
                host.settingChanged("panel_distance_m=$it")
            },
        )
        row(
            "Keep the panels where you put them",
            { "Their places are restored when the app starts." },
            toggle({ RemoteSettings.keepPlaces }) {
                RemoteSettings.keepPlaces = it
                host.settingChanged("keep_places=$it")
            },
        )
        row(
            "Show the room around the panels",
            null,
            toggle({ RemoteSettings.showRoom }) {
                RemoteSettings.showRoom = it
                host.settingChanged("show_room=$it")
            },
        )
        row("Starting layout", { "Puts every panel back in front of you." }, action("Reset layout") { host.resetLayout() })

        heading("Frame")
        row(
            "Frame around the screens of the PC with the input",
            {
                "Bright while the mouse and the keyboard go to that PC, dim while input is off. " +
                    "The amber frame of look and click is shown either way."
            },
            toggle({ RemoteSettings.frameOn }) {
                RemoteSettings.frameOn = it
                host.settingChanged("frame_on=$it")
            },
        )
        row(
            "Width of the frame",
            null,
            choice(listOf("3 mm" to 3, "6 mm" to 6, "12 mm" to 12), { RemoteSettings.frameMm }) {
                RemoteSettings.frameMm = it
                host.settingChanged("frame_mm=$it")
            },
        )
    }

    private fun buildInput() {
        heading("Mouse")
        row(
            "A left click turns input on",
            { "For the PC whose input is switched on. The click itself is not sent." },
            toggle({ RemoteSettings.clickTurnsInputOn }) {
                RemoteSettings.clickTurnsInputOn = it
                host.settingChanged("click_turns_input_on=$it")
            },
        )
        row(
            "Look and click moves the input",
            {
                "Turn your head to a screen of another PC. Once it has an amber frame, a left click or a tap of Ctrl " +
                    "moves the mouse and the keyboard there. Looking alone moves nothing."
            },
            toggle({ RemoteSettings.lookAndClick }) {
                RemoteSettings.lookAndClick = it
                host.settingChanged("look_and_click=$it")
            },
        )
        row(
            "Pointer speed",
            null,
            stepper({ RemoteSettings.pointerSpeed }, RemoteSettings.SPEED_MIN, RemoteSettings.SPEED_MAX, "%.1f×") {
                RemoteSettings.pointerSpeed = it
                host.settingChanged("pointer_speed=$it")
            },
        )
        row(
            "Sound follows the input",
            { "Moving input to a PC moves the sound with it." },
            toggle({ RemoteSettings.soundFollowsInput }) {
                RemoteSettings.soundFollowsInput = it
                host.settingChanged("sound_follows_input=$it")
            },
        )

        heading("Keyboard")
        row(
            "Windows key goes to the PC only",
            {
                if (KeyCaptureService.running) {
                    "On. While input is on, the headset does not see the key."
                } else {
                    "Off. The headset opens its menu on the key and takes the input away. " +
                        "Turn on Conflux key capture in the accessibility settings."
                }
            },
            action("Accessibility") { host.openKeyServiceSettings() },
        )
        row(
            "Restricted settings of this app",
            {
                // Android sets this again whenever the app is installed from a file.
                when (val state = host.restrictedSettings()) {
                    "allowed" -> "Allowed. The service can be switched on under Accessibility."
                    "ignored" ->
                        "Blocked, and Android has shown its dialog. App info now has a menu with " +
                            "\"Allow restricted settings\"."
                    "errored" ->
                        "Blocked. Tap Conflux key capture under Accessibility to get the dialog of Android. " +
                            "Only after that does App info offer \"Allow restricted settings\"."
                    else -> "Android reports \"$state\"."
                }
            },
            action("App info") { host.openAppInfo() },
        )
        row(
            "Another key as the Windows key",
            {
                "For when the switch above cannot be turned on. The key chosen here goes to the PC " +
                    "as its Windows key, and the Windows key itself is then not sent."
            },
            choice(
                listOf(
                    "Off" to 0,
                    "Right Ctrl" to RemoteSettings.KEY_RIGHT_CTRL,
                    "Menu" to RemoteSettings.KEY_MENU,
                    "Caps Lock" to RemoteSettings.KEY_CAPS_LOCK,
                ),
                { RemoteSettings.windowsKeyStandIn },
            ) {
                RemoteSettings.windowsKeyStandIn = it
                KeyForwarder.windowsKeyStandIn = it
                host.settingChanged("windows_key_stand_in=$it")
            },
        )

        heading("Shortcuts that stay in the headset")
        row("Input on and off", null, text("Ctrl+Alt+F3", 14f, SECONDARY, mono = true))
        row("Input to the next PC", null, text("Ctrl+Alt+F1", 14f, SECONDARY, mono = true))
    }

    private fun buildImage() {
        heading("Every monitor that is on")
        row(
            "Frame rate",
            null,
            choice(listOf("PC default" to 0, "30" to 30, "60" to 60), { RemoteSettings.maxFps }) {
                RemoteSettings.maxFps = it
                host.settingChanged("image_max_fps=$it")
            },
        )
        row(
            "Bit rate, Mbit/s",
            null,
            choice(
                listOf("PC default" to 0, "5" to 5_000, "10" to 10_000, "20" to 20_000),
                { RemoteSettings.maxBitrateKbps },
            ) {
                RemoteSettings.maxBitrateKbps = it
                host.settingChanged("image_max_bitrate_kbps=$it")
            },
        )

        heading("Monitors of a PC without input")
        row(
            "Lower rate",
            { "About one picture per second, to save decoding." },
            toggle({ RemoteSettings.lowerRateWithoutInput }) {
                RemoteSettings.lowerRateWithoutInput = it
                host.settingChanged("image_lower_rate_without_input=$it")
            },
        )
    }

    private fun buildBattery() {
        val battery = host.battery

        heading("Headset")
        val level = text("", 16f, TEXT)
        updaters += { level.text = battery.levelText() }
        row("Battery", { battery.stateText() }, level)
        row("Power source", null, reported { battery.sourceText() })
        row("Charge rate", { battery.rateDetail() }, reported { battery.rateText() })

        heading("Details")
        val temperature = text("", 14f, SECONDARY)
        updaters += {
            temperature.text = battery.temperatureText()
            temperature.setTextColor(
                when (battery.temperatureBand()) {
                    BatteryTemperature.NORMAL -> SECONDARY
                    BatteryTemperature.COLD, BatteryTemperature.WARM -> BATTERY_LOSING
                    BatteryTemperature.HOT -> BATTERY_LOW
                    null -> MUTED
                },
            )
        }
        row("Temperature of the battery", { battery.temperatureDetail() }, temperature)
        row("Voltage of the battery", null, reported { battery.voltageText() })
        row("Health", null, reported { battery.healthText() })
        row("Charge cycles", null, reported { battery.cyclesText() })
        row("Heat of the headset", null, reported { battery.heatText() })
        row("Battery saver of the headset", null, reported { battery.saverText() })

        heading("What uses the battery")
        val processor = host.processor
        val used = text("", 16f, TEXT)
        updaters += { used.text = processor.percentText() }
        row("Processor used by this app", { processor.percentDetail() }, used)
        row("Where it goes", { processor.partsText() })
        row(
            "Usage by app",
            { usageNote ?: "Android counts how much of the battery each app used. The buttons open its pages for that." },
            action("All apps") {
                usageNote = "The headset did not open that page.".takeUnless { host.openBatteryUsage() }
                refresh()
            },
            action("This app") {
                usageNote = "The headset did not open that page.".takeUnless { host.openAppBatteryUsage() }
                refresh()
            },
        )

        heading("Save power")
        row(
            tagged("Performance asked of the headset", "[experimental]"),
            {
                listOf("Low lets the headset run its processor slower. What that saves is not measured.", host.performanceAnswer())
                    .filter { it.isNotEmpty() }.joinToString(" ")
            },
            choice(
                listOf("Low" to RemoteSettings.PERFORMANCE_LOW, "High" to RemoteSettings.PERFORMANCE_HIGH),
                { RemoteSettings.performanceLevel },
            ) {
                RemoteSettings.performanceLevel = it
                host.settingChanged("performance_level=$it")
            },
        )

        heading("Show and warn")
        row(
            "Show the battery in the header",
            null,
            toggle({ RemoteSettings.batteryInHeader }) {
                RemoteSettings.batteryInHeader = it
                host.settingChanged("battery_in_header=$it")
            },
        )
        row(
            "Warn when the battery is low",
            { "The header turns red and pulses." },
            choice(listOf("Off" to 0, "10%" to 10, "20%" to 20), { RemoteSettings.batteryLowPercent }) {
                RemoteSettings.batteryLowPercent = it
                host.settingChanged("battery_low_percent=$it")
            },
        )
        row(
            "Warn when it loses charge while plugged in",
            { "For a hub or a cable that brings less than the headset uses. The header turns yellow." },
            toggle({ RemoteSettings.batteryWarnLosing }) {
                RemoteSettings.batteryWarnLosing = it
                host.settingChanged("battery_warn_losing=$it")
            },
        )
        row(
            "Write the battery to the log",
            { "One line a minute, and one when the power is plugged in or out." },
            toggle({ RemoteSettings.batteryLog }) {
                RemoteSettings.batteryLog = it
                host.settingChanged("battery_log=$it")
            },
        )
    }

    /** A value at the end of a row that is kept up to date, dimmer where the headset does not report it. */
    private fun reported(read: () -> String): View {
        val view = text("", 14f, SECONDARY)
        updaters += {
            val shown = read()
            view.text = shown
            view.setTextColor(if (shown == BatteryWatch.NOT_REPORTED) MUTED else SECONDARY)
        }
        return view
    }

    private fun buildAbout() {
        heading("This app")
        row("Conflux Remote", null, text("v${RemoteApp.version}", 14f, SECONDARY))
        row("Meta Spatial SDK", null, text(BuildConfig.SPATIAL_SDK, 14f, SECONDARY))

        heading("Logs")
        row(
            "Send the logs to",
            { "${RemoteLog.state.toString().lowercase(Locale.ROOT)} · ${RemoteLog.endpoint ?: "no PC"}" },
            choice(Pcs.list.map { "PC ${it.number}" to it.number }, { Pcs.logPc?.number ?: 0 }) { number ->
                Pcs.list.firstOrNull { it.number == number }?.let { Pcs.sendLogsTo(it) }
                host.settingChanged("log_pc=$number")
            },
        )
        val lost = text("", 14f, SECONDARY)
        updaters += { lost.text = RemoteLog.droppedLines.get().toString() }
        row("Lines lost", null, lost)
    }

    /** How this headset stands with the node of [pc], and what the last try to pair came to. */
    private fun pairingStatus(pc: Pc): String =
        SecureLink.describe(pc.endpoint).replaceFirstChar { it.uppercase() } +
            (pairingResults[pc.endpoint]?.let { "\nLast try: $it" } ?: "")

    /** Pairs with [pc], with the code in [field]. The code itself is never logged or shown again. */
    private fun pair(pc: Pc, field: EditText) {
        val typed = field.text.toString()
        pairingResults[pc.endpoint] = "pairing"
        refresh()
        thread(name = "pair pc=${pc.number}", isDaemon = true) {
            val result = SecureLink.pair(pc.endpoint, typed, SecureLink.PAIR_TIMEOUT_MS)
            post {
                pairingResults[pc.endpoint] = SecureLink.explain(result)
                // A code that did not work is left in the field to be corrected.
                if (result is SecureLink.PairResult.Paired) field.text.clear()
                refresh()
            }
        }
    }

    private fun connection(pc: Pc): String = buildString {
        if (SecureLink.standing(pc.endpoint)?.paired == false) {
            append("Not paired · the code of its node goes into the page of PC ").append(pc.number)
            return@buildString
        }
        if (pc.input.state == InputLink.State.CONNECTED) {
            append("Connected")
            if (pc.input.roundTripMs >= 0) append(String.format(Locale.ROOT, " · %.1f ms", pc.input.roundTripMs))
            val node = pc.input.nodeInfo
            when {
                node != null -> append(" · node v").append(node.version)
                pc.input.nodeAsked -> append(" · node does not say its version")
            }
        } else {
            append("Connecting")
            pc.input.lastError?.let { append(" · ").append(it) }
        }
    }

    // --- Building blocks ---------------------------------------------------

    private fun heading(label: String) {
        content.addView(
            text(label, 13f, MUTED).apply { setPadding(0, dp(14), 0, dp(2)) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
    }

    private fun note(message: String) {
        content.addView(
            text(message, 14f, SECONDARY).apply { setPadding(0, dp(8), 0, dp(8)) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
        )
    }

    /** A title with a smaller word after it that says what kind of thing the row is. */
    private fun tagged(title: String, tag: String): CharSequence {
        val text = SpannableString("$title  $tag")
        val from = text.length - tag.length
        text.setSpan(RelativeSizeSpan(0.75f), from, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(ForegroundColorSpan(ACCENT), from, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    /** A line of the page: a title, under it a detail that is kept up to date, and controls on the right. */
    private fun row(title: CharSequence, detail: (() -> String)?, vararg controls: View) {
        val row = LinearLayout(context)
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(8), 0, dp(8))

        val texts = LinearLayout(context)
        texts.orientation = VERTICAL
        texts.addView(text(title, 16f, TEXT))
        if (detail != null) {
            val view = text("", 13f, SECONDARY)
            texts.addView(view)
            updaters += { view.text = detail() }
        }
        row.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        for (control in controls) {
            row.addView(
                control,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) },
            )
        }
        content.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content.addView(line(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))
    }

    /** A switch. It shows what [state] says, also when a press did not change it. */
    private fun toggle(state: () -> Boolean, set: (Boolean) -> Unit): View {
        val view = pill("", 14f)
        view.minWidth = dp(64)
        val show = {
            val on = state()
            view.text = if (on) "On" else "Off"
            view.setTextColor(if (on) ON_TEXT else SECONDARY)
            view.background = rounded(if (on) ACCENT else OFF)
        }
        updaters += show
        view.setOnClickListener {
            set(!state())
            refresh()
        }
        return view
    }

    private fun action(label: String, onClick: () -> Unit): View {
        val view = pill(label, 14f)
        view.setTextColor(TEXT)
        view.background = rounded(BACKGROUND, stroke = OUTLINE)
        view.setOnClickListener { onClick() }
        return view
    }

    /** A number with a button on each side that moves it by a tenth. */
    private fun stepper(value: () -> Float, min: Float, max: Float, format: String, set: (Float) -> Unit): View {
        val box = LinearLayout(context)
        box.gravity = Gravity.CENTER_VERTICAL
        val shown = text("", 15f, TEXT)
        shown.gravity = Gravity.CENTER
        shown.minWidth = dp(72)
        updaters += { shown.text = String.format(Locale.ROOT, format, value()) }
        // Tenths are counted as whole numbers, so that many steps add up to no error.
        val step = { by: Int -> set(((Math.round(value() * 10) + by) / 10f).coerceIn(min, max)) }
        box.addView(action("−") { step(-1); refresh() })
        box.addView(shown)
        box.addView(action("+") { step(1); refresh() })
        return box
    }

    /** One of a few values, each a button of its own. */
    private fun choice(options: List<Pair<String, Int>>, value: () -> Int, set: (Int) -> Unit): View {
        val box = LinearLayout(context)
        for ((label, option) in options) {
            val view = pill(label, 14f)
            updaters += {
                val chosen = value() == option
                view.setTextColor(if (chosen) ON_TEXT else SECONDARY)
                view.background = if (chosen) rounded(ACCENT) else rounded(BACKGROUND, stroke = OUTLINE)
            }
            view.setOnClickListener {
                set(option)
                refresh()
            }
            box.addView(view, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        }
        return box
    }

    private fun pill(label: String, size: Float): TextView {
        val view = text(label, size, TEXT)
        view.gravity = Gravity.CENTER
        view.minHeight = dp(40)
        view.minWidth = dp(44)
        view.setPadding(dp(14), dp(6), dp(14), dp(6))
        view.isClickable = true
        return view
    }

    private fun text(label: CharSequence, size: Float, color: Int, bold: Boolean = false, mono: Boolean = false): TextView {
        val view = TextView(context)
        view.text = label
        view.textSize = size
        view.setTextColor(color)
        if (mono) view.typeface = Typeface.MONOSPACE
        if (bold) view.setTypeface(view.typeface, Typeface.BOLD)
        return view
    }

    private fun line() = View(context).apply { setBackgroundColor(LINE) }

    private fun rounded(color: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(8).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private companion object {
        // Names of the pages that are not the page of a PC. An address never starts like this.
        const val PAGE_CONNECTIONS = "page:connections"
        const val PAGE_LAYOUT = "page:layout"
        const val PAGE_INPUT = "page:input"
        const val PAGE_IMAGE = "page:image"
        const val PAGE_BATTERY = "page:battery"
        const val PAGE_ABOUT = "page:about"

        /** One fade out and in of the battery in the header. */
        const val PULSE_MS = 1_200L
        const val PULSE_STEP_MS = 60L

        /** How much of the text is left at the dimmest point. */
        const val PULSE_DIM = 0.3f

        /** A panel that was not refreshed for this long is hidden, and the pulse ends. */
        const val PULSE_ENDS_AFTER_MS = 2_000L

        // The colours of the control panel, so that the two read as one app.
        const val BACKGROUND = 0xF01B1F24.toInt()
        const val SELECTED = 0xFF2C3440.toInt()
        const val LINE = 0xFF333A44.toInt()
        const val OUTLINE = 0xFF566070.toInt()
        const val OFF = 0xFF3A414C.toInt()
        const val ACCENT = 0xFF378ADD.toInt()
        const val ON_TEXT = 0xFFFFFFFF.toInt()
        const val TEXT = 0xFFE6E6E6.toInt()
        const val SECONDARY = 0xFFB4BAC4.toInt()
        const val MUTED = 0xFF8A8F98.toInt()

        // The two warnings about the battery in the header.
        const val BATTERY_LOSING = 0xFFF2C14E.toInt()
        const val BATTERY_LOW = 0xFFF26D6D.toInt()
    }
}
