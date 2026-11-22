package hypnagogia.conflux.mouseprobe

import java.io.ByteArrayOutputStream

/** Wire format of the input channel, described in docs/input-protocol.md. */
object InputProtocol {
    const val VERSION = 2

    const val BUTTON_LEFT = 1
    const val BUTTON_RIGHT = 2
    const val BUTTON_MIDDLE = 3
    const val BUTTON_BACK = 4
    const val BUTTON_FORWARD = 5

    /** One wheel step, the same amount Windows uses. */
    const val WHEEL_STEP = 120

    const val MOVE = 1
    const val BUTTON = 2
    const val SCROLL = 3
    const val RELEASE_ALL = 4
    const val PING = 5
    const val KEY = 6

    /** A ping reply is the ping sent back: type and a two-byte id. */
    const val REPLY_SIZE = 3

    /** What the phone sends first: the magic number and the version. */
    fun handshake(): ByteArray =
        byteArrayOf('C'.code.toByte(), 'F'.code.toByte(), 'X'.code.toByte(), 'I'.code.toByte(), VERSION.toByte())

    /** The id of a ping reply, or null when the bytes are something else. */
    fun replyId(reply: ByteArray): Int? {
        if (reply.size != REPLY_SIZE || reply[0].toInt() != PING) return null
        return (reply[1].toInt() and 0xFF) or ((reply[2].toInt() and 0xFF) shl 8)
    }
}

/**
 * Input waiting to be sent. Movement that has not been sent yet is merged into
 * one message, while the order of movement and all other messages is kept.
 *
 * Not thread-safe; the owner guards it.
 */
class InputQueue {
    private val bytes = ByteArrayOutputStream()
    private var dx = 0
    private var dy = 0

    val isEmpty: Boolean
        get() = bytes.size() == 0 && dx == 0 && dy == 0

    fun move(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        if (this.dx + dx !in SHORT_RANGE || this.dy + dy !in SHORT_RANGE) flushMove()
        this.dx = (this.dx + dx).coerceIn(SHORT_RANGE)
        this.dy = (this.dy + dy).coerceIn(SHORT_RANGE)
    }

    fun button(button: Int, pressed: Boolean) {
        flushMove()
        bytes.write(InputProtocol.BUTTON)
        bytes.write(button)
        bytes.write(if (pressed) 1 else 0)
    }

    fun scroll(vertical: Int, horizontal: Int) {
        if (vertical == 0 && horizontal == 0) return
        flushMove()
        bytes.write(InputProtocol.SCROLL)
        writeShort(vertical.coerceIn(SHORT_RANGE))
        writeShort(horizontal.coerceIn(SHORT_RANGE))
    }

    /** [scanCode] is the Linux key code of the physical key, which Android calls its scan code. */
    fun key(scanCode: Int, pressed: Boolean) {
        flushMove()
        bytes.write(InputProtocol.KEY)
        writeShort(scanCode)
        bytes.write(if (pressed) 1 else 0)
    }

    fun releaseAll() {
        flushMove()
        bytes.write(InputProtocol.RELEASE_ALL)
    }

    fun ping(id: Int) {
        flushMove()
        bytes.write(InputProtocol.PING)
        writeShort(id)
    }

    /** Returns everything queued, encoded and in order, and empties the queue. */
    fun drain(): ByteArray {
        flushMove()
        val result = bytes.toByteArray()
        bytes.reset()
        return result
    }

    fun clear() {
        bytes.reset()
        dx = 0
        dy = 0
    }

    private fun flushMove() {
        if (dx == 0 && dy == 0) return
        bytes.write(InputProtocol.MOVE)
        writeShort(dx)
        writeShort(dy)
        dx = 0
        dy = 0
    }

    /** Little-endian, like every number of the protocol. */
    private fun writeShort(value: Int) {
        bytes.write(value and 0xFF)
        bytes.write((value shr 8) and 0xFF)
    }

    private companion object {
        val SHORT_RANGE = Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt()
    }
}
