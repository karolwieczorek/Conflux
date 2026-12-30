package hypnagogia.conflux.node

import hypnagogia.conflux.shared.Pairing
import java.io.File
import java.io.IOException
import java.security.SecureRandom

/** A device that was paired with this node. The times are seconds since the Unix epoch. */
data class Device(
    /** The SHA-256 of its certificate, as hex. */
    val fingerprint: String,
    /** The model and the kind of app, as the device named itself. */
    val name: String,
    val pairedAt: Long,
    val lastSeen: Long,
) {
    val endsAt: Long get() = pairedAt + Trust.PAIRING_LASTS_S

    fun ended(now: Long): Boolean = now >= endsAt
}

/** How a device that connects stands with this node. */
sealed class Standing {
    class Paired(val endsAt: Long) : Standing()

    /** It was paired, and the week is over. */
    object Ended : Standing()
    object Unknown : Standing()
}

/** The answer to a try to pair. */
sealed class Attempt {
    /** With the proof of the node and the time the pairing ends. */
    class Paired(val proof: ByteArray, val endsAt: Long) : Attempt()
    class WrongCode(val triesLeft: Int) : Attempt()

    /** The pairing window is not open. */
    object NotOpen : Attempt()

    /** The code had three wrong tries and pairs nothing any more. */
    object Stopped : Attempt()
}

/** What the screen shows of the pairing window while it is open. */
class PairingWindow(
    /** The code in three groups of four. */
    val code: String,
    val timeLeftMs: Long,
    val stopped: Boolean,
    /** The address the last wrong try came from. */
    val lastWrongFrom: String?,
)

/**
 * Who may connect: the devices paired with this node and the code that pairs a
 * new one. The rules are in docs/pairing-protocol.md, and node/src/trust.rs is
 * the same for Windows.
 *
 * Nothing here writes a code or a key to a log.
 *
 * [node] is the fingerprint of the certificate of this node, [file] holds the
 * list of devices, and [uptimeMs] is a clock that no one can set, for the time
 * a code lives.
 */
class Trust(private val node: ByteArray, private val file: File, private val uptimeMs: () -> Long) {

    private class Window(val code: String, val openedAtMs: Long) {
        var wrongTries = 0
        var lastWrongFrom: String? = null
        val stopped: Boolean get() = wrongTries >= WRONG_TRIES
    }

    private var window: Window? = null

    @Volatile
    var devices: List<Device> = read()
        private set

    /** Why the list of devices could not be written, if it could not. */
    @Volatile
    var storeError: String? = null
        private set

    @Synchronized
    fun standing(device: String, now: Long): Standing {
        val known = devices.firstOrNull { it.fingerprint == device } ?: return Standing.Unknown
        return if (known.ended(now)) Standing.Ended else Standing.Paired(known.endsAt)
    }

    /** Notes that a paired device connected. */
    @Synchronized
    fun seen(device: String, now: Long) {
        val known = devices.firstOrNull { it.fingerprint == device } ?: return
        devices = devices.map { if (it === known) it.copy(lastSeen = now) else it }
        // A device connects many times an hour, which is not worth a write each.
        if (now - known.lastSeen >= LAST_SEEN_STEP_S) store()
    }

    /**
     * Opens the pairing window with a new code. Opening it again makes another
     * code, and the one before is gone.
     */
    @Synchronized
    fun openWindow(code: String = newCode()) {
        window = Window(code, uptimeMs())
    }

    @Synchronized
    fun closeWindow() {
        window = null
    }

    /** The pairing window, if it is open. */
    @Synchronized
    fun window(): PairingWindow? {
        val open = current() ?: return null
        return PairingWindow(
            code = open.code.chunked(4).joinToString("-"),
            timeLeftMs = open.openedAtMs + WINDOW_LASTS_MS - uptimeMs(),
            stopped = open.stopped,
            lastWrongFrom = open.lastWrongFrom,
        )
    }

    /** The window closes by itself when its time is up. */
    private fun current(): Window? {
        window?.let { if (uptimeMs() - it.openedAtMs >= WINDOW_LASTS_MS) window = null }
        return window
    }

    /**
     * Checks the proof a device sent with the code of the open window, and
     * pairs the device when it holds, which closes the window. [peer] is where
     * the try came from.
     */
    @Synchronized
    fun tryPair(device: ByteArray, name: String, proof: ByteArray, peer: String, now: Long): Attempt {
        val open = current() ?: return Attempt.NotOpen
        if (open.stopped) return Attempt.Stopped
        if (!Pairing.sameProof(proof, Pairing.proof(open.code, Pairing.ROLE_APP, device, node))) {
            open.wrongTries++
            open.lastWrongFrom = peer
            return Attempt.WrongCode(WRONG_TRIES - open.wrongTries)
        }
        // A window pairs one device. With that done it closes, and its code is
        // gone: the next device gets a window and a code of its own.
        window = null

        // Pairing again starts a new week for a device that is known.
        val fingerprint = Pairing.hex(device)
        val paired = Device(fingerprint, cleanName(name), pairedAt = now, lastSeen = now)
        devices = devices.filter { it.fingerprint != fingerprint } + paired
        store()
        return Attempt.Paired(Pairing.proof(open.code, Pairing.ROLE_NODE, device, node), paired.endsAt)
    }

    /** Takes a device off the list. It has to be paired again to connect. */
    @Synchronized
    fun remove(device: String) {
        devices = devices.filter { it.fingerprint != device }
        store()
    }

    fun nameOf(device: String): String = devices.firstOrNull { it.fingerprint == device }?.name ?: "a device"

    private fun read(): List<Device> =
        if (file.exists()) file.readLines().mapNotNull(::parse) else emptyList()

    /** Writes the list. When that fails, the list in memory stays in force. */
    private fun store() {
        storeError = try {
            val partial = File(file.path + ".new")
            partial.writeText(devices.joinToString("") { format(it) + "\n" })
            if (!partial.renameTo(file)) {
                // Windows, where the tests run, does not rename over a file.
                file.delete()
                if (!partial.renameTo(file)) throw IOException("cannot replace ${file.name}")
            }
            null
        } catch (e: IOException) {
            e.message ?: e.javaClass.simpleName
        }
    }

    companion object {
        /** How long a device stays paired. */
        const val PAIRING_LASTS_S = 7 * 24 * 60 * 60L

        /** How long the pairing window stays open, and with it how long a code lives. */
        const val WINDOW_LASTS_MS = 5 * 60 * 1_000L

        /** After this many wrong tries a code no longer pairs anything. */
        const val WRONG_TRIES = 3

        /**
         * The characters of a code: digits and capital letters without 0, O, 1
         * and I, which are easily taken for each other. There are 32 of them.
         */
        const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

        /** The longest name a device may give itself, in characters. */
        private const val NAME_LIMIT = 64

        /** How stale the stored time of the last connection may get. */
        private const val LAST_SEEN_STEP_S = 60 * 60L

        fun newCode(): String {
            val random = SecureRandom()
            return String(CharArray(Pairing.CODE_LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] })
        }

        /** A name is shown on the screen and written to the log, so it is kept to one short line. */
        fun cleanName(name: String): String =
            name.filterNot { it.isISOControl() }.take(NAME_LIMIT).trim().ifEmpty { "unnamed device" }

        /** One line of the file: fingerprint, time of pairing, last connection, name. */
        private fun format(device: Device) =
            "${device.fingerprint}\t${device.pairedAt}\t${device.lastSeen}\t${device.name}"

        private fun parse(line: String): Device? {
            val fields = line.split('\t', limit = 4)
            if (fields.size != 4 || !fields[0].matches(Regex("[0-9a-f]{64}"))) return null
            return Device(
                fingerprint = fields[0],
                name = fields[3],
                pairedAt = fields[1].toLongOrNull() ?: return null,
                lastSeen = fields[2].toLongOrNull() ?: return null,
            )
        }
    }
}
