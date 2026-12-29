package hypnagogia.conflux.shared

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** Wire format of the image channel, described in docs/image-protocol.md. */
object VideoProtocol {
    const val VERSION = 2

    const val CONFIG = 1
    const val FRAME = 2
    const val ERROR = 3
    const val KEEP_ALIVE = 4
    const val MONITORS = 5

    const val CODEC_H264 = 1
    const val FLAG_KEYFRAME = 1

    /**
     * What the phone sends first: the magic number, the version and what it
     * asks for. Zero for the frame rate or the bit rate means the PC's default.
     */
    fun request(monitor: Int, fps: Int, bitrateKbps: Int): ByteArray = byteArrayOf(
        'C'.code.toByte(), 'F'.code.toByte(), 'X'.code.toByte(), 'V'.code.toByte(), VERSION.toByte(),
        monitor.toByte(), fps.toByte(),
        bitrateKbps.toByte(), (bitrateKbps shr 8).toByte(), (bitrateKbps shr 16).toByte(), (bitrateKbps shr 24).toByte(),
    )
}

/**
 * Receives the image of one PC and shows it on a surface.
 *
 * The connection exists only while the image is shown, so the PC captures and
 * encodes nothing otherwise. Every PC has a link of its own, and the links of
 * several PCs stream at the same time.
 */
class VideoLink(private val label: String, private val endpoint: RemoteLog.Endpoint) {

    enum class State { OFF, CONNECTING, STREAMING }

    /** A monitor of the PC, as the PC describes it. */
    class Monitor(val width: Int, val height: Int, val primary: Boolean)

    private class Target(val surface: Surface, val monitor: Int)

    @Volatile
    var state = State.OFF
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** Size of the picture in pixels, zero until the decoder reports it. */
    @Volatile
    var width = 0
        private set

    @Volatile
    var height = 0
        private set

    /**
     * Size of what the decoder writes to the surface, which is the picture
     * and the rows and columns the codec pads it with. Zero until the decoder
     * reports it.
     */
    @Volatile
    var codedWidth = 0
        private set

    @Volatile
    var codedHeight = 0
        private set

    /** The monitors of the PC, empty until the PC has listed them. */
    @Volatile
    var monitors: List<Monitor> = emptyList()
        private set

    /** Index of the monitor being shown. The PC falls back to the first when the one asked for is gone. */
    @Volatile
    var shownMonitor = 0
        private set

    val pictures = AtomicLong()
    val bytes = AtomicLong()

    /** Called on the main thread when the size of the picture is known or changes. */
    @Volatile
    var onSizeChanged: (() -> Unit)? = null

    /**
     * The highest frame rate and bit rate asked of the PC, zero for its
     * defaults. A stream that is running keeps what it was started with
     * until [restart].
     */
    @Volatile
    var maxFps = 0

    @Volatile
    var maxBitrateKbps = 0

    private val mainThread = Handler(Looper.getMainLooper())
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()

    @Volatile
    private var closed = false

    @Volatile
    private var target: Target? = null

    @Volatile
    private var socket: Socket? = null

    init {
        // The label comes first, because the system keeps the first fifteen
        // characters of the name of a thread, and that is where an app reads
        // which of its threads used the processor.
        thread(name = "$label video-link", isDaemon = true) { run() }
    }

    /** Shows monitor number [monitor] of the PC on [surface]. */
    fun show(surface: Surface, monitor: Int) {
        if (closed) return
        val current = target
        if (current != null && current.surface === surface && current.monitor == monitor) return
        lastError = null
        target = Target(surface, monitor)
        interrupt()
    }

    fun hide() {
        if (target == null) return
        target = null
        interrupt()
    }

    /** Starts the stream again, so that a changed frame rate or bit rate is asked for. */
    fun restart() {
        if (target == null) return
        interrupt()
    }

    /** Ends the stream for good. */
    fun close() {
        closed = true
        target = null
        interrupt()
    }

    /** Ends a connection that is being read and wakes the thread if it waits. */
    private fun interrupt() {
        // Called from the main thread, which must not close the connection itself.
        SecureLink.closeFromAnyThread(socket)
        lock.withLock { wake.signal() }
    }

    private fun run() {
        while (!closed) {
            val wanted = target
            if (wanted == null) {
                state = State.OFF
                lock.withLock { if (target == null) wake.await(1, TimeUnit.SECONDS) }
                continue
            }

            state = State.CONNECTING
            var streamed = false
            try {
                streamed = stream(wanted)
            } catch (e: Exception) {
                // IOException from the network, or an IllegalStateException
                // from a decoder whose surface has gone away.
                if (target === wanted) {
                    lastError = when (e) {
                        is SocketTimeoutException -> "no data from the PC for ${SILENCE_LIMIT_MS / 1000} s"
                        else -> e.message ?: e.javaClass.simpleName
                    }
                }
            } finally {
                socket = null
                width = 0
                height = 0
                codedWidth = 0
                codedHeight = 0
            }
            if (streamed) RemoteLog.log("VIDEO", "ended $label reason=\"${lastError ?: "requested"}\"")

            if (target != null) {
                state = State.CONNECTING
                lock.withLock { wake.await(RECONNECT_DELAY_MS, TimeUnit.MILLISECONDS) }
            }
        }
        state = State.OFF
    }

    /** Returns whether pictures were being shown before the stream ended. */
    private fun stream(wanted: Target): Boolean {
        var decoder: Decoder? = null
        val connection = SecureLink.open(endpoint, CONNECT_TIMEOUT_MS)
        try {
            connection.soTimeout = SILENCE_LIMIT_MS
            socket = connection
            connection.getOutputStream()
                .write(
                    VideoProtocol.request(
                        monitor = wanted.monitor,
                        fps = maxFps.coerceIn(0, 255),
                        bitrateKbps = maxBitrateKbps.coerceAtLeast(0),
                    ),
                )

            val input = DataInputStream(BufferedInputStream(connection.getInputStream(), 256 * 1024))
            var picture = ByteArray(256 * 1024)
            var reportAt = SystemClock.elapsedRealtime() + REPORT_INTERVAL_MS
            var reportPictures = pictures.get()
            var reportBytes = bytes.get()

            while (target === wanted) {
                when (val type = input.readUnsignedByte()) {
                    VideoProtocol.CONFIG -> {
                        val codec = input.readUnsignedByte()
                        val parameters = ByteArray(readLength(input))
                        input.readFully(parameters)
                        if (codec != VideoProtocol.CODEC_H264) throw IOException("the PC sent an unknown codec $codec")
                        decoder?.release()
                        decoder = Decoder(wanted.surface, parameters)
                        lastError = null
                        state = State.STREAMING
                        RemoteLog.log(
                            "VIDEO",
                            "started $label from=$endpoint monitor=${shownMonitor + 1}/${monitors.size} " +
                                "decoder=\"${decoder.name}\"",
                        )
                    }
                    VideoProtocol.FRAME -> {
                        val flags = input.readUnsignedByte()
                        val timestampMs = Integer.reverseBytes(input.readInt()).toLong() and 0xFFFFFFFFL
                        val length = readLength(input)
                        if (picture.size < length) picture = ByteArray(length)
                        input.readFully(picture, 0, length)
                        decoder?.decode(picture, length, timestampMs * 1000, flags and VideoProtocol.FLAG_KEYFRAME != 0)
                        pictures.incrementAndGet()
                        bytes.addAndGet(length.toLong())
                    }
                    VideoProtocol.ERROR -> {
                        val message = ByteArray(java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xFFFF)
                        input.readFully(message)
                        throw IOException(String(message, Charsets.UTF_8))
                    }
                    VideoProtocol.KEEP_ALIVE -> {}
                    VideoProtocol.MONITORS -> {
                        val count = input.readUnsignedByte()
                        shownMonitor = input.readUnsignedByte()
                        monitors = List(count) {
                            val monitorWidth = java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xFFFF
                            val monitorHeight = java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xFFFF
                            Monitor(monitorWidth, monitorHeight, primary = input.readUnsignedByte() and 1 != 0)
                        }
                    }
                    else -> throw IOException("the PC sent an unknown message $type")
                }

                val now = SystemClock.elapsedRealtime()
                if (now >= reportAt) {
                    val seconds = (now - reportAt + REPORT_INTERVAL_MS) / 1000f
                    val shown = pictures.get() - reportPictures
                    val received = bytes.get() - reportBytes
                    RemoteLog.log(
                        "VIDEO",
                        "$label size=${width}x$height fps=${"%.1f".format(shown / seconds)} " +
                            "kbps=${"%.0f".format(received * 8 / 1000f / seconds)} " +
                            "dropped_by_decoder=${decoder?.dropped ?: 0}",
                    )
                    reportAt = now + REPORT_INTERVAL_MS
                    reportPictures = pictures.get()
                    reportBytes = bytes.get()
                }
            }
            return decoder != null
        } finally {
            decoder?.release()
            try {
                connection.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun readLength(input: DataInputStream): Int {
        val length = Integer.reverseBytes(input.readInt())
        if (length < 0 || length > MAX_PICTURE_BYTES) throw IOException("the stream from the PC is out of step")
        return length
    }

    /**
     * A hardware H.264 decoder that renders to a surface. Pictures go in on the
     * network thread, and a thread of its own shows them as soon as they are
     * decoded, so that a still screen does not hold the last picture back.
     */
    private inner class Decoder(surface: Surface, parameters: ByteArray) {
        private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val name: String = codec.name

        /** Pictures skipped because the decoder did not take input in time. */
        var dropped = 0L
            private set

        @Volatile
        private var released = false
        private var waitingForKeyframe = false
        private val output: Thread

        init {
            // The size is a placeholder. The decoder takes the real one from the stream.
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080)
            if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            // Real-time priority, as opposed to best effort.
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            codec.configure(format, surface, null, 0)
            codec.start()
            // The parameter sets go in first, marked as configuration.
            queue(parameters, parameters.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, timeoutUs = 1_000_000)
            output = thread(name = "$label video-out", isDaemon = true) { showPictures() }
        }

        fun decode(data: ByteArray, length: Int, timestampUs: Long, keyframe: Boolean) {
            // After a skipped picture the following ones refer to it, so
            // nothing can be decoded cleanly until a keyframe.
            if (waitingForKeyframe && !keyframe) {
                dropped++
                return
            }
            val flags = if (keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            if (queue(data, length, timestampUs, flags, timeoutUs = 50_000)) {
                waitingForKeyframe = false
            } else {
                waitingForKeyframe = true
                dropped++
            }
        }

        private fun queue(data: ByteArray, length: Int, timestampUs: Long, flags: Int, timeoutUs: Long): Boolean {
            val index = codec.dequeueInputBuffer(timeoutUs)
            if (index < 0) return false
            val buffer = codec.getInputBuffer(index) ?: return false
            if (buffer.capacity() < length) {
                codec.queueInputBuffer(index, 0, 0, timestampUs, 0)
                return false
            }
            buffer.clear()
            buffer.put(data, 0, length)
            codec.queueInputBuffer(index, 0, length, timestampUs, flags)
            return true
        }

        private fun showPictures() {
            val info = MediaCodec.BufferInfo()
            try {
                while (!released) {
                    val index = codec.dequeueOutputBuffer(info, 50_000)
                    when {
                        // Rendering at once shows the picture on the next refresh of the screen.
                        index >= 0 -> codec.releaseOutputBuffer(index, true)
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportSize(codec.outputFormat)
                    }
                }
            } catch (_: IllegalStateException) {
                // The decoder was released or its surface went away. The
                // network thread notices on the next picture.
            }
        }

        private fun reportSize(format: MediaFormat) {
            // The decoder may pad the picture, and the crop tells its real size.
            val cropped = format.containsKey("crop-right") && format.containsKey("crop-bottom")
            val pictureWidth = if (cropped) {
                format.getInteger("crop-right") - format.getInteger("crop-left") + 1
            } else {
                format.getInteger(MediaFormat.KEY_WIDTH)
            }
            val pictureHeight = if (cropped) {
                format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
            } else {
                format.getInteger(MediaFormat.KEY_HEIGHT)
            }
            codedWidth = format.getInteger(MediaFormat.KEY_WIDTH)
            codedHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
            width = pictureWidth
            height = pictureHeight
            mainThread.post { onSizeChanged?.invoke() }
        }

        fun release() {
            released = true
            try {
                output.join(500)
            } catch (_: InterruptedException) {
            }
            try {
                codec.stop()
            } catch (_: IllegalStateException) {
            }
            codec.release()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 3_000

        /** The PC sends a keep-alive twice a second when the screen is still. */
        const val SILENCE_LIMIT_MS = 3_000
        const val RECONNECT_DELAY_MS = 1_000L
        const val REPORT_INTERVAL_MS = 5_000L

        /** A picture larger than this means the stream is out of step. */
        const val MAX_PICTURE_BYTES = 8 * 1024 * 1024
    }
}
