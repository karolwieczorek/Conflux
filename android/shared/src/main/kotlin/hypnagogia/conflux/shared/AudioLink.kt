package hypnagogia.conflux.shared

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** Wire format of the sound channel, described in docs/audio-protocol.md. */
object AudioProtocol {
    const val VERSION = 1

    const val CONFIG = 1
    const val SAMPLES = 2
    const val ERROR = 3
    const val KEEP_ALIVE = 4

    const val FORMAT_PCM_S16LE = 1

    /** What the client sends first: the magic number and the version. */
    fun request(): ByteArray =
        byteArrayOf('C'.code.toByte(), 'F'.code.toByte(), 'X'.code.toByte(), 'A'.code.toByte(), VERSION.toByte())
}

/**
 * Receives the sound of one PC and plays it.
 *
 * The connection exists only while the sound is wanted, so the PC captures
 * nothing otherwise. The PC sends samples as they are played there, and none
 * while it is silent.
 *
 * Sound that is late is worth nothing, so nothing here waits: what the player
 * cannot take at once is dropped, which keeps the delay below [BUFFER_MS].
 */
class AudioLink(private val label: String, private val endpoint: RemoteLog.Endpoint) {

    enum class State { OFF, CONNECTING, PLAYING, UNSUPPORTED }

    @Volatile
    var state = State.OFF
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** Samples per second of the sound being played, zero while there is none. */
    @Volatile
    var sampleRate = 0
        private set

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()

    @Volatile
    private var closed = false

    @Volatile
    private var wanted = false

    @Volatile
    private var socket: Socket? = null

    init {
        thread(name = "audio-link $label", isDaemon = true) { run() }
    }

    /** Turns the sound of this PC on or off. */
    fun play(on: Boolean) {
        if (closed || wanted == on) return
        wanted = on
        lastError = null
        interrupt()
    }

    /** Ends the sound for good. */
    fun close() {
        closed = true
        wanted = false
        interrupt()
    }

    /** Ends a connection that is being read and wakes the thread if it waits. */
    private fun interrupt() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        lock.withLock { wake.signal() }
    }

    private fun run() {
        while (!closed) {
            if (!wanted) {
                state = State.OFF
                lock.withLock { if (!wanted && !closed) wake.await(1, TimeUnit.SECONDS) }
                continue
            }

            val wasUnsupported = state == State.UNSUPPORTED
            if (!wasUnsupported) state = State.CONNECTING
            var played = false
            var retryMs = RECONNECT_DELAY_MS
            try {
                // A receiver from before sound existed takes this connection
                // for one that sends logs and never answers it, so it is
                // asked first what it speaks.
                val receiver = ReceiverInfo.ask(endpoint)
                if (receiver == null) {
                    state = State.CONNECTING
                    lastError = "the receiver does not answer"
                } else if (receiver.audioProtocol == null) {
                    // Logged once, not at every try.
                    if (!wasUnsupported) RemoteLog.log("AUDIO", "unsupported $label receiver=${receiver.version}")
                    state = State.UNSUPPORTED
                    lastError = "receiver ${receiver.version} sends no sound, v0.1.2 does"
                    retryMs = UNSUPPORTED_RETRY_MS
                } else {
                    state = State.CONNECTING
                    played = stream()
                }
            } catch (e: Exception) {
                // IOException from the network, or an exception of a player
                // that the device could not create.
                if (wanted) {
                    lastError = when (e) {
                        is SocketTimeoutException -> "no data from the PC for ${SILENCE_LIMIT_MS / 1000} s"
                        else -> e.message ?: e.javaClass.simpleName
                    }
                }
            } finally {
                socket = null
                sampleRate = 0
            }
            if (played) RemoteLog.log("AUDIO", "ended $label reason=\"${lastError ?: "requested"}\"")

            if (wanted) {
                if (state != State.UNSUPPORTED) state = State.CONNECTING
                lock.withLock { if (wanted) wake.await(retryMs, TimeUnit.MILLISECONDS) }
            }
        }
        state = State.OFF
    }

    /** Returns whether sound was being played before the connection ended. */
    private fun stream(): Boolean {
        var player: Player? = null
        val connection = Socket()
        try {
            connection.tcpNoDelay = true
            connection.connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
            connection.soTimeout = SILENCE_LIMIT_MS
            socket = connection
            connection.getOutputStream().write(AudioProtocol.request())

            val input = DataInputStream(BufferedInputStream(connection.getInputStream(), 64 * 1024))
            var samples = ByteArray(16 * 1024)
            var reportAt = SystemClock.elapsedRealtime() + REPORT_INTERVAL_MS
            var receivedBytes = 0L

            while (wanted) {
                when (val type = input.readUnsignedByte()) {
                    AudioProtocol.CONFIG -> {
                        val rate = Integer.reverseBytes(input.readInt())
                        val channels = input.readUnsignedByte()
                        val format = input.readUnsignedByte()
                        if (format != AudioProtocol.FORMAT_PCM_S16LE || channels != 2 || rate !in 8_000..192_000) {
                            throw IOException("the PC sent a sound format this app does not play: $rate Hz, $channels channels, format $format")
                        }
                        player?.release()
                        player = Player(rate)
                        sampleRate = rate
                        lastError = null
                        state = State.PLAYING
                        RemoteLog.log(
                            "AUDIO",
                            "started $label from=$endpoint rate=$rate buffer_ms=${player.bufferMs}",
                        )
                    }
                    AudioProtocol.SAMPLES -> {
                        val length = Integer.reverseBytes(input.readInt())
                        if (length < 0 || length > MAX_PACKET_BYTES) throw IOException("the sound from the PC is out of step")
                        if (samples.size < length) samples = ByteArray(length)
                        input.readFully(samples, 0, length)
                        receivedBytes += length
                        player?.play(samples, length)
                    }
                    AudioProtocol.ERROR -> {
                        val message = ByteArray(java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xFFFF)
                        input.readFully(message)
                        throw IOException(String(message, Charsets.UTF_8))
                    }
                    AudioProtocol.KEEP_ALIVE -> {}
                    else -> throw IOException("the PC sent an unknown sound message $type")
                }

                val now = SystemClock.elapsedRealtime()
                val current = player
                if (now >= reportAt && current != null) {
                    val seconds = (now - reportAt + REPORT_INTERVAL_MS) / 1000f
                    RemoteLog.log(
                        "AUDIO",
                        "$label kbps=${"%.0f".format(receivedBytes * 8 / 1000f / seconds)} " +
                            "received_ms=${current.milliseconds(receivedBytes)} " +
                            "dropped_ms=${current.takeDroppedMs()} waiting_ms=${current.waitingMs()} " +
                            "starts=${current.takeStarts()} underruns=${current.underruns()}",
                    )
                    reportAt = now + REPORT_INTERVAL_MS
                    receivedBytes = 0
                }
            }
            return player != null
        } finally {
            player?.release()
            try {
                connection.close()
            } catch (_: IOException) {
            }
        }
    }

    /** Plays two channels of 16-bit samples at [rate] samples per second. */
    private class Player(private val rate: Int) {
        private val track: AudioTrack
        private val silence: ByteArray

        /** Size of the player's buffer, the most the sound can lag behind. */
        val bufferMs: Int

        private var writtenFrames = 0L
        private var droppedBytes = 0L
        private var starts = 0

        init {
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val smallest = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufferBytes = maxOf(smallest, bytes(BUFFER_MS))
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            bufferMs = milliseconds(track.bufferSizeInFrames.toLong() * BYTES_PER_FRAME).toInt()
            silence = ByteArray(bytes(CUSHION_MS))
            track.play()
        }

        fun play(samples: ByteArray, length: Int) {
            // The PC sends nothing while it is silent, and the player then
            // runs empty. Sound that starts on an empty player would break
            // up at the first packet that is a little late, so a short
            // silence goes in front of it as a cushion.
            if (waitingFrames() == 0L) {
                starts++
                write(silence, silence.size)
            }
            val written = write(samples, length)
            if (written < length) droppedBytes += length - written
        }

        /** Writes what the player takes at once and returns how much that was. */
        private fun write(data: ByteArray, length: Int): Int {
            val written = track.write(data, 0, length, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) throw IOException("the sound player refused the samples: error $written")
            writtenFrames += written / BYTES_PER_FRAME
            return written
        }

        /** Frames written and not played yet. The position of the player is a 32-bit counter that wraps. */
        private fun waitingFrames(): Long {
            val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            return ((writtenFrames and 0xFFFFFFFFL) - played) and 0xFFFFFFFFL
        }

        fun waitingMs(): Long = waitingFrames() * 1000 / rate

        fun underruns(): Int = track.underrunCount

        fun takeDroppedMs(): Long = milliseconds(droppedBytes).also { droppedBytes = 0 }

        fun takeStarts(): Int = starts.also { starts = 0 }

        fun milliseconds(byteCount: Long): Long = byteCount / BYTES_PER_FRAME * 1000 / rate

        private fun bytes(milliseconds: Int): Int = rate * milliseconds / 1000 * BYTES_PER_FRAME

        fun release() {
            try {
                track.pause()
                track.flush()
            } catch (_: IllegalStateException) {
            }
            track.release()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 3_000

        /** The PC sends a keep-alive twice a second while it is silent. */
        const val SILENCE_LIMIT_MS = 3_000
        const val RECONNECT_DELAY_MS = 1_000L

        /** How long to wait before asking a receiver without sound again, in case it was updated. */
        const val UNSUPPORTED_RETRY_MS = 15_000L
        const val REPORT_INTERVAL_MS = 5_000L

        /** A packet larger than this means the stream is out of step. */
        const val MAX_PACKET_BYTES = 1024 * 1024

        /** Two channels of two bytes. */
        const val BYTES_PER_FRAME = 4

        /** The most the sound may lag behind before samples are dropped. */
        const val BUFFER_MS = 120

        /** The silence put in front of sound that starts on an empty player. */
        const val CUSHION_MS = 40
    }
}
