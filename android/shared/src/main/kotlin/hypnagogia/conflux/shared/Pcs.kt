package hypnagogia.conflux.shared

import android.content.SharedPreferences

/** One PC the phone is connected to, with its input connection, its image and its sound. */
class Pc(val number: Int, val endpoint: RemoteLog.Endpoint, monitor: Int) {
    val input = InputLink("pc=$number", endpoint)
    val video = VideoLink("pc=$number", endpoint)

    /** Silent, and without a connection, until an app turns it on. */
    val audio = AudioLink("pc=$number", endpoint)

    /** Index of the monitor the user wants to see. */
    var monitor = monitor
}

/**
 * The PCs the phone is connected to, and the ones it was connected to before.
 *
 * A PC is joined and left by itself, without touching the connections to the
 * others. The connections to all joined PCs stay open. Exactly one of them is
 * active: it receives the input, and its image is the large one. A switch
 * changes which one that is and closes and opens no connection.
 *
 * Used from the main thread only.
 */
object Pcs {
    private const val KEY_ACTIVE = "active_pc"
    private const val KEY_JOINED = "joined_pcs"
    private const val KEY_HISTORY = "pc_history"
    private const val KEY_LOG_PC = "log_pc"

    // Before the history existed, one field held the addresses and a flag
    // said whether they were connected.
    private const val KEY_OLD_ADDRESSES = "log_target"
    private const val KEY_OLD_CONNECTED = "log_enabled"

    private const val HISTORY_LIMIT = 20

    private lateinit var prefs: SharedPreferences

    /** The joined PCs, ordered by their number. */
    var list: List<Pc> = emptyList()
        private set

    /** Every address that was joined and not forgotten, the latest first. */
    var history: List<RemoteLog.Endpoint> = emptyList()
        private set

    var active: Pc? = null
        private set

    /**
     * The PC that gets the logs of the app. It is the one the user chose, and
     * while that one is not joined, the joined PC with the lowest number.
     */
    var logPc: Pc? = null
        private set

    /** Called after a PC was joined or left, or the history changed. */
    var onChanged: (() -> Unit)? = null

    /** Called after the active PC changed. */
    var onSwitched: (() -> Unit)? = null

    /** Reads the history and joins the PCs that were joined when the app was last used. */
    fun init(prefs: SharedPreferences) {
        this.prefs = prefs
        val old = parse(prefs.getString(KEY_OLD_ADDRESSES, null))
        history = if (prefs.contains(KEY_HISTORY)) parse(prefs.getString(KEY_HISTORY, null)) else old
        val joined = when {
            prefs.contains(KEY_JOINED) -> parse(prefs.getString(KEY_JOINED, null))
            prefs.getBoolean(KEY_OLD_CONNECTED, false) -> old
            else -> emptyList()
        }
        // The logs keep going where they went before there was a choice.
        if (!prefs.contains(KEY_LOG_PC) && old.isNotEmpty()) {
            prefs.edit().putString(KEY_LOG_PC, old.first().toString()).apply()
        }
        // Joining stores the active PC, so the stored one is read first.
        val activeIndex = prefs.getInt(KEY_ACTIVE, 0)
        for (endpoint in joined) join(endpoint)
        list.getOrNull(activeIndex)?.let { active = it }
        changed()
    }

    /** Connects to the PC at [endpoint] and keeps the connection until it is left. */
    fun join(endpoint: RemoteLog.Endpoint): Pc {
        list.firstOrNull { it.endpoint == endpoint }?.let { return it }
        val number = (1..list.size + 1).first { candidate -> list.none { it.number == candidate } }
        val pc = Pc(number, endpoint, prefs.getInt(monitorKey(endpoint), 0))
        list = (list + pc).sortedBy { it.number }
        history = (listOf(endpoint) + history.filter { it != endpoint }).take(HISTORY_LIMIT)
        if (active == null) active = pc
        RemoteLog.log("PCS", "joined pc=$number to=$endpoint count=${list.size}")
        changed()
        return pc
    }

    /** Ends the connections to [pc]. The others stay as they are. */
    fun leave(pc: Pc) {
        if (pc !in list) return
        pc.input.close()
        pc.video.close()
        pc.audio.close()
        list = list - pc
        RemoteLog.log("PCS", "left pc=${pc.number} from=${pc.endpoint} count=${list.size}")
        val wasActive = active === pc
        if (wasActive) {
            active = list.firstOrNull()
            // What is held now was pressed for the PC that is gone.
            KeyForwarder.switched()
        }
        changed()
        if (wasActive) onSwitched?.invoke()
    }

    /** Removes [endpoint] from the history. A PC that is joined stays joined. */
    fun forget(endpoint: RemoteLog.Endpoint) {
        history = history - endpoint
        changed()
    }

    /** Makes the next PC of the list the active one, and after the last the first. */
    fun switchToNext(by: String) {
        if (list.size < 2) return
        switchTo(list[(list.indexOf(active) + 1) % list.size], by)
    }

    fun switchTo(pc: Pc, by: String) {
        val previous = active
        if (pc === previous || pc !in list) return

        // The PC that is left will not see the release of what is held now,
        // and the new one must not get the rest of a press it never saw.
        previous?.input?.releaseAll()
        KeyForwarder.switched()

        active = pc
        prefs.edit().putInt(KEY_ACTIVE, list.indexOf(pc)).apply()
        RemoteLog.log(
            "SWITCH",
            "to=pc=${pc.number} from=pc=${previous?.number} by=$by input=${pc.input.state} image=${pc.video.state}",
        )
        onSwitched?.invoke()
    }

    /** Sends the logs of the app to [pc] from now on, and again whenever it is joined. */
    fun sendLogsTo(pc: Pc) {
        prefs.edit().putString(KEY_LOG_PC, pc.endpoint.toString()).apply()
        changed()
    }

    fun setMonitor(pc: Pc, monitor: Int) {
        pc.monitor = monitor
        prefs.edit().putInt(monitorKey(pc.endpoint), monitor).apply()
    }

    /** Capture ended or a device went away, so nothing is held on any PC. */
    fun releaseAll() {
        for (pc in list) pc.input.releaseAll()
    }

    /** Stores the state, points the logs at their PC and tells the screen. */
    private fun changed() {
        val chosen = prefs.getString(KEY_LOG_PC, null)
        logPc = list.firstOrNull { it.endpoint.toString() == chosen } ?: list.firstOrNull()
        val logTarget = logPc?.endpoint
        if (logTarget == null) {
            RemoteLog.disconnect()
        } else if (RemoteLog.endpoint != logTarget) {
            RemoteLog.connect(logTarget)
        }
        prefs.edit()
            .putString(KEY_JOINED, list.joinToString(" ") { it.endpoint.toString() })
            .putString(KEY_HISTORY, history.joinToString(" "))
            .putInt(KEY_ACTIVE, list.indexOf(active).coerceAtLeast(0))
            .apply()
        onChanged?.invoke()
    }

    private fun parse(addresses: String?): List<RemoteLog.Endpoint> =
        RemoteLog.parseEndpoints(addresses.orEmpty()).orEmpty()

    private fun monitorKey(endpoint: RemoteLog.Endpoint) = "image_monitor@$endpoint"
}
