package hypnagogia.conflux.mouseprobe

import android.os.SystemClock
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Sends mouse and keyboard input to the receiver over its own TCP connection,
 * so that logging cannot delay it.
 *
 * Input produced while there is no connection is dropped. Replaying it after a
 * reconnect would move the cursor on the PC on its own.
 */
object InputLink {
    private const val PING_INTERVAL_MS = 500L
    private const val REPLY_TIMEOUT_MS = 2_000
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val RECONNECT_DELAY_MS = 1_000L
    private const val ROUND_TRIPS_PER_REPORT = 10

    enum class State { OFF, CONNECTING, CONNECTED }

    @Volatile
    var state = State.OFF
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** Round trip of the last ping in milliseconds, negative before the first reply. */
    @Volatile
    var roundTripMs = -1f
        private set

    @Volatile
    private var endpoint: RemoteLog.Endpoint? = null

    private val lock = ReentrantLock()
    private val wake = lock.newCondition()
    private val queue = InputQueue()
    private var accepting = false

    @Volatile
    private var pingId = 0

    @Volatile
    private var pingSentAtNanos = 0L

    fun start() {
        thread(name = "input-link", isDaemon = true) { run() }
    }

    fun connect(target: RemoteLog.Endpoint) {
        lastError = null
        endpoint = target
        lock.withLock { wake.signal() }
    }

    fun disconnect() {
        endpoint = null
        lock.withLock { wake.signal() }
    }

    fun move(dx: Int, dy: Int) = enqueue { it.move(dx, dy) }

    fun button(button: Int, pressed: Boolean) = enqueue { it.button(button, pressed) }

    fun scroll(vertical: Int, horizontal: Int) = enqueue { it.scroll(vertical, horizontal) }

    /** A press of a key that is already down is its auto-repeat and is sent as well. */
    fun key(scanCode: Int, pressed: Boolean) = enqueue { it.key(scanCode, pressed) }

    /** Capture ended or a device went away, so no button or key is held any more. */
    fun releaseAll() = enqueue { it.releaseAll() }

    private inline fun enqueue(add: (InputQueue) -> Unit) {
        lock.withLock {
            if (!accepting) return
            add(queue)
            wake.signal()
        }
    }

    private fun run() {
        while (true) {
            val target = endpoint
            if (target == null) {
                state = State.OFF
                lock.withLock { if (endpoint == null) wake.await(1, TimeUnit.SECONDS) }
                continue
            }

            state = State.CONNECTING
            val socket = Socket()
            var connected = false
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(target.host, target.port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = REPLY_TIMEOUT_MS
                socket.getOutputStream().write(InputProtocol.handshake())
                connected = true
                serve(socket, target)
            } catch (e: IOException) {
                // The reply reader may already have recorded the real cause.
                if (lastError == null) lastError = e.message ?: e.javaClass.simpleName
            } finally {
                lock.withLock {
                    accepting = false
                    queue.clear()
                }
                try {
                    socket.close()
                } catch (_: IOException) {
                }
                roundTripMs = -1f
                if (connected) RemoteLog.log("INPUT", "disconnected reason=\"${lastError ?: "requested"}\"")
            }

            if (endpoint != null) {
                state = State.CONNECTING
                Thread.sleep(RECONNECT_DELAY_MS)
            }
        }
    }

    private fun serve(socket: Socket, target: RemoteLog.Endpoint) {
        val out = socket.getOutputStream()
        lock.withLock {
            queue.clear()
            accepting = true
        }
        lastError = null
        state = State.CONNECTED
        RemoteLog.log("INPUT", "connected to=$target")
        thread(name = "input-link-replies", isDaemon = true) { readReplies(socket) }

        var nextPingAt = SystemClock.elapsedRealtime()
        while (endpoint == target && !socket.isClosed) {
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
                            "round_trip_ms n=%d min=%.1f median=%.1f max=%.1f",
                            roundTrips.size, roundTrips.first(), roundTrips[roundTrips.size / 2], roundTrips.last(),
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
}
