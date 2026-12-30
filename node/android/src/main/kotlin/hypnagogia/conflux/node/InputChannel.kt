package hypnagogia.conflux.node

import java.io.DataInputStream
import java.io.IOException

/**
 * The input connection of docs/input-protocol.md. It answers the pings of the
 * remote, by which the remote knows that the node is there, and does nothing
 * with the mouse and the keyboard yet.
 */
object InputChannel {
    const val MAGIC = "CFXI"
    const val VERSION = 2

    /** The remote pings twice a second, so this much silence means it is gone. */
    private const val SILENCE_LIMIT_MS = 2_000

    private const val PING = 5

    /** The bytes that follow the type of each message: move, button, scroll, release all, ping, key. */
    private val PAYLOAD_BYTES = mapOf(1 to 4, 2 to 2, 3 to 4, 4 to 0, PING to 2, 6 to 3)

    fun serve(connection: Connection) {
        val input = DataInputStream(connection.socket.inputStream)
        val out = connection.socket.outputStream
        connection.socket.soTimeout = SILENCE_LIMIT_MS
        val version = input.readUnsignedByte()
        if (version != VERSION) {
            NodeLog.log("INPUT", "refused ${connection.peer}: it speaks version $version, and this node $VERSION")
            return
        }
        NodeLog.log("INPUT", "connected from ${connection.peer}")
        val reason = try {
            while (true) {
                val type = input.readUnsignedByte()
                val payload = ByteArray(PAYLOAD_BYTES[type] ?: throw IOException("unknown message type $type"))
                input.readFully(payload)
                if (connection.link.cut) break
                if (type == PING) out.send(byteArrayOf(PING.toByte()) + payload)
            }
            "the node ended the connection"
        } catch (e: IOException) {
            e.message ?: e.javaClass.simpleName
        }
        NodeLog.log("INPUT", "disconnected from ${connection.peer}: $reason")
    }
}
