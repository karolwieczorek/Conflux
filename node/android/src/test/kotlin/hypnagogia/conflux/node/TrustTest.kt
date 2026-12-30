package hypnagogia.conflux.node

import hypnagogia.conflux.shared.Pairing
import java.io.File
import java.net.Socket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val CODE = "ABCDEFGH2345"

class TrustTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val node = ByteArray(32) { (32 + it).toByte() }
    private val device = ByteArray(32) { 7 }
    private val deviceHex = Pairing.hex(device)
    private var clockMs = 0L
    private lateinit var file: File
    private lateinit var trust: Trust

    @Before
    fun setUp() {
        file = File(folder.root, "paired-devices.txt")
        trust = load()
    }

    private fun load() = Trust(node, file) { clockMs }

    private fun proof(code: String = CODE, role: String = Pairing.ROLE_APP, app: ByteArray = device) =
        Pairing.proof(code, role, app, node)

    private fun tryPair(proof: ByteArray = proof(), now: Long = 0, from: String = "peer") =
        trust.tryPair(device, "Quest 3, Remote Horizon OS", proof, from, now)

    @Test
    fun makesCodesOfTwelveCharactersWithoutLookalikes() {
        val codes = List(200) { Trust.newCode() }
        assertEquals(200, codes.toSet().size)
        for (code in codes) {
            assertEquals(12, code.length)
            assertTrue(code, code.all { it in Trust.ALPHABET } && code.none { it in "0O1I" })
        }
        assertEquals(32, Trust.ALPHABET.toSet().size)
    }

    @Test
    fun pairsOnlyWithTheWindowOpenAndOneDeviceWithEach() {
        assertSame(Attempt.NotOpen, tryPair())
        assertSame(Standing.Unknown, trust.standing(deviceHex, 0))

        trust.openWindow(CODE)
        assertEquals("ABCD-EFGH-2345", trust.window()!!.code)
        val paired = tryPair(now = 1_000) as Attempt.Paired
        assertArrayEquals(proof(role = Pairing.ROLE_NODE), paired.proof)
        assertEquals(1_000 + Trust.PAIRING_LASTS_S, paired.endsAt)
        assertTrue(trust.standing(deviceHex, 1_000) is Standing.Paired)

        // The window closed with it, and the same code pairs nothing more.
        assertNull(trust.window())
        assertSame(Attempt.NotOpen, tryPair())
    }

    @Test
    fun closesTheWindowAfterFiveMinutes() {
        trust.openWindow(CODE)
        clockMs = Trust.WINDOW_LASTS_MS - 1
        assertEquals(1L, trust.window()!!.timeLeftMs)
        clockMs++
        assertNull(trust.window())
        assertSame(Attempt.NotOpen, tryPair())
    }

    @Test
    fun aNewWindowHasANewCode() {
        trust.openWindow()
        val first = trust.window()!!.code
        trust.openWindow()
        assertNotEquals(first, trust.window()!!.code)
    }

    @Test
    fun stopsACodeAfterThreeWrongTries() {
        trust.openWindow(CODE)
        val wrong = proof(code = "ZZZZZZZZZZZZ")
        for (left in listOf(2, 1, 0)) {
            assertEquals(left, (tryPair(wrong, from = "10.0.0.9:$left") as Attempt.WrongCode).triesLeft)
        }
        // Now even the right code pairs nothing, and the window says why.
        assertSame(Attempt.Stopped, tryPair())
        assertTrue(trust.window()!!.stopped)
        assertEquals("10.0.0.9:0", trust.window()!!.lastWrongFrom)

        // The user makes a new code, and that one works.
        trust.openWindow("NEWCODE23456")
        assertTrue(tryPair(proof(code = "NEWCODE23456")) is Attempt.Paired)
    }

    @Test
    fun refusesTheProofOfAnotherDeviceAndThatOfTheNode() {
        trust.openWindow(CODE)
        assertTrue(tryPair(proof(app = ByteArray(32) { 8 })) is Attempt.WrongCode)
        assertTrue(tryPair(proof(role = Pairing.ROLE_NODE)) is Attempt.WrongCode)
    }

    @Test
    fun endsAPairingAfterAWeekAndStartsANewOne() {
        val week = Trust.PAIRING_LASTS_S
        trust.openWindow(CODE)
        tryPair(now = 100)
        // A later connection does not make the week longer.
        trust.seen(deviceHex, 100 + week - 10)
        assertTrue(trust.standing(deviceHex, 100 + week - 1) is Standing.Paired)
        assertSame(Standing.Ended, trust.standing(deviceHex, 100 + week))

        trust.openWindow(CODE)
        tryPair(now = 100 + week)
        assertEquals(1, trust.devices.size)
        assertEquals(100 + 2 * week, (trust.standing(deviceHex, 100 + week) as Standing.Paired).endsAt)
    }

    @Test
    fun keepsTheDevicesAcrossStarts() {
        trust.openWindow(CODE)
        tryPair(now = 1_000)
        assertNull(trust.storeError)
        assertEquals(trust.devices, load().devices)
        assertEquals("Quest 3, Remote Horizon OS", load().devices.single().name)

        // The time of the last connection is stored too, but not each time.
        trust.seen(deviceHex, 1_010)
        assertEquals(1_000L, load().devices.single().lastSeen)
        trust.seen(deviceHex, 9_000)
        assertEquals(9_000L, load().devices.single().lastSeen)

        trust.remove(deviceHex)
        assertSame(Standing.Unknown, trust.standing(deviceHex, 1_000))
        assertTrue(load().devices.isEmpty())
    }

    @Test
    fun leavesOutADamagedLine() {
        trust.openWindow(CODE)
        tryPair()
        file.appendText("not a device\n")
        assertEquals(1, load().devices.size)
    }

    @Test
    fun keepsANameToOneShortLine() {
        assertEquals("Quest 3,RemoteHorizon", Trust.cleanName("  Quest 3,\tRemote\nHorizon "))
        assertEquals("unnamed device", Trust.cleanName("\t "))
        assertEquals(64, Trust.cleanName("x".repeat(200)).length)
    }

    @Test
    fun notesARefusalOnceAndCountsTheRest() {
        val gate = Gate(trust) { clockMs }
        assertTrue(gate.refuse("10.0.0.5", "it is not paired"))
        assertFalse(gate.refuse("10.0.0.5", "it is not paired"))
        // Another reason, or another address, is news.
        assertTrue(gate.refuse("10.0.0.5", "its pairing has ended"))
        assertTrue(gate.refuse("10.0.0.6", "it is not paired"))
        assertEquals(2, gate.refusals.first { it.from == "10.0.0.5" && it.reason == "it is not paired" }.count)
        // The same again belongs in the log after a minute.
        clockMs = 60_000
        assertTrue(gate.refuse("10.0.0.5", "it is not paired"))
        assertFalse(gate.refuse("10.0.0.5", "it is not paired"))
    }

    @Test
    fun takesNoConnectionOfADeviceThatWasJustRemoved() {
        val gate = Gate(trust) { clockMs }
        trust.openWindow(CODE)
        tryPair()
        val link = gate.link(deviceHex, Socket(), 0)
        assertNotNull(link)
        assertEquals(1, gate.remove(deviceHex))
        assertTrue(link!!.cut)
        assertNull(gate.link(deviceHex, Socket(), 0))
    }
}
