package hypnagogia.conflux.quest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CtrlTapTest {

    private val leftCtrl = 113
    private val rightCtrl = 114
    private val shift = 59
    private val c = 31

    private val tap = CtrlTap()

    private fun down(code: Int, atMs: Long, repeat: Boolean = false, held: Boolean = false, ctrl: Boolean = isCtrl(code)) =
        tap.onKey(code, pressed = true, repeat = repeat, ctrl = ctrl, held = held, atMs = atMs)

    private fun up(code: Int, atMs: Long, held: Boolean = false, ctrl: Boolean = isCtrl(code)) =
        tap.onKey(code, pressed = false, repeat = false, ctrl = ctrl, held = held, atMs = atMs)

    private fun isCtrl(code: Int) = code == leftCtrl || code == rightCtrl

    @Test
    fun eitherCtrlAloneIsATap() {
        assertNull(down(leftCtrl, 0))
        assertEquals(90L, up(leftCtrl, 90))
        assertNull(down(rightCtrl, 500))
        assertEquals(120L, up(rightCtrl, 620))
    }

    @Test
    fun aCtrlHeldForLongIsNoTap() {
        down(leftCtrl, 0)
        // The keyboard repeats a key that is held.
        assertNull(down(leftCtrl, 250, repeat = true))
        assertEquals(300L, up(leftCtrl, 300))

        down(leftCtrl, 1_000)
        assertNull(up(leftCtrl, 1_301))
    }

    @Test
    fun theCtrlOfAShortcutIsNoTap() {
        down(leftCtrl, 0)
        assertNull(down(c, 50))
        assertNull(up(c, 90))
        assertNull(up(leftCtrl, 120))

        // The letter comes up after Ctrl.
        down(leftCtrl, 1_000)
        down(c, 1_050)
        assertNull(up(leftCtrl, 1_100))
        assertNull(up(c, 1_120))

        // And the next Ctrl alone is a tap again.
        down(leftCtrl, 2_000)
        assertEquals(80L, up(leftCtrl, 2_080))
    }

    @Test
    fun aCtrlPressedWhileAnotherKeyIsDownIsNoTap() {
        down(shift, 0)
        down(leftCtrl, 50)
        assertNull(up(leftCtrl, 100))
        assertNull(up(shift, 150))

        // A letter that is held, whose repeats stop when Ctrl goes down.
        down(c, 1_000)
        down(c, 1_400, repeat = true)
        down(leftCtrl, 1_450)
        assertNull(up(leftCtrl, 1_500))
        up(c, 1_600)
    }

    @Test
    fun bothCtrlKeysTogetherAreNoTap() {
        down(leftCtrl, 0)
        down(rightCtrl, 50)
        assertNull(up(leftCtrl, 100))
        assertNull(up(rightCtrl, 150))
    }

    @Test
    fun aCtrlUsedWithTheMouseIsNoTap() {
        down(leftCtrl, 0)
        tap.onMouse()
        assertNull(up(leftCtrl, 100))

        // A button that was down before, as in a drag.
        down(leftCtrl, 1_000, held = true)
        assertNull(up(leftCtrl, 1_100, held = true))

        down(leftCtrl, 2_000)
        assertEquals(100L, up(leftCtrl, 2_100))
    }

    @Test
    fun aKeyThatDoesNotCountIsNoTap() {
        // Right Ctrl while it stands in for the Windows key.
        down(rightCtrl, 0, ctrl = false)
        assertNull(up(rightCtrl, 100, ctrl = false))
        // It is another key for the left one.
        down(leftCtrl, 1_000)
        down(rightCtrl, 1_050, ctrl = false)
        up(rightCtrl, 1_100, ctrl = false)
        assertNull(up(leftCtrl, 1_150))
    }

    @Test
    fun aReleaseWithoutItsPressIsNoTap() {
        assertNull(up(leftCtrl, 100))
    }

    @Test
    fun aKeyWhoseReleaseWentUnseenDoesNotStayDown() {
        down(shift, 0)
        down(leftCtrl, 100)
        tap.forget()
        assertNull(up(leftCtrl, 150))
        down(leftCtrl, 1_000)
        assertEquals(50L, up(leftCtrl, 1_050))
    }
}
