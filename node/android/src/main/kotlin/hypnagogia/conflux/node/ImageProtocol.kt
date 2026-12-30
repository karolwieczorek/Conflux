package hypnagogia.conflux.node

import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What a remote asks for when it opens an image connection, with the defaults filled in. */
data class ImageRequest(val fps: Int, val bitrateKbps: Int)

/** The messages of docs/image-protocol.md, as node/src/video.rs writes them for Windows. */
object ImageProtocol {
    const val MAGIC = "CFXV"
    const val VERSION = 2

    private const val CONFIG = 1
    private const val PICTURE = 2
    private const val ERROR = 3
    private const val KEEP_ALIVE = 4
    private const val MONITORS = 5

    private const val CODEC_H264 = 1
    private const val FLAG_KEYFRAME = 1
    private const val FLAG_PRIMARY = 1

    private const val DEFAULT_FPS = 60
    private const val MAX_FPS = 120
    private const val DEFAULT_BITRATE_KBPS = 12_000

    /**
     * Reads what follows the version. The monitor asked for is skipped: a phone
     * has one screen, and that is the one every request gets.
     */
    fun readRequest(input: DataInputStream): ImageRequest {
        val bytes = ByteArray(6).also { input.readFully(it) }
        val fps = bytes[1].toInt() and 0xFF
        val bitrate = little(bytes).getInt(2).toLong() and 0xFFFFFFFFL
        return ImageRequest(
            fps = if (fps == 0) DEFAULT_FPS else fps.coerceAtMost(MAX_FPS),
            bitrateKbps = if (bitrate == 0L) DEFAULT_BITRATE_KBPS else bitrate.coerceIn(500, 100_000).toInt(),
        )
    }

    /** The list of monitors, which holds the screen of the phone and nothing else. */
    fun monitors(width: Int, height: Int): ByteArray =
        message(MONITORS, 7) { put(1).put(0).putShort(width.toShort()).putShort(height.toShort()).put(FLAG_PRIMARY.toByte()) }

    /** The parameter sets of a stream. */
    fun config(sets: ByteArray): ByteArray =
        message(CONFIG, 5 + sets.size) { put(CODEC_H264.toByte()).putInt(sets.size).put(sets) }

    /** One picture: what [data] holds between its position and its limit. */
    fun picture(keyframe: Boolean, timestampMs: Int, data: ByteBuffer): ByteArray {
        val length = data.remaining()
        return message(PICTURE, 9 + length) {
            put((if (keyframe) FLAG_KEYFRAME else 0).toByte()).putInt(timestampMs).putInt(length).put(data)
        }
    }

    fun error(text: String): ByteArray {
        val bytes = text.toByteArray(Charsets.UTF_8)
        return message(ERROR, 2 + bytes.size) { putShort(bytes.size.toShort()).put(bytes) }
    }

    fun keepAlive(): ByteArray = byteArrayOf(KEEP_ALIVE.toByte())

    private fun message(type: Int, payload: Int, fill: ByteBuffer.() -> Unit): ByteArray {
        val bytes = ByteArray(1 + payload)
        little(bytes).put(type.toByte()).fill()
        return bytes
    }

    private fun little(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
}
