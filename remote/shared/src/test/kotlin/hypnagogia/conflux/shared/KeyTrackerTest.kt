package hypnagogia.conflux.shared

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyTrackerTest {

    private val a = 30
    private val ctrl = 29
    private val f1 = 59

    /** The decision as three letters, for example "T F -" for taken, forwarded and no command. */
    private fun KeyTracker.key(
        scanCode: Int,
        pressed: Boolean,
        repeat: Boolean = false,
        capturing: Boolean = true,
        shortcut: Boolean = false,
    ): String {
        val decision = onKey(scanCode, pressed, repeat, capturing, shortcut)
        return listOf(
            if (decision.take) "T" else "-",
            if (decision.forward) "F" else "-",
            if (decision.command) "C" else "-",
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
    fun aShortcutIsACommandOnceAndReachesNoPc() {
        val tracker = KeyTracker()
        assertEquals("T - C", tracker.key(f1, pressed = true, shortcut = true))
        assertEquals("T - -", tracker.key(f1, pressed = true, repeat = true, shortcut = true))
        assertEquals("T - -", tracker.key(f1, pressed = false, shortcut = true))
    }

    @Test
    fun aShortcutDoesNothingWithoutCapture() {
        val tracker = KeyTracker()
        assertEquals("- - -", tracker.key(f1, pressed = true, capturing = false, shortcut = true))
        assertEquals("- - -", tracker.key(f1, pressed = false, capturing = false, shortcut = true))
    }

    @Test
    fun theKeyOfAShortcutReachesNoPcAfterTheModifiersWereLetGo() {
        val tracker = KeyTracker()
        assertEquals("T - C", tracker.key(f1, pressed = true, shortcut = true))
        // With Ctrl and Alt up, the key alone is no shortcut any more.
        assertEquals("T - -", tracker.key(f1, pressed = true, repeat = true, shortcut = false))
        assertEquals("T - -", tracker.key(f1, pressed = false, shortcut = false))
    }

    @Test
    fun theKeyOfAShortcutIsAnOrdinaryKeyWithoutTheModifiers() {
        val tracker = KeyTracker()
        assertEquals("T F -", tracker.key(f1, pressed = true))
        assertEquals("T F -", tracker.key(f1, pressed = false))

        // And again after it was used in a shortcut.
        assertEquals("T - C", tracker.key(f1, pressed = true, shortcut = true))
        assertEquals("T - -", tracker.key(f1, pressed = false, shortcut = true))
        assertEquals("T F -", tracker.key(f1, pressed = true))
        assertEquals("T F -", tracker.key(f1, pressed = false))
    }

    @Test
    fun aShortcutWorksAgainWhileTheModifiersStayDown() {
        val tracker = KeyTracker()
        assertEquals("T F -", tracker.key(ctrl, pressed = true))
        assertEquals("T - C", tracker.key(f1, pressed = true, shortcut = true))
        tracker.switched()
        assertEquals("T - -", tracker.key(f1, pressed = false, shortcut = true))

        // Ctrl was never let go, and the next press still switches.
        assertEquals("T - C", tracker.key(f1, pressed = true, shortcut = true))
        assertEquals("T - -", tracker.key(f1, pressed = false, shortcut = true))
    }

    @Test
    fun aKeyHeldDuringASwitchDoesNotReachTheNewPc() {
        val tracker = KeyTracker()
        assertEquals("T F -", tracker.key(ctrl, pressed = true))
        assertEquals("T - C", tracker.key(f1, pressed = true, shortcut = true))
        tracker.switched()

        // Its repeats and its release are kept from the phone and from the PC.
        assertEquals("T - -", tracker.key(ctrl, pressed = true, repeat = true))
        assertEquals("T - -", tracker.key(ctrl, pressed = false))
        assertEquals("T - -", tracker.key(f1, pressed = false, shortcut = true))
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
    fun withoutAStandInEveryKeyGoesUnderItsOwnCode() {
        assertEquals(a, KeyTracker.sentAs(a, standIn = 0))
        assertEquals(97, KeyTracker.sentAs(97, standIn = 0))
        assertEquals(125, KeyTracker.sentAs(125, standIn = 0))
        assertEquals(126, KeyTracker.sentAs(126, standIn = 0))
    }

    @Test
    fun theStandInGoesAsTheWindowsKeyAndTheWindowsKeysDoNotGo() {
        val rightCtrl = 97
        assertEquals(125, KeyTracker.sentAs(rightCtrl, standIn = rightCtrl))
        // The headset keeps these for its menu, so the PC must not see them.
        assertEquals(null, KeyTracker.sentAs(125, standIn = rightCtrl))
        assertEquals(null, KeyTracker.sentAs(126, standIn = rightCtrl))
        // Every other key is as before, the left Ctrl key included.
        assertEquals(ctrl, KeyTracker.sentAs(ctrl, standIn = rightCtrl))
        assertEquals(a, KeyTracker.sentAs(a, standIn = rightCtrl))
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
