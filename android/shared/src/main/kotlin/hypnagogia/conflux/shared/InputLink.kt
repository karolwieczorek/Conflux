package hypnagogia.conflux.shared

import android.os.SystemClock
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Sends mouse and keyboard input to the receiver of one PC over its own TCP
 * connection, so that logging cannot delay it.
 *
 * The connection is kept open from creation until [close], also while the PC
 * is not the one being controlled. The pings then show that it is still there.
 *
 * Input produced while there is no connection is dropped. Replaying it after a
 * reconnect would move the cursor on the PC on its own.
 */
class InputLink(private val label: String, private val endpoint: RemoteLog.Endpoint) {

    enum class State { CONNECTING, CONNECTED }

    @Volatile
    var state = State.CONNECTING
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** Round trip of the last ping in milliseconds, negative before the first reply. */
    @Volatile
    var roundTripMs = -1f
        private set

    /** What the receiver said about itself. Null before it answered, and when it does not answer. */
    @Volatile
    var receiver: ReceiverInfo? = null
        private set

    /** True once the receiver of this connection answered or failed to. */
    @Volatile
    var receiverAsked = false
        private set

    @Volatile
    private var closed = false

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private val queue = InputQueue()
    private var accepting = false

    @Volatile
    private var pingId = 0

    @Volatile
    private var pingSentAtNanos = 0L

    init {
        // The label first, as in VideoLink.
        thread(name = "$label input-link", isDaemon = true) { run() }
    }

    /** Ends the connection for good. The receiver releases what was held through it. */
    fun close() {
        closed = true
        lock.withLock { wake.signal() }
    }

    fun move(dx: Int, dy: Int) = enqueue { it.move(dx, dy) }

    fun button(button: Int, pressed: Boolean) = enqueue { it.button(button, pressed) }

    fun scroll(vertical: Int, horizontal: Int) = enqueue { it.scroll(vertical, horizontal) }

    /** A press of a key that is already down is its auto-repeat and is sent as well. */
    fun key(scanCode: Int, pressed: Boolean) = enqueue { it.key(scanCode, pressed) }

    /** Nothing is held for this PC any more: capture ended, a device went away or another PC took over. */
    fun releaseAll() = enqueue { it.releaseAll() }

    private inline fun enqueue(add: (InputQueue) -> Unit) {
        lock.withLock {
            if (!accepting) return
            add(queue)
            wake.signal()
        }
    }

    private fun run() {
        while (!closed) {
            state = State.CONNECTING
            var socket: Socket? = null
            var connected = false
            try {
                socket = SecureLink.open(endpoint, CONNECT_TIMEOUT_MS)
                socket.soTimeout = REPLY_TIMEOUT_MS
                socket.getOutputStream().write(InputProtocol.handshake())
                connected = true
                serve(socket)
            } catch (e: IOException) {
                // The reply reader may already have recorded the real cause.
                // That the device is not paired is always worth saying.
                if (lastError == null || e is NotPairedException) lastError = e.message ?: e.javaClass.simpleName
            } finally {
                lock.withLock {
                    accepting = false
                    queue.clear()
                }
                try {
                    socket?.close()
                } catch (_: IOException) {
                }
                roundTripMs = -1f
                receiver = null
                receiverAsked = false
                if (connected) RemoteLog.log("INPUT", "disconnected $label reason=\"${lastError ?: "requested"}\"")
            }

            state = State.CONNECTING
            lock.withLock { if (!closed) wake.await(RECONNECT_DELAY_MS, TimeUnit.MILLISECONDS) }
        }
    }

    private fun serve(socket: Socket) {
        val out = socket.getOutputStream()
        lock.withLock {
            queue.clear()
            accepting = true
        }
        lastError = null
        state = State.CONNECTED
        RemoteLog.log("INPUT", "connected $label to=$endpoint")
        thread(name = "$label input-replies", isDaemon = true) { readReplies(socket) }
        thread(name = "$label input-info", isDaemon = true) { askReceiver(socket) }

        var nextPingAt = SystemClock.elapsedRealtime()
        while (!closed && !socket.isClosed) {
            val bytes = lock.withLock {
                val wait = nextPingAt - SystemClock.elapsedRealtime()
                if (queue.isEmpty && wait > 0) wake.await(wait, TimeUnit.MILLISECONDS)
                val now = SystemClock.elapsedRealtime()
                if (now >= nextPingAt) {
                    pingId = (pingId + 1) and 0xFFFF
                    pingSentAtNanos = System.nanoTime()
                    queue.ping(pingId)
                    nextPingAt = now + PING_INTERVAL_MS
                }
                queue.drain()
            }
            if (bytes.isNotEmpty()) out.write(bytes)
        }
    }

    /**
     * Asks the receiver for its version over a connection of its own, so that
     * a receiver that does not know the question keeps the input connection.
     * [socket] is the input connection the answer belongs to.
     */
    private fun askReceiver(socket: Socket) {
        val info = ReceiverInfo.ask(endpoint)
        // The answer is of no use once the input connection it was for is gone.
        if (socket.isClosed) return
        receiver = info
        receiverAsked = true
        RemoteLog.log(
            "INPUT",
            "receiver $label version=${info?.version ?: "unknown"} input_protocol=${info?.inputProtocol} " +
                "image_protocol=${info?.imageProtocol}",
        )
    }

    /**
     * Reads ping replies. A missing reply is the only way to notice a receiver
     * that went away without closing the connection.
     */
    private fun readReplies(socket: Socket) {
        val reply = ByteArray(InputProtocol.REPLY_SIZE)
        val roundTrips = ArrayList<Float>(ROUND_TRIPS_PER_REPORT)
        try {
            val input = socket.getInputStream()
            while (true) {
                readFully(input, reply)
                val id = InputProtocol.replyId(reply) ?: throw IOException("unexpected reply from the PC")
                if (id != pingId) continue
                val millis = (System.nanoTime() - pingSentAtNanos) / 1_000_000f
                roundTripMs = millis
                roundTrips += millis
                if (roundTrips.size == ROUND_TRIPS_PER_REPORT) {
                    roundTrips.sort()
                    RemoteLog.log(
                        "INPUT",
                        String.format(
                            Locale.ROOT,
                            "round_trip_ms %s n=%d min=%.1f median=%.1f max=%.1f",
                            label, roundTrips.size, roundTrips.first(), roundTrips[roundTrips.size / 2],
                            roundTrips.last(),
                        ),
                    )
                    roundTrips.clear()
                }
            }
        } catch (e: IOException) {
            if (!socket.isClosed) {
                lastError = when (e) {
                    is SocketTimeoutException -> "no reply from the PC for ${REPLY_TIMEOUT_MS / 1000} s"
                    else -> e.message ?: e.javaClass.simpleName
                }
            }
        } finally {
            // Closing the socket ends the sending loop as well.
            try {
                socket.close()
            } catch (_: IOException) {
            }
            lock.withLock { wake.signal() }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var filled = 0
        while (filled < buffer.size) {
            val count = input.read(buffer, filled, buffer.size - filled)
            if (count < 0) throw EOFException("the PC closed the connection")
            filled += count
        }
    }

    private companion object {
        const val PING_INTERVAL_MS = 500L
        const val REPLY_TIMEOUT_MS = 2_000
        const val CONNECT_TIMEOUT_MS = 3_000
        const val RECONNECT_DELAY_MS = 1_000L
        const val ROUND_TRIPS_PER_REPORT = 10
    }
}
