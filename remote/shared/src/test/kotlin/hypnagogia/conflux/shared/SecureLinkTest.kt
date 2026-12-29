package hypnagogia.conflux.shared

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

private const val STORE_PASSWORD = "conflux-test"
private const val CODE = "ABCDEFGH2345"
private const val TIMEOUT_MS = 3_000

private fun keyStore(name: String): KeyStore = KeyStore.getInstance("PKCS12").apply {
    SecureLinkTest::class.java.getResourceAsStream("/$name.p12").use { load(it, STORE_PASSWORD.toCharArray()) }
}

/** A device whose key is in a file of the tests, in place of the key store of Android. */
private class TestIdentity(name: String) : Identity {
    override val keyManagers: Array<KeyManager>
    override val certificate: ByteArray

    init {
        val store = keyStore(name)
        val named = store.getCertificate("conflux") as X509Certificate
        certificate = named.encoded
        keyManagers = arrayOf(
            SingleKeyManager(store.getKey("conflux", STORE_PASSWORD.toCharArray()) as PrivateKey, arrayOf(named)),
        )
    }
}

private class MemoryNodes : PairedNodes {
    val ends = HashMap<String, Long>()
    override fun endOf(fingerprint: String): Long? = synchronized(ends) { ends[fingerprint] }
    override fun put(fingerprint: String, endsAt: Long) = synchronized(ends) { ends[fingerprint] = endsAt }
    override fun remove(fingerprint: String) {
        synchronized(ends) { ends.remove(fingerprint) }
    }
}

/**
 * Speaks the node's side of docs/pairing-protocol.md as far as the tests
 * need it, with the TLS of the JDK. The real node is tried in
 * [SecureLinkTest.worksWithTheNode].
 */
private class FakeNode(storeName: String) : AutoCloseable {
    @Volatile var paired = false
    @Volatile var reason = "unknown"
    @Volatile var pairingOpen = false
    @Volatile var wrongTries = 0

    /** Answers a try with a proof it made up. */
    @Volatile var lies = false

    /** Closes the connection in place of answering a try. */
    @Volatile var fallsSilent = false

    /** When a pairing made here ends. */
    @Volatile var endsAt = 2_000_000_000L

    val hellos = CopyOnWriteArrayList<String>()
    val names = CopyOnWriteArrayList<String>()
    val certificate: ByteArray = keyStore(storeName).getCertificate("conflux").encoded
    val fingerprint: String = Pairing.hex(Pairing.fingerprint(certificate))

    private val server: SSLServerSocket
    val endpoint: RemoteLog.Endpoint

    init {
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore(storeName), STORE_PASSWORD.toCharArray())
        }
        val context = SSLContext.getInstance("TLSv1.3").apply { init(keys.keyManagers, arrayOf(AnyDevice), null) }
        server = context.serverSocketFactory.createServerSocket(0) as SSLServerSocket
        server.needClientAuth = true
        server.enabledProtocols = arrayOf("TLSv1.3")
        endpoint = RemoteLog.Endpoint("127.0.0.1", server.localPort)
        thread(isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept() as SSLSocket
                } catch (_: IOException) {
                    break
                }
                thread(isDaemon = true) {
                    try {
                        socket.use { serve(it) }
                    } catch (_: IOException) {
                    }
                }
            }
        }
    }

    private fun serve(socket: SSLSocket) {
        socket.soTimeout = TIMEOUT_MS
        socket.startHandshake()
        val device = Pairing.fingerprint(socket.session.peerCertificates[0].encoded)
        val input = socket.inputStream
        val out = socket.outputStream
        hellos += readLine(input)
        val answer = if (paired) {
            "receiver=0.2.0 paired=1 ends=$endsAt kx=TESTKX\n"
        } else {
            "receiver=0.2.0 paired=0 reason=$reason pairing=${if (pairingOpen) "open" else "closed"}\n"
        }
        out.write(answer.toByteArray())
        out.flush()

        val kind = String(input.readNBytes(4), Charsets.US_ASCII)
        if (kind == "CFXP") {
            val name = String(input.readNBytes(input.read()), Charsets.UTF_8)
            val proof = input.readNBytes(Pairing.PROOF_BYTES)
            names += name
            val own = Pairing.fingerprint(certificate)
            when {
                fallsSilent -> return
                !pairingOpen -> out.write(Pairing.NOT_OPEN)
                wrongTries >= 3 -> out.write(Pairing.STOPPED)
                lies -> out.write(byteArrayOf(Pairing.PAIRED.toByte()) + ByteArray(32) { 1 } + ByteArray(8))
                !Pairing.sameProof(proof, Pairing.proof(CODE, Pairing.ROLE_APP, device, own)) -> {
                    wrongTries++
                    out.write(byteArrayOf(Pairing.WRONG_CODE.toByte(), (3 - wrongTries).toByte()))
                }
                else -> {
                    paired = true
                    val ends = ByteArray(8) { index -> (endsAt ushr (8 * index)).toByte() }
                    out.write(
                        byteArrayOf(Pairing.PAIRED.toByte()) +
                            Pairing.proof(CODE, Pairing.ROLE_NODE, device, own) + ends,
                    )
                }
            }
            out.flush()
        } else if (paired && kind == "CFXQ") {
            input.read()
            out.write("receiver=0.2.0 input=2 image=2 audio=1\n".toByteArray())
            out.flush()
        }
    }

    override fun close() = server.close()

    /** Takes the certificate of every device, as the node does. */
    private object AnyDevice : X509ExtendedTrustManager() {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, socket: Socket?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?, engine: SSLEngine?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}

private fun readLine(input: InputStream): String {
    val line = ByteArrayOutputStream()
    while (true) {
        val byte = input.read()
        if (byte < 0 || byte == '\n'.code) break
        line.write(byte)
    }
    return line.toString("UTF-8")
}

class SecureLinkTest {
    private lateinit var nodes: MemoryNodes
    private val opened = ArrayList<AutoCloseable>()

    @Before
    fun setUp() {
        nodes = MemoryNodes()
        start()
    }

    @After
    fun tearDown() {
        for (resource in opened) resource.close()
    }

    /** Starts the app anew: what it remembers about its last connections is gone, its pairings are not. */
    private fun start() = SecureLink.init(TestIdentity("test-device"), nodes, "0.2.0", "test", "Test phone, test app")

    private fun node(store: String = "test-node") = FakeNode(store).also { opened += it }

    private fun notPaired(endpoint: RemoteLog.Endpoint): NotPairedException {
        try {
            SecureLink.open(endpoint, TIMEOUT_MS).close()
        } catch (e: NotPairedException) {
            return e
        }
        fail("the connection was opened")
        throw AssertionError()
    }

    @Test
    fun opensAConnectionToANodeItIsPairedWith() {
        val node = node()
        node.paired = true
        nodes.put(node.fingerprint, 1_000L)

        val socket = SecureLink.open(node.endpoint, TIMEOUT_MS)
        socket.soTimeout = TIMEOUT_MS
        socket.getOutputStream().write(NodeInfo.question())
        assertEquals("receiver=0.2.0 input=2 image=2 audio=1", readLine(socket.getInputStream()))
        socket.close()

        assertEquals(listOf("app=0.2.0 client=test"), node.hellos.toList())
        val standing = SecureLink.standing(node.endpoint)!!
        assertTrue(standing.paired)
        assertEquals("TESTKX", standing.keyExchange)
        assertEquals("0.2.0", standing.nodeVersion)
        // The node knows best when the pairing ends.
        assertEquals(node.endsAt, standing.endsAt)
        assertEquals(node.endsAt, nodes.endOf(node.fingerprint))
        assertEquals("TLSv1.3", (socket as SSLSocket).session.protocol)
    }

    @Test
    fun asksTheNodeThroughAProtectedConnection() {
        val node = node()
        node.paired = true
        nodes.put(node.fingerprint, 1_000L)
        assertEquals("0.2.0", NodeInfo.ask(node.endpoint)?.version)

        // Not paired, there is nobody to ask.
        val stranger = node("test-other-node")
        assertNull(NodeInfo.ask(stranger.endpoint))
    }

    @Test
    fun doesNotGoOnWithANodeItNeverPairedWith() {
        // A node that says yes to everybody, as an impostor would.
        val node = node()
        node.paired = true

        assertEquals("not paired with this PC", notPaired(node.endpoint).message)
        assertFalse(SecureLink.standing(node.endpoint)!!.paired)
        assertEquals("not paired with this PC", SecureLink.describe(node.endpoint))

        // The next tries do not ask the node again for a while.
        notPaired(node.endpoint)
        notPaired(node.endpoint)
        assertEquals(1, node.hellos.size)
    }

    @Test
    fun dropsAPairingTheNodeNoLongerHas() {
        val ended = node()
        ended.reason = "ended"
        nodes.put(ended.fingerprint, 1_000L)
        assertEquals("the pairing with this PC has ended", notPaired(ended.endpoint).message)
        assertNull(nodes.endOf(ended.fingerprint))

        val removed = node("test-other-node")
        nodes.put(removed.fingerprint, 1_000L)
        assertEquals("this PC no longer has this device as paired", notPaired(removed.endpoint).message)
        assertNull(nodes.endOf(removed.fingerprint))
    }

    @Test
    fun treatsAnotherCertificateAsANodeItIsNotPairedWith() {
        val known = node()
        nodes.put(known.fingerprint, 1_000L)
        // Another node answers, and says that the device is paired.
        val other = node("test-other-node")
        other.paired = true

        assertEquals("not paired with this PC", notPaired(other.endpoint).message)
        // The pairing with the node it knows is kept.
        assertEquals(1_000L, nodes.endOf(known.fingerprint))
        assertNull(nodes.endOf(other.fingerprint))
    }

    @Test
    fun pairsWithTheCodeAndIsLetInAfterwards() {
        val node = node()
        node.pairingOpen = true
        notPaired(node.endpoint)
        assertTrue(SecureLink.standing(node.endpoint)!!.pairingOpen)

        val result = SecureLink.pair(node.endpoint, "abcd-efgh-2345", TIMEOUT_MS)
        assertTrue(result.toString(), result is SecureLink.PairResult.Paired)
        assertEquals(node.endsAt, (result as SecureLink.PairResult.Paired).endsAt)
        assertEquals(node.endsAt, nodes.endOf(node.fingerprint))
        assertEquals(listOf("Test phone, test app"), node.names.toList())

        // Now at once, without waiting out the quiet time after "not paired".
        SecureLink.open(node.endpoint, TIMEOUT_MS).close()
        assertTrue(SecureLink.standing(node.endpoint)!!.paired)

        // The pairing is still there after the app was started anew.
        start()
        SecureLink.open(node.endpoint, TIMEOUT_MS).close()
    }

    @Test
    fun saysWhyACodeDidNotPair() {
        val node = node()
        assertTrue(SecureLink.pair(node.endpoint, CODE, TIMEOUT_MS) is SecureLink.PairResult.NotOpen)

        node.pairingOpen = true
        for (left in listOf(2, 1, 0)) {
            val wrong = SecureLink.pair(node.endpoint, "ZZZZ-ZZZZ-ZZZZ", TIMEOUT_MS)
            assertEquals(left, (wrong as SecureLink.PairResult.WrongCode).triesLeft)
        }
        assertTrue(SecureLink.pair(node.endpoint, CODE, TIMEOUT_MS) is SecureLink.PairResult.Stopped)
        assertTrue(nodes.ends.isEmpty())

        // What is not a whole code is not sent at all.
        val before = node.hellos.size
        assertTrue(SecureLink.pair(node.endpoint, "ABCD-EFGH", TIMEOUT_MS) is SecureLink.PairResult.NotACode)
        assertEquals(before, node.hellos.size)
    }

    @Test
    fun takesNoPairingWithoutTheProofOfTheNode() {
        // What a device in between can do: say that the device is paired
        // without knowing the code, or say nothing.
        val liar = node()
        liar.pairingOpen = true
        liar.lies = true
        assertTrue(SecureLink.pair(liar.endpoint, CODE, TIMEOUT_MS) is SecureLink.PairResult.NoProof)

        val silent = node("test-other-node")
        silent.pairingOpen = true
        silent.fallsSilent = true
        assertTrue(SecureLink.pair(silent.endpoint, CODE, TIMEOUT_MS) is SecureLink.PairResult.NoProof)

        assertTrue(nodes.ends.isEmpty())
        assertNull(SecureLink.standing(liar.endpoint)?.takeIf { it.paired })
    }

    @Test
    fun forgetsANode() {
        val node = node()
        node.paired = true
        nodes.put(node.fingerprint, 1_000L)
        SecureLink.open(node.endpoint, TIMEOUT_MS).close()

        SecureLink.forget(node.endpoint)
        assertNull(nodes.endOf(node.fingerprint))
        assertEquals("not paired with this PC", notPaired(node.endpoint).message)
    }

    @Test
    fun saysHowLongAPairingLasts() {
        val node = node()
        node.paired = true
        nodes.put(node.fingerprint, 1_000L)
        val nowMs = 1_800_000_000_000L
        val now = nowMs / 1000

        assertEquals("not connected yet", SecureLink.describe(node.endpoint, nowMs))
        node.endsAt = now + 6 * SecureLink.SECONDS_PER_DAY + 3 * 3_600 + 5
        SecureLink.open(node.endpoint, TIMEOUT_MS).close()
        assertEquals("paired, for another 6 d 3 h, key exchange TESTKX", SecureLink.describe(node.endpoint, nowMs))
        assertFalse(SecureLink.endsSoon(node.endpoint, nowMs))

        // Within a day of the end the app says so.
        node.endsAt = now + 5 * 3_600 + 12 * 60
        SecureLink.open(node.endpoint, TIMEOUT_MS).close()
        assertEquals(
            "paired, ends in 5 h 12 min: pair again to go on, key exchange TESTKX",
            SecureLink.describe(node.endpoint, nowMs),
        )
        assertTrue(SecureLink.endsSoon(node.endpoint, nowMs))
        assertEquals("12 min", SecureLink.span(12 * 60 + 5))
        assertEquals("1 min", SecureLink.span(20))
    }

    @Test
    fun failsWithoutAKey() {
        val node = node()
        SecureLink.unavailable("this device could not make its key")
        try {
            SecureLink.open(node.endpoint, TIMEOUT_MS).close()
            fail("the connection was opened")
        } catch (e: IOException) {
            assertEquals("this device could not make its key", e.message)
        }
        assertEquals(0, node.hellos.size)
    }

    /**
     * The real node, started by its own test `serves_for_the_cross_check`
     * with the pairing window open and the code of these tests. Skipped unless
     * CONFLUX_CROSS_NODE names its address.
     */
    @Test
    fun worksWithTheNode() {
        val address = System.getenv("CONFLUX_CROSS_NODE")
        assumeTrue("no node to try against", !address.isNullOrBlank())
        val endpoint = RemoteLog.parseEndpoint(address!!)!!

        assertEquals("not paired with this PC", notPaired(endpoint).message)
        val before = SecureLink.standing(endpoint)!!
        assertTrue(before.pairingOpen)
        assertNotNull(before.nodeVersion)

        val wrong = SecureLink.pair(endpoint, "ZZZZ-ZZZZ-ZZZZ", TIMEOUT_MS)
        assertEquals(2, (wrong as SecureLink.PairResult.WrongCode).triesLeft)
        val result = SecureLink.pair(endpoint, CODE, TIMEOUT_MS)
        assertTrue(result.javaClass.simpleName, result is SecureLink.PairResult.Paired)
        val week = 7 * SecureLink.SECONDS_PER_DAY
        val left = (result as SecureLink.PairResult.Paired).endsAt - System.currentTimeMillis() / 1000
        assertTrue("$left", left in (week - 60)..week)

        val info = NodeInfo.ask(endpoint)
        assertEquals(before.nodeVersion, info?.version)
        assertEquals(2, info?.inputProtocol)

        // A log connection: lines of text, and no answer.
        val logs = SecureLink.open(endpoint, TIMEOUT_MS)
        logs.getOutputStream().write("1\t2\t3\tNET\tconnected from the tests of the app\n".toByteArray())
        logs.getOutputStream().flush()
        logs.close()

        val standing = SecureLink.standing(endpoint)!!
        assertTrue(standing.paired)
        println("key exchange with the node: ${standing.keyExchange}")
        assertNotNull(standing.keyExchange)
    }
}
