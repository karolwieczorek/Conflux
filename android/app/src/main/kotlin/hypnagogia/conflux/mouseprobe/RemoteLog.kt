package hypnagogia.conflux.mouseprobe

import android.content.Context
import android.os.SystemClock
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Sends log lines to a TCP receiver on the PC.
 *
 * Lines produced while there is no connection go to a spool file and are sent
 * first after the next connect. Lines written just before a connection drops can
 * be lost in transit; the gap is visible in the sequence numbers.
 *
 * Line format: seq TAB wall-clock ms TAB elapsedRealtime µs TAB tag TAB message
 */
object RemoteLog {
    const val DEFAULT_PORT = 47800

    private const val QUEUE_CAPACITY = 65_536
    private const val SPOOL_LIMIT_BYTES = 16L * 1024 * 1024
    private const val RECONNECT_DELAY_MS = 2_000L
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val POLL_MS = 250L

    enum class State { OFF, CONNECTING, CONNECTED }

    data class Endpoint(val host: String, val port: Int) {
        override fun toString() = "$host:$port"
    }

    @Volatile
    var state = State.OFF
        private set

    @Volatile
    var endpoint: Endpoint? = null
        private set

    @Volatile
    var lastError: String? = null
        private set

    /** Lines lost because the queue or the spool file was full. */
    val droppedLines = AtomicLong()
    val spoolBytes = AtomicLong()

    private val queue = ArrayBlockingQueue<String>(QUEUE_CAPACITY)
    private val sequence = AtomicLong()

    private val spoolLock = Any()
    private lateinit var spoolFile: File
    private var spoolOut: FileOutputStream? = null

    @Volatile
    private var nextAttemptAt = 0L

    fun init(context: Context) {
        spoolFile = File(context.filesDir, "log-spool.txt")
        spoolBytes.set(spoolFile.length())
        thread(name = "remote-log", isDaemon = true) { run() }
    }

    fun log(tag: String, message: String) {
        if (!queue.offer(format(tag, message))) droppedLines.incrementAndGet()
    }

    /** Accepts "host" or "host:port". */
    fun parseEndpoint(text: String): Endpoint? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val colon = trimmed.lastIndexOf(':')
        if (colon < 0) return Endpoint(trimmed, DEFAULT_PORT)
        val host = trimmed.substring(0, colon)
        val port = trimmed.substring(colon + 1).toIntOrNull() ?: return null
        if (host.isEmpty() || port !in 1..65_535) return null
        return Endpoint(host, port)
    }

    /**
     * Accepts one or more addresses separated by spaces, commas or semicolons.
     * Returns null when there is none or one of them is not an address. An
     * address given twice is kept once.
     */
    fun parseEndpoints(text: String): List<Endpoint>? {
        val result = ArrayList<Endpoint>()
        for (part in text.split(' ', ',', ';', '\t', '\n')) {
            if (part.isBlank()) continue
            val endpoint = parseEndpoint(part) ?: return null
            if (endpoint !in result) result += endpoint
        }
        return result.ifEmpty { null }
    }

    fun connect(target: Endpoint) {
        nextAttemptAt = 0L
        lastError = null
        endpoint = target
    }

    fun disconnect() {
        endpoint = null
    }

    /**
     * Called from the uncaught exception handler. Writes straight to the spool
     * file, because the process is about to die and the worker may never run again.
     */
    fun recordCrash(thread: Thread, error: Throwable) {
        try {
            val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
            synchronized(spoolLock) {
                spoolOut?.close()
                spoolOut = null
                FileOutputStream(spoolFile, true).use { stream ->
                    while (true) {
                        val pending = queue.poll() ?: break
                        stream.write(encode(pending))
                    }
                    stream.write(encode(format("CRASH", "thread=\"${thread.name}\"")))
                    trace.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                        stream.write(encode(format("CRASH", line.replace('\t', ' ').trimEnd())))
                    }
                }
            }
        } catch (_: Exception) {
            // Nothing useful can be done while the process is crashing.
        }
    }

    private fun format(tag: String, message: String): String = buildString(message.length + 48) {
        append(sequence.incrementAndGet()).append('\t')
        append(System.currentTimeMillis()).append('\t')
        append(SystemClock.elapsedRealtimeNanos() / 1_000).append('\t')
        append(tag).append('\t')
        append(message)
    }

    private fun encode(line: String): ByteArray = (line + "\n").toByteArray(Charsets.UTF_8)

    private fun run() {
        var socket: Socket? = null
        var out: OutputStream? = null
        var connectedTo: Endpoint? = null

        fun close() {
            try {
                socket?.close()
            } catch (_: IOException) {
            }
            socket = null
            out = null
            connectedTo = null
        }

        while (true) {
            val wanted = endpoint
            if (socket != null && wanted != connectedTo) {
                close()
                log("NET", "disconnected reason=requested")
            }

            if (wanted == null) {
                state = State.OFF
            } else if (socket == null) {
                state = State.CONNECTING
                if (SystemClock.elapsedRealtime() >= nextAttemptAt) {
                    val candidate = Socket()
                    try {
                        candidate.connect(InetSocketAddress(wanted.host, wanted.port), CONNECT_TIMEOUT_MS)
                        val stream = BufferedOutputStream(candidate.getOutputStream(), 64 * 1024)
                        sendSpool(stream)
                        socket = candidate
                        out = stream
                        connectedTo = wanted
                        lastError = null
                        state = State.CONNECTED
                        log("NET", "connected to=$wanted")
                    } catch (e: IOException) {
                        try {
                            candidate.close()
                        } catch (_: IOException) {
                        }
                        lastError = e.message ?: e.javaClass.simpleName
                        nextAttemptAt = SystemClock.elapsedRealtime() + RECONNECT_DELAY_MS
                    }
                }
            }

            // The timeout doubles as the interval at which endpoint changes are noticed.
            val line = queue.poll(POLL_MS, TimeUnit.MILLISECONDS)
            val stream = out
            if (stream == null) {
                if (line != null) spool(line)
                continue
            }
            try {
                if (line != null) stream.write(encode(line))
                if (queue.isEmpty()) stream.flush()
            } catch (e: IOException) {
                close()
                val reason = e.message ?: e.javaClass.simpleName
                lastError = reason
                nextAttemptAt = SystemClock.elapsedRealtime() + RECONNECT_DELAY_MS
                state = if (endpoint != null) State.CONNECTING else State.OFF
                if (line != null) spool(line)
                log("NET", "disconnected reason=\"$reason\"")
            }
        }
    }

    private fun spool(line: String) {
        val bytes = encode(line)
        synchronized(spoolLock) {
            if (spoolBytes.get() + bytes.size > SPOOL_LIMIT_BYTES) {
                droppedLines.incrementAndGet()
                return
            }
            try {
                val stream = spoolOut ?: FileOutputStream(spoolFile, true).also { spoolOut = it }
                stream.write(bytes)
                spoolBytes.addAndGet(bytes.size.toLong())
            } catch (_: IOException) {
                droppedLines.incrementAndGet()
            }
        }
    }

    /** The spool file is kept when sending fails, so it is retried on the next connect. */
    private fun sendSpool(out: OutputStream) {
        synchronized(spoolLock) {
            spoolOut?.close()
            spoolOut = null
            if (spoolFile.length() > 0) {
                spoolFile.inputStream().use { it.copyTo(out) }
                out.flush()
            }
            spoolFile.delete()
            spoolBytes.set(0)
        }
    }
}
