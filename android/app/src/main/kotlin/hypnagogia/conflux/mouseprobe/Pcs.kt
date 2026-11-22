package hypnagogia.conflux.mouseprobe

import android.content.SharedPreferences

/** One PC the phone is connected to, with its input connection and its image. */
class Pc(val number: Int, val endpoint: RemoteLog.Endpoint, monitor: Int) {
    val input = InputLink("pc=$number", endpoint)
    val video = VideoLink("pc=$number", endpoint)

    /** Index of the monitor the user wants to see. */
    var monitor = monitor
}

/**
 * The PCs the phone is connected to.
 *
 * The connections to all of them stay open. Exactly one PC is active: it
 * receives the input, and its image is the large one. A switch changes which
 * one that is and closes and opens no connection.
 *
 * Used from the main thread only.
 */
object Pcs {
    private const val KEY_ACTIVE = "active_pc"

    private lateinit var prefs: SharedPreferences

    var list: List<Pc> = emptyList()
        private set

    private var activeIndex = 0

    val active: Pc?
        get() = list.getOrNull(activeIndex)

    /** Called after the active PC changed. */
    var onSwitched: (() -> Unit)? = null

    fun init(prefs: SharedPreferences) {
        this.prefs = prefs
    }

    /** Connects to the PCs at [endpoints] in place of the present ones. The logs go to the first. */
    fun connect(endpoints: List<RemoteLog.Endpoint>) {
        disconnect()
        if (endpoints.isEmpty()) return
        list = endpoints.mapIndexed { index, endpoint ->
            Pc(index + 1, endpoint, prefs.getInt(monitorKey(endpoint), 0))
        }
        activeIndex = prefs.getInt(KEY_ACTIVE, 0).coerceIn(list.indices)
        RemoteLog.connect(endpoints.first())
        RemoteLog.log("PCS", "connecting count=${list.size} active=pc=${activeIndex + 1} to=\"${endpoints.joinToString(" ")}\"")
    }

    fun disconnect() {
        if (list.isEmpty()) return
        for (pc in list) {
            pc.input.close()
            pc.video.close()
        }
        list = emptyList()
        RemoteLog.log("PCS", "disconnected")
        RemoteLog.disconnect()
    }

    /** Makes the next PC of the list the active one, and after the last the first. */
    fun switchToNext(by: String) {
        if (list.size < 2) return
        val previous = list[activeIndex]
        activeIndex = (activeIndex + 1) % list.size
        val next = list[activeIndex]

        // The PC that is left will not see the release of what is held now,
        // and the new one must not get the rest of a press it never saw.
        previous.input.releaseAll()
        KeyForwarder.switched()

        prefs.edit().putInt(KEY_ACTIVE, activeIndex).apply()
        RemoteLog.log(
            "SWITCH",
            "to=pc=${next.number} from=pc=${previous.number} by=$by input=${next.input.state} " +
                "image=${next.video.state}",
        )
        onSwitched?.invoke()
    }

    fun setMonitor(pc: Pc, monitor: Int) {
        pc.monitor = monitor
        prefs.edit().putInt(monitorKey(pc.endpoint), monitor).apply()
    }

    /** Capture ended or a device went away, so nothing is held on any PC. */
    fun releaseAll() {
        for (pc in list) pc.input.releaseAll()
    }

    private fun monitorKey(endpoint: RemoteLog.Endpoint) = "image_monitor@$endpoint"
}
