package hypnagogia.conflux.node

import java.io.IOException
import java.net.Socket

/**
 * An open connection of a paired device, kept so that it can be ended from
 * outside. [socket] is the connection underneath TLS.
 */
class Link(val device: String, private val socket: Socket) {

    /**
     * Whether the node ended the connection. The thread that serves it looks
     * here before it uses anything it read and before it sends anything.
     */
    @Volatile
    var cut = false
        private set

    fun cut() {
        // The mark comes first, so that whatever still arrives finds it set.
        cut = true
        // This wakes a thread that waits for the connection. Closing is left to
        // that thread, which is the one that uses the connection.
        for (end in listOf(socket::shutdownInput, socket::shutdownOutput)) {
            try {
                end()
            } catch (_: IOException) {
            }
        }
    }
}

/** A connection that was refused, for the screen. */
class Refusal(
    /** The address without the port, which changes with every try. */
    val from: String,
    val reason: String,
    val count: Int,
    val lastMs: Long,
    internal val notedMs: Long,
)

/** Who is let in, and who is in. */
class Gate(val trust: Trust, private val uptimeMs: () -> Long) {
    private val links = ArrayList<Link>()

    @Volatile
    var refusals: List<Refusal> = emptyList()
        private set

    /**
     * Records the connection of a device. Null when the device was removed or
     * its pairing ended since the connection opened.
     */
    @Synchronized
    fun link(device: String, socket: Socket, now: Long): Link? {
        if (trust.standing(device, now) !is Standing.Paired) return null
        return Link(device, socket).also { links += it }
    }

    @Synchronized
    fun unlink(link: Link) {
        links -= link
    }

    @Synchronized
    fun linksOf(device: String): Int = links.count { it.device == device && !it.cut }

    /** Takes a device off the list and ends its connections at once. Returns how many those were. */
    @Synchronized
    fun remove(device: String): Int {
        trust.remove(device)
        return cutLinks { it.device == device }
    }

    /** Ends the connections of every device whose week is over, and says how many each had. */
    @Synchronized
    fun endPairings(now: Long): Map<Device, Int> =
        trust.devices.filter { it.ended(now) }
            .associateWith { device -> cutLinks { it.device == device.fingerprint } }
            .filterValues { it > 0 }

    @Synchronized
    fun cutAll(): Int = cutLinks { true }

    private fun cutLinks(which: (Link) -> Boolean): Int {
        val open = links.filter { !it.cut && which(it) }
        for (link in open) link.cut()
        return open.size
    }

    /**
     * Counts a refused connection, and says whether it belongs in the log: the
     * first of its kind from an address does, and the same again does only
     * after a while, because a device that is not paired tries again and again.
     */
    @Synchronized
    fun refuse(from: String, reason: String): Boolean {
        val now = uptimeMs()
        val known = refusals.firstOrNull { it.from == from && it.reason == reason }
        val news = known == null || now - known.notedMs >= REFUSAL_QUIET_MS
        val latest = Refusal(from, reason, (known?.count ?: 0) + 1, now, if (news) now else known!!.notedMs)
        refusals = (refusals.filter { it !== known } + latest).takeLast(REFUSALS_KEPT)
        return news
    }

    private companion object {
        /** How long the same refusal of the same address stays out of the log after it was written there. */
        const val REFUSAL_QUIET_MS = 60_000L

        /** How many refusals the screen shows. */
        const val REFUSALS_KEPT = 5
    }
}
