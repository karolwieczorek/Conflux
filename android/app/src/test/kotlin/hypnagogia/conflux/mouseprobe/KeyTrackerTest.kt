package hypnagogia.conflux.mouseprobe

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyTrackerTest {

    private val a = 30
    private val ctrl = 29
    private val scrollLock = 70

    /** The decision as three letters, for example "T F -" for taken, forwarded and no switch. */
    private fun KeyTracker.key(
        scanCode: Int,
        pressed: Boolean,
        repeat: Boolean = false,
        capturing: Boolean = true,
        switchKey: Boolean = false,
    ): String {
        val decision = onKey(scanCode, pressed, repeat, capturing, switchKey)
        return listOf(
            if (decision.take) "T" else "-",
            if (decision.forward) "F" else "-",
            if (decision.switch) "S" else "-",
        ).joinToString(" ")
    }

    @Test
    fun forwardsAKeyWhileCapturing() {
        val tracker = KeyTracker()
        assertEquals("T F -", tracker.key(a, pressed = true))
        assertEquals("T F -", tracker.key(a, pressed = true, repeat = true))
        assertEquals("T F -", tracker.key(a, pressed = false))
    }

    @Test
    fun leavesAKeyToThePhoneWithoutCapture() {
        val tracker = KeyTracker()
        assertEquals("- - -", tracker.key(a, pressed = true, capturing = false))
        assertEquals("- - -", tracker.key(a, pressed = false, capturing = false))
    }

    @Test
    fun takesTheReleaseOfAKeyPressedBeforeCaptureEnded() {
        val tracker = KeyTracker()
        assertEquals("T F -", tracker.key(a, pressed = true))
        assertEquals("T F -", tracker.key(a, pressed = false, capturing = false))
    }

    @Test
    fun leavesTheReleaseOfAKeyPressedBeforeCaptureStarted() {
        val tracker = KeyTracker()
        assertEquals("- - -", tracker.key(a, pressed = true, capturing = false))
        assertEquals("- - -", tracker.key(a, pressed = false))
    }

    @Test
    fun theSwitchKeyAsksForASwitchOnceAndReachesNoPc() {
        val tracker = KeyTracker()
        assertEquals("T - S", tracker.key(scrollLock, pressed = true, switchKey = true))
        assertEquals("T - -", tracker.key(scrollLock, pressed = true, repeat = true, switchKey = true))
        assertEquals("T - -", tracker.key(scrollLock, pressed = false, switchKey = true))
    }

    @Test
    fun theSwitchKeyDoesNothingWithoutCapture() {
        val tracker = KeyTracker()
        assertEquals("- - -", tracker.key(scrollLock, pressed = true, capturing = false, switchKey = true))
        assertEquals("- - -", tracker.key(scrollLock, pressed = false, capturing = false, switchKey = true))
    }

    @Test
    fun aKeyHeldDuringASwitchDoesNotReachTheNewPc() {
        val tracker = KeyTracker()
        assertEquals("T F -", tracker.key(ctrl, pressed = true))
        assertEquals("T - S", tracker.key(scrollLock, pressed = true, switchKey = true))
        tracker.switched()

        // Its repeats and its release are kept from the phone and from the PC.
        assertEquals("T - -", tracker.key(ctrl, pressed = true, repeat = true))
        assertEquals("T - -", tracker.key(ctrl, pressed = false))
        assertEquals("T - -", tracker.key(scrollLock, pressed = false, switchKey = true))
    }

    @Test
    fun aKeyPressedAfterASwitchReachesTheNewPc() {
        val tracker = KeyTracker()
        assertEquals("T F -", tracker.key(ctrl, pressed = true))
        tracker.switched()
        assertEquals("T - -", tracker.key(ctrl, pressed = false))

        assertEquals("T F -", tracker.key(ctrl, pressed = true))
        assertEquals("T F -", tracker.key(a, pressed = true))
        assertEquals("T F -", tracker.key(a, pressed = false))
        assertEquals("T F -", tracker.key(ctrl, pressed = false))
    }

    @Test
    fun aNewPressOfAKeyWhoseReleaseWasMissedIsForwarded() {
        val tracker = KeyTracker()
        assertEquals("T F -", tracker.key(a, pressed = true))
        tracker.switched()
        // No release arrives, for example because the keyboard was unplugged.
        assertEquals("T F -", tracker.key(a, pressed = true))
    }

    @Test
    fun parsesSeveralAddresses() {
        val one = RemoteLog.Endpoint("192.168.1.10", 47800)
        val two = RemoteLog.Endpoint("pc2", 47811)
        assertEquals(listOf(one), RemoteLog.parseEndpoints("192.168.1.10"))
        assertEquals(listOf(one, two), RemoteLog.parseEndpoints(" 192.168.1.10  pc2:47811 "))
        assertEquals(listOf(one, two), RemoteLog.parseEndpoints("192.168.1.10,pc2:47811"))
        assertEquals(listOf(one), RemoteLog.parseEndpoints("192.168.1.10 192.168.1.10:47800"))
        assertEquals(null, RemoteLog.parseEndpoints(""))
        assertEquals(null, RemoteLog.parseEndpoints("192.168.1.10 pc2:port"))
    }
}
