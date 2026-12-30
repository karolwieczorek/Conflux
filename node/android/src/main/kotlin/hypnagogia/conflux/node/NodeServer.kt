package hypnagogia.conflux.node

import hypnagogia.conflux.shared.Identity
import hypnagogia.conflux.shared.Pairing
import hypnagogia.conflux.shared.SecureLink
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.concurrent.thread

/** A connection of a paired device, after the four bytes that say what it is for. */
class Connection(
    val socket: SSLSocket,
    /** Address and port of the device. */
    val peer: String,
    val link: Link,
)

/**
 * The port of the node: takes every connection, puts it inside TLS 1.3, lets in
 * only the devices that are paired, and pairs new ones while the pairing window
 * is open. All of it is described in docs/pairing-protocol.md, and
 * node/src/hub.rs and node/src/secure.rs are the same for Windows.
 *
 * [channels] serve the kinds of connection this node knows, by the four bytes
 * they start with, and [protocols] names their versions for the answer of
 * docs/info-protocol.md. [prepare] sets what only Android can on a new
 * connection.
 */
class NodeServer(
    private val identity: Identity,
    private val gate: Gate,
    private val version: String,
    private val protocols: String,
    private val channels: Map<String, (Connection) -> Unit>,
    private val prepare: (Socket) -> Unit = {},
) {
    private val fingerprint = Pairing.fingerprint(identity.certificate)
    private val server = ServerSocket()

    @Volatile
    private var stopped = false

    val port: Int get() = server.localPort

    /** Takes connections on [port] from now on. Throws when the port is not free. */
    fun start(port: Int) {
        server.reuseAddress = true
        server.bind(InetSocketAddress(port))
        thread(name = "node-accept", isDaemon = true) { accept() }
        thread(name = "node-watch", isDaemon = true) { watch() }
    }

    /** Ends every connection and takes no more. */
    fun stop() {
        stopped = true
        try {
            server.close()
        } catch (_: IOException) {
        }
        gate.cutAll()
    }

    private fun accept() {
        while (!stopped) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (stopped) return
                NodeLog.log("NODE", "failed to accept a connection: ${e.message}")
                Thread.sleep(ACCEPT_PAUSE_MS)
                continue
            }
            thread(name = "node-client", isDaemon = true) { handle(socket) }
        }
    }

    /** Ends the connections of a device at the moment its pairing ends. */
    private fun watch() {
        while (!stopped) {
            for ((device, count) in gate.endPairings(unixNow())) {
                NodeLog.log("PAIR", "the pairing of ${device.name} has ended after a week: closed $count connections")
            }
            Thread.sleep(WATCH_INTERVAL_MS)
        }
    }

    private fun handle(plain: Socket) {
        val address = plain.inetAddress?.hostAddress ?: "?"
        val peer = "$address:${plain.port}"
        plain.use {
            try {
                plain.tcpNoDelay = true
                plain.soTimeout = FIRST_BYTES_TIMEOUT_MS
                prepare(plain)
                val socket = try {
                    handshake(plain, address)
                } catch (e: Exception) {
                    return refuse(address, "the TLS handshake failed: ${e.message ?: e.javaClass.simpleName}")
                }
                socket.use { serve(it, plain, address, peer) }
            } catch (e: IOException) {
                NodeLog.log("NODE", "connection from $peer failed: ${e.message ?: e.javaClass.simpleName}")
            } catch (e: RuntimeException) {
                // A fault in one connection must not end the others.
                NodeLog.log("ERROR", "connection from $peer: ${e.stackTraceToString()}")
            }
        }
    }

    private fun handshake(plain: Socket, address: String): SSLSocket {
        // A context of its own for every connection has no session to resume,
        // so both sides show their certificate every time.
        val context = SSLContext.getInstance("TLSv1.3")
        context.init(identity.keyManagers, arrayOf(AnyDevice), null)
        val socket = context.socketFactory.createSocket(plain, address, plain.port, true) as SSLSocket
        socket.useClientMode = false
        socket.needClientAuth = true
        socket.enabledProtocols = arrayOf("TLSv1.3")
        socket.startHandshake()
        return socket
    }

    private fun serve(socket: SSLSocket, plain: Socket, address: String, peer: String) {
        val certificate = socket.session.peerCertificates.firstOrNull()?.encoded
            ?: return refuse(address, "it showed no certificate")
        val device = Pairing.fingerprint(certificate)
        val deviceHex = Pairing.hex(device)
        val input = socket.inputStream
        val hello = try {
            SecureLink.fields(readLine(input))
        } catch (e: IOException) {
            return refuse(address, "it sent no first line: ${e.message}")
        }

        val now = unixNow()
        val standing = gate.trust.standing(deviceHex, now)
        // Android does not say which key exchange a connection got, so the line
        // of this node has no `kx`.
        val answer = when (standing) {
            is Standing.Paired -> "receiver=$version paired=1 ends=${standing.endsAt}\n"
            else -> {
                val reason = if (standing === Standing.Ended) "ended" else "unknown"
                val pairing = if (gate.trust.window() != null) "open" else "closed"
                "receiver=$version paired=0 reason=$reason pairing=$pairing\n"
            }
        }
        socket.outputStream.send(answer.toByteArray(Charsets.UTF_8))

        val first = ByteArray(MAGIC_BYTES)
        try {
            DataInputStream(input).readFully(first)
        } catch (e: IOException) {
            // A device that is not paired asks, hears no, and goes.
            if (standing !is Standing.Paired) return refuse(address, notPaired(standing))
            NodeLog.log("NODE", "$peer connected but sent nothing")
            return
        }
        val kind = String(first, Charsets.ISO_8859_1)
        if (kind == PAIR) return pair(socket, device, peer, now)
        if (standing !is Standing.Paired) return refuse(address, notPaired(standing))

        val link = gate.link(deviceHex, plain, now) ?: return refuse(address, notPaired(Standing.Unknown))
        try {
            gate.trust.seen(deviceHex, now)
            val connection = Connection(socket, peer, link)
            val channel = channels[kind]
            when {
                channel != null -> {
                    plain.soTimeout = 0
                    channel(connection)
                }
                kind == INFO -> answerInfo(socket)
                // A kind of connection this node does not have, such as sound.
                kind.startsWith("CFX") -> NodeLog.log("NODE", "$peer asked for $kind, which this node does not have")
                else -> {
                    plain.soTimeout = 0
                    receiveLogs(connection, first, hello["client"] ?: "?")
                }
            }
        } finally {
            gate.unlink(link)
        }
    }

    /** Serves a connection that pairs a device. The code never reaches the log. */
    private fun pair(socket: SSLSocket, device: ByteArray, peer: String, now: Long) {
        val name: String
        val proof = ByteArray(Pairing.PROOF_BYTES)
        try {
            val input = DataInputStream(socket.inputStream)
            name = String(ByteArray(input.readUnsignedByte()).also { input.readFully(it) }, Charsets.UTF_8)
            input.readFully(proof)
        } catch (e: IOException) {
            // Without a proof this was no try, so it does not count as one.
            NodeLog.log("PAIR", "$peer began to pair and sent no proof: ${e.message}")
            return
        }
        val attempt = gate.trust.tryPair(device, name, proof, peer, now)
        NodeLog.log(
            "PAIR",
            when (attempt) {
                is Attempt.Paired -> "paired a device from $peer: ${Trust.cleanName(name)}"
                is Attempt.WrongCode -> "wrong pairing code from $peer, ${attempt.triesLeft} tries left"
                Attempt.NotOpen -> "$peer tried to pair while the pairing window is closed"
                Attempt.Stopped -> "$peer tried to pair with a code that had three wrong tries"
            },
        )
        socket.outputStream.send(reply(attempt))
    }

    /** Tells a remote what this node is, whatever version its question has. */
    private fun answerInfo(socket: SSLSocket) {
        if (socket.inputStream.read() < 0) return
        socket.outputStream.send("receiver=$version $protocols\n".toByteArray(Charsets.UTF_8))
    }

    /** Takes the log lines of a remote into the log of this node. */
    private fun receiveLogs(connection: Connection, first: ByteArray, client: String) {
        NodeLog.log("NODE", "logs of $client connected from ${connection.peer}")
        val input = BufferedInputStream(SequenceInputStream(ByteArrayInputStream(first), connection.socket.inputStream))
        try {
            while (true) {
                val line = readLine(input, LOG_LINE_LIMIT)
                if (connection.link.cut) break
                NodeLog.log("REMOTE", "$client\t$line")
            }
        } catch (_: IOException) {
            // The remote left, with or without the goodbye of TLS.
        }
        NodeLog.log("NODE", "logs of $client ended for ${connection.peer}")
    }

    private fun refuse(address: String, reason: String) {
        if (gate.refuse(address, reason)) NodeLog.log("NODE", "refused a connection from $address: $reason")
    }

    private fun notPaired(standing: Standing) =
        if (standing === Standing.Ended) "its pairing has ended, and it has to be paired again" else "it is not paired"

    /**
     * Takes the certificate of every device. Which devices may connect is
     * decided afterwards, from the certificate, by the list of paired devices:
     * no authority vouches for a device, so there is no chain to check here.
     * That the device holds the key of its certificate is checked by TLS.
     */
    private object AnyDevice : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = refuse()
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = refuse()
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = refuse()
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun refuse(): Nothing = throw java.security.cert.CertificateException("this node is never a client")
    }

    companion object {
        private const val PAIR = "CFXP"
        private const val INFO = "CFXQ"
        private const val MAGIC_BYTES = 4

        /** How long a new connection may take over each step up to the bytes that say what it is for. */
        private const val FIRST_BYTES_TIMEOUT_MS = 5_000
        private const val WATCH_INTERVAL_MS = 1_000L
        private const val ACCEPT_PAUSE_MS = 200L

        /** The longest line a device may open a connection with. */
        private const val HELLO_LIMIT = 256
        private const val LOG_LINE_LIMIT = 64 * 1024

        fun unixNow(): Long = System.currentTimeMillis() / 1_000

        /** Reads one line byte by byte, so that nothing after it is taken. */
        internal fun readLine(input: InputStream, limit: Int = HELLO_LIMIT): String {
            val line = ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte < 0) throw EOFException("the device closed the connection")
                if (byte == '\n'.code) return line.toString("UTF-8").trimEnd('\r')
                if (line.size() == limit) throw IOException("the line is too long")
                line.write(byte)
            }
        }

        /** The reply to a try to pair. */
        internal fun reply(attempt: Attempt): ByteArray = when (attempt) {
            is Attempt.Paired ->
                byteArrayOf(Pairing.PAIRED.toByte()) + attempt.proof +
                    ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(attempt.endsAt).array()
            is Attempt.WrongCode -> byteArrayOf(Pairing.WRONG_CODE.toByte(), attempt.triesLeft.toByte())
            Attempt.NotOpen -> byteArrayOf(Pairing.NOT_OPEN.toByte())
            Attempt.Stopped -> byteArrayOf(Pairing.STOPPED.toByte())
        }
    }
}

/** Writes all of [bytes] and sends them on their way. */
internal fun java.io.OutputStream.send(bytes: ByteArray) {
    write(bytes)
    flush()
}
