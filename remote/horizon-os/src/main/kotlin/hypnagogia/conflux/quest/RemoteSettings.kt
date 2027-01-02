package hypnagogia.conflux.quest

import android.content.SharedPreferences
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** A monitor of a PC, as that PC last listed it. */
class KnownMonitor(val width: Int, val height: Int, val primary: Boolean)

/**
 * The text forms of what the settings store. They are kept apart from
 * Android, so that they can be tested on the PC.
 */
object Stored {
    /** For example `1920x1080p 1680x1050`, where `p` marks the primary monitor. */
    fun encodeMonitors(monitors: List<KnownMonitor>): String =
        monitors.joinToString(" ") { "${it.width}x${it.height}${if (it.primary) "p" else ""}" }

    /** What cannot be read is left out, so a damaged entry costs the list and nothing else. */
    fun decodeMonitors(text: String?): List<KnownMonitor> {
        val result = ArrayList<KnownMonitor>()
        for (part in text.orEmpty().split(' ')) {
            if (part.isBlank()) continue
            val primary = part.endsWith("p")
            val size = part.removeSuffix("p").split('x')
            val width = size.getOrNull(0)?.toIntOrNull() ?: return emptyList()
            val height = size.getOrNull(1)?.toIntOrNull() ?: return emptyList()
            if (size.size != 2 || width <= 0 || height <= 0) return emptyList()
            result += KnownMonitor(width, height, primary)
        }
        return result
    }

    fun encodeIndexes(indexes: Set<Int>): String = indexes.sorted().joinToString(",")

    fun decodeIndexes(text: String): Set<Int> =
        text.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it >= 0 }.toSet()

    fun encodeFloats(values: FloatArray): String = values.joinToString(" ")

    /** Null unless the text holds exactly [count] numbers. */
    fun decodeFloats(text: String?, count: Int): FloatArray? {
        val parts = text.orEmpty().split(' ').filter { it.isNotBlank() }
        if (parts.size != count) return null
        val values = FloatArray(count)
        for (i in 0 until count) {
            val value = parts[i].toFloatOrNull() ?: return null
            if (value.isNaN() || value.isInfinite()) return null
            values[i] = value
        }
        return values
    }
}

/**
 * What the user chose in the settings panel, kept across starts of the app.
 * Every value is stored the moment it is set.
 *
 * Used from the main thread only.
 */
object RemoteSettings {
    const val WIDTH_MIN_M = 1.0f
    const val WIDTH_MAX_M = 2.4f
    const val DISTANCE_MIN_M = 0.8f
    const val DISTANCE_MAX_M = 2.5f
    const val SPEED_MIN = 0.5f
    const val SPEED_MAX = 2.0f

    private lateinit var prefs: SharedPreferences

    fun init(prefs: SharedPreferences) {
        this.prefs = prefs
    }

    // --- Layout ------------------------------------------------------------

    /** Width of a monitor panel in metres. [PanelSize] makes the size of a panel from it and the picture. */
    var panelWidthM by FloatSetting("panel_width_m", 1.6f, WIDTH_MIN_M, WIDTH_MAX_M)

    /** How far from the user the starting layout puts the monitor panels. */
    var distanceM by FloatSetting("panel_distance_m", 1.6f, DISTANCE_MIN_M, DISTANCE_MAX_M)

    /** Whether the places the panels were moved to are stored and restored. */
    var keepPlaces by BooleanSetting("keep_places", true)

    /** Passthrough: the room stays visible, and with it the keyboard and the mouse. */
    var showRoom by BooleanSetting("show_room", true)

    var settingsOpen by BooleanSetting("settings_open", true)

    /** Whether the screens of the PC that has the input stand in a frame. */
    var frameOn by BooleanSetting("frame_on", true)

    /** Width of the bars of that frame in millimetres. */
    var frameMm by IntSetting("frame_mm", 6)

    // --- Input -------------------------------------------------------------

    /** False while no PC is to get the mouse and the keyboard at all. */
    var inputEnabled by BooleanSetting("input_enabled", true)

    var clickTurnsInputOn by BooleanSetting("click_turns_input_on", true)

    /** Whether a left click or a tap of Ctrl moves the input to the PC whose screen the user looks at. */
    var lookAndClick by BooleanSetting("look_and_click", true)

    /** The movement of the mouse is multiplied by this before it goes to the PC. */
    var pointerSpeed by FloatSetting("pointer_speed", 1.0f, SPEED_MIN, SPEED_MAX)

    /**
     * Scan code of the key that goes to the PC as its Windows key, zero for
     * none, which is the default. It is the way out when the key service,
     * which keeps the Windows key itself from the headset, cannot be turned on.
     */
    var windowsKeyStandIn by IntSetting("windows_key_stand_in", 0)

    /** Linux key codes of the keys offered as a stand-in. */
    const val KEY_RIGHT_CTRL = 97
    const val KEY_MENU = 127
    const val KEY_CAPS_LOCK = 58

    // --- Sound -------------------------------------------------------------

    // The key is that of v0.1.2, which had one switch for the sound.
    var soundOn by BooleanSetting("sound_on", true)

    /** The address of the PC whose sound is played, null before one was chosen. */
    var soundPc: String?
        get() = prefs.getString("sound_pc", null)
        set(value) = prefs.edit().putString("sound_pc", value).apply()

    var soundFollowsInput by BooleanSetting("sound_follows_input", true)

    // --- Image -------------------------------------------------------------

    /** Highest frame rate asked of a PC, zero for the default of the PC. */
    var maxFps by IntSetting("image_max_fps", 0)

    /** Highest bit rate asked of a PC in kbit/s, zero for the default of the PC. */
    var maxBitrateKbps by IntSetting("image_max_bitrate_kbps", 0)

    /** Whether the monitors of a PC that does not have the input are asked for at [LOWER_FPS]. */
    var lowerRateWithoutInput by BooleanSetting("image_lower_rate_without_input", false)

    const val LOWER_FPS = 1

    // --- Battery -----------------------------------------------------------

    /** Whether the header of the settings panel shows the battery also while nothing is wrong with it. */
    var batteryInHeader by BooleanSetting("battery_in_header", true)

    /** The level in percent from which the battery counts as low, zero for no such warning. */
    var batteryLowPercent by IntSetting("battery_low_percent", 20)

    /** Whether it is a warning when the headset is plugged in and loses charge all the same. */
    var batteryWarnLosing by BooleanSetting("battery_warn_losing", true)

    /** Whether the readings of the battery and of the processor go to the log. A warning goes there either way. */
    var batteryLog by BooleanSetting("battery_log", true)

    /**
     * The performance the app asks of the headset: [PERFORMANCE_HIGH], which
     * is what Spatial SDK asks for by itself, or [PERFORMANCE_LOW]. It is an
     * experiment: what the lower one changes was not measured.
     */
    var performanceLevel by IntSetting("performance_level", PERFORMANCE_HIGH)

    const val PERFORMANCE_HIGH = 0
    const val PERFORMANCE_LOW = 1

    // --- Per PC ------------------------------------------------------------

    /** The monitors [endpoint] listed last, empty before it listed any. */
    fun knownMonitors(endpoint: String): List<KnownMonitor> =
        Stored.decodeMonitors(prefs.getString("monitors@$endpoint", null))

    fun setKnownMonitors(endpoint: String, monitors: List<KnownMonitor>) =
        prefs.edit().putString("monitors@$endpoint", Stored.encodeMonitors(monitors)).apply()

    /** Indexes of the monitors of [endpoint] that are shown. Null before anything was chosen for that PC. */
    fun monitorsOn(endpoint: String): Set<Int>? =
        prefs.getString("monitors_on@$endpoint", null)?.let { Stored.decodeIndexes(it) }

    fun setMonitorsOn(endpoint: String, indexes: Set<Int>) =
        prefs.edit().putString("monitors_on@$endpoint", Stored.encodeIndexes(indexes)).apply()

    // --- Places of the panels ----------------------------------------------

    /** Position and rotation of the panel [name] as seven numbers, null when none is stored. */
    fun place(name: String): FloatArray? = Stored.decodeFloats(prefs.getString(PLACE_PREFIX + name, null), 7)

    fun setPlace(name: String, values: FloatArray) =
        prefs.edit().putString(PLACE_PREFIX + name, Stored.encodeFloats(values)).apply()

    fun clearPlaces() {
        val editor = prefs.edit()
        for (key in prefs.all.keys) if (key.startsWith(PLACE_PREFIX)) editor.remove(key)
        editor.apply()
    }

    private const val PLACE_PREFIX = "place@"

    private class BooleanSetting(val key: String, val default: Boolean) : ReadWriteProperty<RemoteSettings, Boolean> {
        override fun getValue(thisRef: RemoteSettings, property: KProperty<*>) = prefs.getBoolean(key, default)

        override fun setValue(thisRef: RemoteSettings, property: KProperty<*>, value: Boolean) =
            prefs.edit().putBoolean(key, value).apply()
    }

    private class IntSetting(val key: String, val default: Int) : ReadWriteProperty<RemoteSettings, Int> {
        override fun getValue(thisRef: RemoteSettings, property: KProperty<*>) = prefs.getInt(key, default)

        override fun setValue(thisRef: RemoteSettings, property: KProperty<*>, value: Int) =
            prefs.edit().putInt(key, value).apply()
    }

    private class FloatSetting(val key: String, val default: Float, val min: Float, val max: Float) :
        ReadWriteProperty<RemoteSettings, Float> {
        override fun getValue(thisRef: RemoteSettings, property: KProperty<*>) =
            prefs.getFloat(key, default).coerceIn(min, max)

        override fun setValue(thisRef: RemoteSettings, property: KProperty<*>, value: Float) =
            prefs.edit().putFloat(key, value.coerceIn(min, max)).apply()
    }
}
