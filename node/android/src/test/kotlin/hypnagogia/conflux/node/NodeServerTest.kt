package hypnagogia.conflux.node

import hypnagogia.conflux.shared.Identity
import hypnagogia.conflux.shared.InputProtocol
import hypnagogia.conflux.shared.InputQueue
import hypnagogia.conflux.shared.NodeInfo
import hypnagogia.conflux.shared.NotPairedException
import hypnagogia.conflux.shared.PairedNodes
import hypnagogia.conflux.shared.Pairing
import hypnagogia.conflux.shared.RemoteLog
import hypnagogia.conflux.shared.SecureLink
import hypnagogia.conflux.shared.SingleKeyManager
import hypnagogia.conflux.shared.VideoProtocol
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val STORE_PASSWORD = "conflux-test"
private const val CODE = "ABCDEFGH2345"
private const val TIMEOUT_MS = 3_000

/** A key in a file of the tests, in place of the key store of Android. */
private class TestIdentity(name: String) : Identity {
    override val keyManagers: Array<KeyManager>
    override val certificate: ByteArray

    init {
        val store = KeyStore.getInstance("PKCS12")
        NodeServerTest::class.java.getResourceAsStream("/$name.p12").use { store.load(it, STORE_PASSWORD.toCharArray()) }
        val named = store.getCertificate("conflux") as X509Certificate
        certificate = named.encoded
        keyManagers = arrayOf(
            SingleKeyManager(store.getKey("conflux", STORE_PASSWORD.toCharArray()) as PrivateKey, arrayOf(named)),
        )
    }
}

/** Notes what the input does, in place of the accessibility service. */
private class FakePhone : InputTarget {
    val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
    override fun move(dx: Int, dy: Int) { seen += "move $dx $dy" }
    override fun button(button: Int, pressed: Boolean) { seen += "button $button $pressed" }
    override fun scroll(vertical: Int, horizontal: Int) { seen += "scroll $vertical $horizontal" }
    override fun key(code: Int, pressed: Boolean) { seen += "key $code $pressed" }
    override fun rest() { seen += "rest" }
}

private class MemoryNodes : PairedNodes {
    val ends = ConcurrentHashMap<String, Long>()
    override fun endOf(fingerprint: String): Long? = ends[fingerprint]
    override fun put(fingerprint: String, endsAt: Long) {
        ends[fingerprint] = endsAt
    }

    override fun remove(fingerprint: String) {
        ends.remove(fingerprint)
    }
}

/** The server of the node against the client of the remotes, [SecureLink]. */
class NodeServerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val device = TestIdentity("test-device")
    private val deviceHex = Pairing.hex(Pairing.fingerprint(device.certificate))
    private val identity = TestIdentity("test-node")
    private val nodes = MemoryNodes()
    private val source = FakeSource()
    private val feed = ImageFeed(source)
    private val phone = FakePhone()
    @Volatile private var target: InputTarget? = phone
    private lateinit var log: File
    private lateinit var trust: Trust
    private lateinit var gate: Gate
    private lateinit var server: NodeServer
    private lateinit var endpoint: RemoteLog.Endpoint

    @Before
    fun setUp() {
        log = File(folder.root, "log.txt")
        NodeLog.open(log)
        start()
    }

    @After
    fun tearDown() = server.stop()

    /** Starts the node, with this device paired at [pairedAt] when that is given. */
    private fun start(pairedAt: Long? = null) {
        val devices = File(folder.root, "devices.txt")
        if (pairedAt != null) devices.writeText("$deviceHex\t$pairedAt\t$pairedAt\tTest phone\n")
        val fingerprint = Pairing.fingerprint(identity.certificate)
        if (pairedAt != null) nodes.put(Pairing.hex(fingerprint), pairedAt)
        val clock = { System.nanoTime() / 1_000_000 }
        trust = Trust(fingerprint, devices, clock)
        gate = Gate(trust, clock)
        server = NodeServer(
            identity, gate, "0.2.4", "input=2 image=2",
            mapOf(InputChannel.MAGIC to InputChannel { target }::serve, ImageProtocol.MAGIC to ImageChannel(feed)::serve),
        )
        server.start(0)
        endpoint = RemoteLog.Endpoint("127.0.0.1", server.port)
        restartRemote()
    }

    private fun restartWith(pairedAt: Long) {
        server.stop()
        start(pairedAt)
    }

    /** What the remote remembers about its last connections is gone, its pairings are not. */
    private fun restartRemote() = SecureLink.init(device, nodes, "0.2.8", "test", "Test phone, test app")

    private fun open(): Socket = SecureLink.open(endpoint, TIMEOUT_MS).apply { soTimeout = TIMEOUT_MS }

    private fun notPaired(): String? {
        try {
            open().close()
        } catch (e: NotPairedException) {
            return e.message
        }
        fail("the connection was opened")
        return null
    }

    private fun pair() {
        trust.openWindow(CODE)
        assertTrue(SecureLink.pair(endpoint, CODE, TIMEOUT_MS) is SecureLink.PairResult.Paired)
    }

    private fun now() = System.currentTimeMillis() / 1_000

    /** Whether the node ends the connection within [ms]. */
    private fun ends(socket: Socket, ms: Int): Boolean {
        socket.soTimeout = ms
        return try {
            socket.getInputStream().read() < 0
        } catch (_: java.net.SocketTimeoutException) {
            false
        } catch (_: IOException) {
            true
        }
    }

    private fun waitFor(what: String, met: () -> Boolean) {
        val limit = System.nanoTime() + TIMEOUT_MS * 1_000_000L
        while (!met()) {
            if (System.nanoTime() > limit) fail("waited in vain for $what, the log is:\n${log.readText()}")
            Thread.sleep(10)
        }
    }

    @Test
    fun pairsWithTheCodeAndLetsTheDeviceInAfterwards() {
        assertEquals("not paired with this PC", notPaired())
        assertFalse(SecureLink.standing(endpoint)!!.pairingOpen)

        trust.openWindow(CODE)
        restartRemote()
        notPaired()
        assertTrue(SecureLink.standing(endpoint)!!.pairingOpen)

        val result = SecureLink.pair(endpoint, "abcd-efgh-2345", TIMEOUT_MS)
        assertTrue(result.toString(), result is SecureLink.PairResult.Paired)
        val left = (result as SecureLink.PairResult.Paired).endsAt - now()
        assertTrue("$left", left in Trust.PAIRING_LASTS_S - 5..Trust.PAIRING_LASTS_S)
        assertEquals("Test phone, test app", trust.devices.single().name)

        // Every connection shows both certificates anew, so several in a row
        // are several whole handshakes.
        repeat(3) { open().close() }
        val standing = SecureLink.standing(endpoint)!!
        assertTrue(standing.paired)
        assertEquals("0.2.4", standing.nodeVersion)
        assertNull(standing.keyExchange)

        val info = NodeInfo.ask(endpoint)!!
        assertEquals("0.2.4", info.version)
        assertEquals(2, info.inputProtocol)
        assertEquals(2, info.imageProtocol)
        assertNull(info.audioProtocol)

        val written = log.readText()
        assertTrue(written, "paired a device from 127.0.0.1" in written)
        assertFalse(written, CODE in written || "ABCD-EFGH-2345" in written)
    }

    @Test
    fun saysWhyACodeDidNotPair() {
        assertTrue(SecureLink.pair(endpoint, CODE, TIMEOUT_MS) is SecureLink.PairResult.NotOpen)
        trust.openWindow(CODE)
        for (left in listOf(2, 1, 0)) {
            val wrong = SecureLink.pair(endpoint, "ZZZZ-ZZZZ-ZZZZ", TIMEOUT_MS)
            assertEquals(left, (wrong as SecureLink.PairResult.WrongCode).triesLeft)
        }
        assertTrue(SecureLink.pair(endpoint, CODE, TIMEOUT_MS) is SecureLink.PairResult.Stopped)
        assertTrue(trust.devices.isEmpty())
    }

    @Test
    fun turnsAwayADeviceWhoseWeekIsOver() {
        restartWith(pairedAt = now() - Trust.PAIRING_LASTS_S - 1)
        assertEquals("the pairing with this PC has ended", notPaired())
    }

    @Test
    fun endsAnOpenConnectionWhenTheWeekIsOver() {
        restartWith(pairedAt = now() - Trust.PAIRING_LASTS_S + 2)
        val logs = open()
        logs.getOutputStream().write("1\t2\t3\tNET\tfirst\n".toByteArray())
        waitFor("the first line") { "first" in log.readText() }
        assertTrue("the connection is still open", ends(logs, 5_000))
        waitFor("the reason") { "has ended after a week: closed 1" in log.readText() }
    }

    @Test
    fun endsTheConnectionsOfARemovedDevice() {
        pair()
        val input = open()
        input.getOutputStream().write(InputProtocol.handshake())
        val logs = open()
        logs.getOutputStream().write("1\t2\t3\tNET\tbefore\n".toByteArray())
        waitFor("both connections") { gate.linksOf(deviceHex) == 2 && "before" in log.readText() }

        assertEquals(2, gate.remove(deviceHex))
        assertTrue(ends(input, TIMEOUT_MS))
        // Nothing that still arrives is used.
        try {
            logs.getOutputStream().write("2\t2\t3\tNET\tafter\n".toByteArray())
        } catch (_: IOException) {
        }
        assertTrue(ends(logs, TIMEOUT_MS))
        assertFalse("after" in log.readText())
        assertEquals("this PC no longer has this device as paired", notPaired())
    }

    @Test
    fun answersPingsAndEndsASilentInputConnection() {
        pair()
        val input = open()
        val out = input.getOutputStream()
        out.write(InputProtocol.handshake())
        // With the input turned off on the phone the connection works all the same.
        target = null
        out.write(byteArrayOf(1, 1, 0, 2, 0, 2, 1, 1, 2, 1, 0, 5, 0x34, 0x12))
        assertArrayEquals(byteArrayOf(5, 0x34, 0x12), input.getInputStream().readNBytes(3))
        assertTrue(phone.seen.isEmpty())
        assertTrue("the silent connection is still open", ends(input, 4_000))
        // What was pressed is nobody's business: the log says only that the
        // connection came and went.
        waitFor("the end in the log") { log.readLines().count { "\tINPUT\t" in it } == 2 }
    }

    @Test
    fun handsTheInputToThePhoneAndReleasesWhatWasHeld() {
        pair()
        val input = open()
        val queue = InputQueue()
        queue.move(-3, 700)
        queue.button(1, true)
        queue.scroll(120, -240)
        queue.key(300, true)
        queue.key(300, true)
        input.getOutputStream().write(InputProtocol.handshake() + queue.drain())
        // A press of a button that is down, and releases of what is not, change nothing.
        input.getOutputStream().write(byteArrayOf(2, 1, 1, 2, 2, 0, 6, 9, 0, 0))
        val pressed = listOf("move -3 700", "button 1 true", "scroll 120 -240", "key 300 true", "key 300 true")
        waitFor("the input") { phone.seen.toList() == pressed }

        input.getOutputStream().write(byteArrayOf(4))
        val released = pressed + listOf("button 1 false", "key 300 false", "rest")
        waitFor("the release") { phone.seen.toList() == released }

        // The remote goes away with a button down.
        input.getOutputStream().write(byteArrayOf(2, 1, 1))
        waitFor("the button") { phone.seen.last() == "button 1 true" }
        input.close()
        waitFor("the release at the end") { phone.seen.takeLast(2) == listOf("button 1 false", "rest") }
        waitFor("the end in the log") { "released 1 buttons and keys" in log.readText() }
        // Two lines, that it came and that it went, and none about a key.
        assertEquals(2, log.readLines().count { "\tINPUT\t" in it })
    }

    @Test
    fun releasesWhatARemoteHoldsWhenItFallsSilent() {
        pair()
        val input = open()
        input.getOutputStream().write(InputProtocol.handshake() + byteArrayOf(2, 1, 1))
        waitFor("the button") { phone.seen.toList() == listOf("button 1 true") }
        Thread.sleep(1_500)
        assertEquals(1, phone.seen.size)
        waitFor("the release") { phone.seen.toList() == listOf("button 1 true", "button 1 false", "rest") }
    }

    private fun watch(fps: Int = 0): DataInputStream {
        val image = open()
        image.getOutputStream().write(VideoProtocol.request(monitor = 0, fps = fps, bitrateKbps = 0))
        return DataInputStream(image.getInputStream())
    }

    /** Reads up to the next message that is no keep-alive, and returns its type. */
    private fun nextType(image: DataInputStream): Int {
        while (true) {
            val type = image.readUnsignedByte()
            if (type != VideoProtocol.KEEP_ALIVE) return type
        }
    }

    private fun begins(image: DataInputStream, width: Int, height: Int) {
        assertEquals(VideoProtocol.MONITORS, nextType(image))
        assertArrayEquals(ImageProtocol.monitors(width, height).drop(1).toByteArray(), image.readNBytes(7))
        assertEquals(VideoProtocol.CONFIG, nextType(image))
        assertArrayEquals(byteArrayOf(1, 2, 0, 0, 0, 0x67, 0x68), image.readNBytes(7))
    }

    @Test
    fun sendsTheImageAndANewStreamWhenThePhoneIsTurned() {
        pair()
        val image = watch(fps = 30)
        waitFor("the encoder") { source.asked.toList() == listOf("encode 30 12000") }
        // The remote gives up after three silent seconds, so something comes before the first picture.
        assertEquals(VideoProtocol.KEEP_ALIVE, image.readUnsignedByte())

        feed.begin(1080, 2400, byteArrayOf(0x67, 0x68))
        feed.picture(picture(true, 7, 8, 9))
        begins(image, 1080, 2400)
        assertEquals(VideoProtocol.FRAME, nextType(image))
        assertArrayEquals(byteArrayOf(1, 4, 3, 2, 1, 3, 0, 0, 0, 7, 8, 9), image.readNBytes(12))

        feed.begin(2400, 1080, byteArrayOf(0x67, 0x68))
        begins(image, 2400, 1080)

        image.close()
        waitFor("the rest") { source.asked.last() == "rest" }
        assertEquals(0, feed.watching)
    }

    @Test
    fun tellsTheRemoteWhyThereIsNoImage() {
        pair()
        source.refusal = "not approved"
        repeat(3) {
            val image = watch()
            assertEquals(VideoProtocol.ERROR, nextType(image))
            assertArrayEquals(ImageProtocol.error("not approved").drop(1).toByteArray(), image.readAllBytes())
        }
        waitFor("the refusal in the log") { "not approved" in log.readText() }
        assertEquals(1, log.readLines().count { "not approved" in it })

        // The capture ends while a remote watches.
        source.refusal = null
        val image = watch()
        waitFor("the encoder") { source.asked.isNotEmpty() }
        feed.begin(1080, 2400, byteArrayOf(0x67, 0x68))
        begins(image, 1080, 2400)
        feed.end("the phone was locked")
        assertEquals(VideoProtocol.ERROR, nextType(image))
        assertArrayEquals(ImageProtocol.error("the phone was locked").drop(1).toByteArray(), image.readAllBytes())
    }

    /** What a program does that does not care for the "no" of the node. */
    @Test
    fun takesNothingButPairingFromAStranger() {
        for (kind in listOf("CFXI", "CFXQ", "CFXV", "1\t2\t")) {
            val socket = rawClient()
            socket.outputStream.write("app=9 client=x\n".toByteArray())
            val line = NodeServer.readLine(socket.inputStream)
            assertEquals("receiver=0.2.4 paired=0 reason=unknown pairing=closed", line)
            socket.outputStream.write((kind + "\u0002\n").toByteArray())
            assertTrue(kind, ends(socket, TIMEOUT_MS))
        }
        val refusal = gate.refusals.single()
        assertEquals("127.0.0.1", refusal.from)
        assertEquals("it is not paired", refusal.reason)
        assertEquals(4, refusal.count)
        assertEquals(1, log.readLines().count { "refused" in it })
    }

    @Test
    fun refusesAConnectionWithoutTls() {
        Socket("127.0.0.1", server.port).use {
            it.getOutputStream().write("CFXI\u0002 and more than a record has".toByteArray())
            assertTrue(readsNoAnswer(it))
        }
        waitFor("the refusal") { gate.refusals.any { "TLS" in it.reason } }
    }

    private fun readsNoAnswer(socket: Socket): Boolean {
        socket.soTimeout = TIMEOUT_MS
        return try {
            "receiver" !in String(socket.getInputStream().readAllBytes(), Charsets.ISO_8859_1)
        } catch (_: IOException) {
            true
        }
    }

    private fun rawClient(): SSLSocket {
        val anyone = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLSv1.3").apply { init(device.keyManagers, arrayOf(anyone), null) }
        return (context.socketFactory.createSocket("127.0.0.1", server.port) as SSLSocket).apply { startHandshake() }
    }
}
