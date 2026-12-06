package hypnagogia.conflux.shared

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.concurrent.thread

/** The key of this device and the certificate that names it. */
interface Identity {
    val keyManagers: Array<KeyManager>

    /** The certificate as it is sent, in DER. */
    val certificate: ByteArray
}

/** The receivers this device is paired with, by the fingerprint of their certificate, as hex. */
interface PairedReceivers {
    /** When the pairing with that receiver ends, in seconds since the Unix epoch. Null when there is none. */
    fun endOf(fingerprint: String): Long?

    fun put(fingerprint: String, endsAt: Long)

    fun remove(fingerprint: String)
}

/** The connection could not be opened because this device is not paired with the receiver. */
class NotPairedException(message: String) : IOException(message)

/**
 * Opens every connection to a receiver: TLS 1.3 with a certificate on both
 * sides, the two opening lines, and the check that the receiver is one this
 * device is paired with. Also pairs. All of it is described in
 * docs/pairing-protocol.md.
 *
 * The cryptography is that of the platform. A code and a key never reach a log.
 */
object SecureLink {

    /** How this device stands with the receiver at one address, as far as the last connection told. */
    class Standing(
        val paired: Boolean,
        /** When the pairing ends, in seconds since the Unix epoch. Zero when not paired. */
        val endsAt: Long,
        /** Why the device is not paired, in words for the user. Null when it is. */
        val reason: String?,
        /** Whether the receiver said that its pairing window is open. */
        val pairingOpen: Boolean,
        /** The key exchange of the last connection, for example `X25519MLKEM768`. */
        val keyExchange: String?,
        val receiverVersion: String?,
        /** The fingerprint of the receiver this is about, as hex. */
        internal val fingerprint: String?,
        internal val checkedAtMs: Long,
    )

    /** The answer to a try to pair. */
    sealed class PairResult {
        class Paired(val endsAt: Long) : PairResult()
        class WrongCode(val triesLeft: Int) : PairResult()

        /** The pairing window of the receiver is closed. */
        object NotOpen : PairResult()

        /** The code had three wrong tries and pairs nothing any more. */
        object Stopped : PairResult()

        /** What was typed is not a whole code. */
        object NotACode : PairResult()

        /** The receiver did not prove that it knows the code. */
        object NoProof : PairResult()
        class Failed(val reason: String) : PairResult()
    }

    private const val HANDSHAKE_TIMEOUT_MS = 5_000
    private const val LINE_LIMIT = 256

    /** How long a "not paired" is taken for granted before the receiver is asked again. */
    private const val NOT_PAIRED_QUIET_MS = 5_000L

    const val SECONDS_PER_DAY = 24 * 60 * 60L
    private const val CODE_LENGTH = Pairing.CODE_LENGTH

    /** How long a try to connect for pairing may take. */
    const val PAIR_TIMEOUT_MS = 3_000

    private lateinit var identity: Identity
    private lateinit var receivers: PairedReceivers
    private lateinit var context: SSLContext
    private var hello = ""
    private var deviceName = ""

    private val standings = ConcurrentHashMap<RemoteLog.Endpoint, Standing>()

    /** Why no connection can be opened at all. Null when one can. */
    @Volatile
    private var unavailable: String? = "the protection of the connections is not set up"

    /** Where notes about pairing go. Set by the app; nothing in the tests. */
    @Volatile
    var log: (tag: String, message: String) -> Unit = { _, _ -> }

    /** Called once, before the first connection. [client] is `phone` or `quest`. */
    fun init(identity: Identity, receivers: PairedReceivers, appVersion: String, client: String, deviceName: String) {
        this.identity = identity
        this.receivers = receivers
        this.deviceName = deviceName
        hello = "app=$appVersion client=$client\n"
        context = SSLContext.getInstance("TLSv1.3").apply {
            init(identity.keyManagers, arrayOf(AnyReceiver), null)
        }
        standings.clear()
        unavailable = null
    }

    /** Says that no connection can be opened, and why. Every try then fails with [reason]. */
    fun unavailable(reason: String) {
        unavailable = reason
    }

    /** What the last connection to [endpoint] told. Null before the first one. */
    fun standing(endpoint: RemoteLog.Endpoint): Standing? = standings[endpoint]

    /**
     * Opens a connection to the receiver at [endpoint] and returns it once the
     * receiver has let this device in. What the connection is for is sent by
     * the caller. Throws [NotPairedException] when the device is not paired
     * with that receiver, and any other [IOException] when the connection fails.
     */
    fun open(endpoint: RemoteLog.Endpoint, connectTimeoutMs: Int): Socket {
        // A device that is not paired would otherwise ask again with every
        // connection it wants, several times a second.
        standings[endpoint]?.let { last ->
            if (!last.paired && System.currentTimeMillis() - last.checkedAtMs < NOT_PAIRED_QUIET_MS) {
                throw NotPairedException(last.reason ?: "not paired")
            }
        }
        val opened = handshake(endpoint, connectTimeoutMs)
        try {
            val known = receivers.endOf(opened.fingerprint)
            val reason = when {
                // A receiver this device never paired with, or one that shows
                // another certificate than before. What it says does not matter.
                known == null -> "not paired with this PC"
                opened.answer["paired"] == "1" -> null
                opened.answer["reason"] == "ended" -> "the pairing with this PC has ended"
                else -> "this PC no longer has this device as paired"
            }
            if (reason != null) {
                // The receiver has the last word on a pairing it does not have.
                if (known != null) receivers.remove(opened.fingerprint)
                noteStanding(endpoint, opened, paired = false, endsAt = 0, reason = reason)
                throw NotPairedException(reason)
            }
            val endsAt = opened.answer["ends"]?.toLongOrNull() ?: known ?: 0L
            if (endsAt != known) receivers.put(opened.fingerprint, endsAt)
            noteStanding(endpoint, opened, paired = true, endsAt = endsAt, reason = null)
            return opened.socket
        } catch (e: Exception) {
            close(opened.socket)
            throw e
        }
    }

    /**
     * Pairs this device with the receiver at [endpoint], with the code its
     * pairing window shows. Blocks, so not for the main thread.
     */
    fun pair(endpoint: RemoteLog.Endpoint, typedCode: String, connectTimeoutMs: Int): PairResult {
        val code = Pairing.normalize(typedCode) ?: return PairResult.NotACode
        val opened = try {
            handshake(endpoint, connectTimeoutMs)
        } catch (e: IOException) {
            return PairResult.Failed(e.message ?: e.javaClass.simpleName)
        }
        try {
            val app = Pairing.fingerprint(identity.certificate)
            val receiver = Pairing.fingerprint(opened.certificate)
            val out = opened.socket.getOutputStream()
            out.write(Pairing.request(deviceName, Pairing.proof(code, Pairing.ROLE_APP, app, receiver)))
            out.flush()

            // From here on a receiver that knows the code answers. One that
            // falls silent or closes did not prove that it does.
            val input = opened.socket.getInputStream()
            val result = try {
                when (val status = input.read()) {
                    Pairing.PAIRED -> {
                        val proof = readFully(input, Pairing.PROOF_BYTES)
                        val ends = readFully(input, 8)
                        if (!Pairing.sameProof(proof, Pairing.proof(code, Pairing.ROLE_RECEIVER, app, receiver))) {
                            PairResult.NoProof
                        } else {
                            var endsAt = 0L
                            for (index in 7 downTo 0) endsAt = (endsAt shl 8) or (ends[index].toLong() and 0xFF)
                            PairResult.Paired(endsAt)
                        }
                    }
                    Pairing.WRONG_CODE -> PairResult.WrongCode(input.read().coerceAtLeast(0))
                    Pairing.NOT_OPEN -> PairResult.NotOpen
                    Pairing.STOPPED -> PairResult.Stopped
                    -1 -> PairResult.NoProof
                    else -> PairResult.Failed("the receiver sent an answer this app does not know: $status")
                }
            } catch (_: IOException) {
                PairResult.NoProof
            }
            if (result is PairResult.Paired) {
                receivers.put(opened.fingerprint, result.endsAt)
                noteStanding(endpoint, opened, paired = true, endsAt = result.endsAt, reason = null)
            }
            // The result is logged, the code never.
            log("PAIR", "tried to=$endpoint result=${result.javaClass.simpleName}")
            return result
        } catch (e: IOException) {
            return PairResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            close(opened.socket)
        }
    }

    /** What a user reads after a try to pair. */
    fun explain(result: PairResult): String = when (result) {
        is PairResult.Paired -> "paired for ${span(result.endsAt - System.currentTimeMillis() / 1000)}"
        is PairResult.WrongCode ->
            if (result.triesLeft > 0) {
                "wrong code, ${result.triesLeft} tries left"
            } else {
                "wrong code. That was the third wrong try: make a new code in the receiver"
            }
        PairResult.NotOpen -> "the receiver is not pairing: press Pair a device in its window"
        PairResult.Stopped -> "this code had three wrong tries: make a new code in the receiver"
        PairResult.NotACode -> "a code has $CODE_LENGTH characters, such as ABCD-EFGH-2345"
        PairResult.NoProof ->
            "the receiver did not prove that it knows the code. If the code was typed correctly, " +
                "something may be between this device and the PC: make a new code in the receiver"
        is PairResult.Failed -> "could not reach the receiver: ${result.reason}"
    }

    /** Forgets the pairing with the receiver last met at [endpoint]. It has to be paired again. */
    fun forget(endpoint: RemoteLog.Endpoint) {
        val last = standings[endpoint] ?: return
        last.fingerprint?.let { receivers.remove(it) }
        standings[endpoint] = Standing(
            paired = false, endsAt = 0, reason = "not paired with this PC", pairingOpen = last.pairingOpen,
            keyExchange = last.keyExchange, receiverVersion = last.receiverVersion,
            fingerprint = last.fingerprint, checkedAtMs = 0,
        )
    }

    /** What a user reads about the pairing with the PC at [endpoint], in one line. */
    fun describe(endpoint: RemoteLog.Endpoint, nowMs: Long = System.currentTimeMillis()): String {
        val standing = standings[endpoint] ?: return "not connected yet"
        if (!standing.paired) return standing.reason ?: "not paired with this PC"
        val left = standing.endsAt - nowMs / 1000
        val time = when {
            left <= 0 -> "ends now"
            left < SECONDS_PER_DAY -> "ends in ${span(left)}: pair again to go on"
            else -> "for another ${span(left)}"
        }
        return "paired, $time" + (standing.keyExchange?.let { ", key exchange $it" } ?: "")
    }

    /** Whether the pairing with the PC at [endpoint] ends within a day. */
    fun endsSoon(endpoint: RemoteLog.Endpoint, nowMs: Long = System.currentTimeMillis()): Boolean {
        val standing = standings[endpoint] ?: return false
        return standing.paired && standing.endsAt - nowMs / 1000 < SECONDS_PER_DAY
    }

    /** A length of time in its two largest units, as `6 d 3 h` or `12 min`. */
    fun span(seconds: Long): String {
        val days = seconds / SECONDS_PER_DAY
        val hours = seconds % SECONDS_PER_DAY / 3_600
        val minutes = seconds % 3_600 / 60
        return when {
            days > 0 -> "$days d $hours h"
            hours > 0 -> "$hours h $minutes min"
            else -> "${minutes.coerceAtLeast(1)} min"
        }
    }

    private class Opened(
        val socket: SSLSocket,
        val certificate: ByteArray,
        val fingerprint: String,
        val answer: Map<String, String>,
    )

    /** Connects, does the handshake and exchanges the opening lines. */
    private fun handshake(endpoint: RemoteLog.Endpoint, connectTimeoutMs: Int): Opened {
        unavailable?.let { throw IOException(it) }
        val plain = Socket()
        try {
            plain.tcpNoDelay = true
            plain.connect(InetSocketAddress(endpoint.host, endpoint.port), connectTimeoutMs)
            plain.soTimeout = HANDSHAKE_TIMEOUT_MS
            val socket = context.socketFactory.createSocket(plain, endpoint.host, endpoint.port, true) as SSLSocket
            socket.useClientMode = true
            socket.enabledProtocols = arrayOf("TLSv1.3")
            socket.startHandshake()
            val certificate = socket.session.peerCertificates.firstOrNull()?.encoded
                ?: throw IOException("the receiver showed no certificate")
            val out = socket.getOutputStream()
            out.write(hello.toByteArray(Charsets.UTF_8))
            out.flush()
            val answer = fields(readLine(socket.getInputStream()))
            if (answer["receiver"] == null) throw IOException("the PC did not answer as a receiver does")
            return Opened(socket, certificate, Pairing.hex(Pairing.fingerprint(certificate)), answer)
        } catch (e: Exception) {
            close(plain)
            // A receiver from before v0.2.0 does not speak TLS and never answers the handshake.
            throw e as? IOException ?: IOException(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun noteStanding(endpoint: RemoteLog.Endpoint, opened: Opened, paired: Boolean, endsAt: Long, reason: String?) {
        val before = standings[endpoint]
        // Written when it changes, not with every connection.
        if (before == null || before.paired != paired || before.reason != reason) {
            log(
                "PAIR",
                "standing to=$endpoint paired=$paired" + (reason?.let { " reason=\"$it\"" } ?: "") +
                    " receiver=${opened.answer["receiver"]} kx=${opened.answer["kx"]} pairing=${opened.answer["pairing"]}",
            )
        }
        standings[endpoint] = Standing(
            paired = paired,
            endsAt = endsAt,
            reason = reason,
            pairingOpen = opened.answer["pairing"] == "open",
            keyExchange = opened.answer["kx"] ?: standings[endpoint]?.keyExchange,
            receiverVersion = opened.answer["receiver"],
            fingerprint = opened.fingerprint,
            checkedAtMs = System.currentTimeMillis(),
        )
    }

    /** Reads one line byte by byte, so that nothing after it is taken. */
    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0) throw EOFException("the PC closed the connection")
            if (byte == '\n'.code) break
            if (line.size() == LINE_LIMIT) throw IOException("the first line of the PC is too long")
            line.write(byte)
        }
        return line.toString("UTF-8").trimEnd('\r')
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = input.read(bytes, filled, count - filled)
            if (read < 0) throw EOFException("the PC closed the connection")
            filled += read
        }
        return bytes
    }

    /** The `key=value` pairs of a line. */
    internal fun fields(line: String): Map<String, String> {
        val fields = HashMap<String, String>()
        for (pair in line.trim().split(' ')) {
            val equals = pair.indexOf('=')
            if (equals > 0) fields[pair.substring(0, equals)] = pair.substring(equals + 1)
        }
        return fields
    }

    /**
     * Ends a connection from a thread that must not touch the network, as
     * the main thread of an app must not. A TLS connection says goodbye when
     * it is closed, which is a write to the network, and Android ends an app
     * that does that on its main thread. So the closing is done on another one.
     */
    fun closeFromAnyThread(socket: Socket?) {
        if (socket == null) return
        thread(name = "close-link", isDaemon = true) { close(socket) }
    }

    private fun close(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    /**
     * Takes the certificate of every receiver. Which receiver is the right one
     * is decided after the handshake, from its certificate: no authority
     * vouches for a receiver, so there is no chain to check here. That the
     * receiver holds the key of its certificate is checked by TLS itself.
     */
    private object AnyReceiver : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = refuse()
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = refuse()
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = refuse()
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

        private fun refuse(): Nothing = throw java.security.cert.CertificateException("this app is never a server")
    }
}

/** Hands TLS the one key of this device, whatever kind of key the receiver asks for. */
class SingleKeyManager(private val key: PrivateKey, private val chain: Array<X509Certificate>) : X509ExtendedKeyManager() {
    override fun chooseClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = ALIAS
    override fun chooseEngineClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) = ALIAS
    override fun getClientAliases(keyType: String?, issuers: Array<Principal>?) = arrayOf(ALIAS)
    override fun getCertificateChain(alias: String?) = chain
    override fun getPrivateKey(alias: String?) = key
    override fun getServerAliases(keyType: String?, issuers: Array<Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<Principal>?, socket: Socket?): String? = null

    private companion object {
        const val ALIAS = "conflux-device"
    }
}
