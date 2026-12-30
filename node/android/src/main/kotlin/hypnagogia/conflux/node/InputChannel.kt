package hypnagogia.conflux.node

import java.io.DataInputStream
import java.io.IOException

/** What the mouse and the keyboard of a remote act on. Called from the threads of the connections. */
interface InputTarget {
    fun move(dx: Int, dy: Int)

    fun button(button: Int, pressed: Boolean)

    /** 120 for one step of the wheel, positive away from the user and to the right. */
    fun scroll(vertical: Int, horizontal: Int)

    /** [code] is the Linux code of a physical key. A press of a key that is down is its auto-repeat. */
    fun key(code: Int, pressed: Boolean)

    /** The remote controls the phone no longer, for now or for good. What it held was released before. */
    fun rest()
}

/**
 * Serves the input connections of docs/input-protocol.md. [target] is null while
 * the user has the input not turned on. The connection stays open then too: the
 * pings on it are how a remote knows that the node is there.
 */
class InputChannel(private val target: () -> InputTarget?) {

    /** What one remote holds down, so that it can be released when the remote is gone. */
    private inner class Held {
        private val buttons = LinkedHashSet<Int>()
        private val keys = LinkedHashSet<Int>()

        fun button(button: Int, pressed: Boolean) {
            if (if (pressed) buttons.add(button) else buttons.remove(button)) target()?.button(button, pressed)
        }

        fun key(code: Int, pressed: Boolean) {
            if (pressed) keys.add(code) else if (!keys.remove(code)) return
            target()?.key(code, pressed)
        }

        fun release(): Int {
            val count = buttons.size + keys.size
            for (button in buttons.toList()) button(button, false)
            for (code in keys.toList()) key(code, false)
            target()?.rest()
            return count
        }
    }

    fun serve(connection: Connection) {
        val input = DataInputStream(connection.socket.inputStream)
        val out = connection.socket.outputStream
        connection.socket.soTimeout = SILENCE_LIMIT_MS
        val version = input.readUnsignedByte()
        if (version != VERSION) {
            NodeLog.log("INPUT", "refused ${connection.peer}: it speaks version $version, and this node $VERSION")
            return
        }
        NodeLog.log("INPUT", "connected from ${connection.peer} input_on=${target() != null}")
        val held = Held()
        val reason = try {
            while (true) {
                val type = input.readUnsignedByte()
                val payload = ByteArray(PAYLOAD_BYTES[type] ?: throw IOException("unknown message type $type"))
                input.readFully(payload)
                if (connection.link.cut) break
                when (type) {
                    MOVE -> target()?.move(short(payload, 0), short(payload, 2))
                    BUTTON -> held.button(payload[0].toInt(), payload[1].toInt() != 0)
                    SCROLL -> target()?.scroll(short(payload, 0), short(payload, 2))
                    RELEASE_ALL -> held.release()
                    PING -> out.send(byteArrayOf(PING.toByte()) + payload)
                    KEY -> held.key(short(payload, 0) and 0xFFFF, payload[2].toInt() != 0)
                }
            }
            "the node ended the connection"
        } catch (e: IOException) {
            e.message ?: e.javaClass.simpleName
        }
        // Which keys and buttons those were is nobody's business.
        val released = held.release()
        NodeLog.log("INPUT", "disconnected from ${connection.peer}: $reason, released $released buttons and keys")
    }

    private fun short(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) or (bytes[at + 1].toInt() shl 8)).toShort().toInt()

    companion object {
        const val MAGIC = "CFXI"
        const val VERSION = 2

        const val LEFT = 1
        const val RIGHT = 2
        const val BACK = 4

        /** The remote pings twice a second, so this much silence means it is gone. */
        private const val SILENCE_LIMIT_MS = 2_000

        private const val MOVE = 1
        private const val BUTTON = 2
        private const val SCROLL = 3
        private const val RELEASE_ALL = 4
        private const val PING = 5
        private const val KEY = 6

        /** The bytes that follow the type of each message. */
        private val PAYLOAD_BYTES = mapOf(MOVE to 4, BUTTON to 2, SCROLL to 4, RELEASE_ALL to 0, PING to 2, KEY to 3)
    }
}
