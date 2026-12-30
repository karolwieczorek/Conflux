package hypnagogia.conflux.node

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerTest {
    private val played = ArrayList<Stroke>()
    private var takes = true
    private val finger = Finger {
        played += it
        takes
    }

    /** Plays everything that waits, as Android does one piece after the other, and returns it. */
    private fun rest(): List<Stroke> {
        var count = -1
        while (count != played.size) {
            count = played.size
            finger.played()
        }
        return played.toList().also { played.clear() }
    }

    private fun down(x: Int, y: Int) = Stroke(x, y, x, y, 1, begins = true)
    private fun up(x: Int, y: Int) = Stroke(x, y, x, y, 1, ends = true)
    private fun line(fromX: Int, fromY: Int, toX: Int, toY: Int, ms: Long = 10) = Stroke(fromX, fromY, toX, toY, ms)

    @Test
    fun tapsAlsoWhenThePressAndTheReleaseComeAtOnce() {
        finger.down(5, 6)
        finger.up()
        // The second piece waits for the end of the first.
        assertEquals(listOf(down(5, 6)), played)
        assertEquals(listOf(down(5, 6), up(5, 6)), rest())

        finger.down(5, 6)
        finger.up()
        finger.down(5, 6)
        finger.up()
        assertEquals(listOf(down(5, 6), up(5, 6), down(5, 6), up(5, 6)), rest())
    }

    @Test
    fun mergesTheMovementThatWaits() {
        finger.down(0, 0)
        for (x in 1..50) finger.move(x, x * 2)
        finger.played()
        assertEquals(listOf(down(0, 0), line(0, 0, 50, 100)), played)
        // More comes while that is played, and then the release.
        finger.move(60, 100)
        finger.move(70, 100)
        finger.up()
        assertEquals(listOf(down(0, 0), line(0, 0, 50, 100), line(50, 100, 70, 100), up(70, 100)), rest())
    }

    @Test
    fun staysDownWhileNothingMoves() {
        finger.down(3, 3)
        assertEquals(listOf(down(3, 3)), rest())
        finger.move(3, 3)
        assertTrue(rest().isEmpty())
        assertTrue(finger.isDown)
        finger.up()
        assertEquals(listOf(up(3, 3)), rest())
        // Nothing moves and nothing goes up without a finger.
        finger.move(9, 9)
        finger.up()
        assertTrue(rest().isEmpty())
    }

    @Test
    fun givesUpATouchThatAndroidTookAndGoesOnWithTheNext() {
        finger.down(0, 0)
        finger.played()
        finger.move(10, 0)
        finger.move(20, 0)
        finger.taken()
        assertFalse(finger.isDown)
        // The rest of that drag does nothing.
        finger.move(30, 0)
        finger.up()
        played.clear()
        assertTrue(rest().isEmpty())

        // A touch that waited already is still played.
        finger.down(1, 1)
        finger.up()
        finger.down(2, 2)
        finger.taken()
        assertTrue(finger.isDown)
        finger.up()
        assertEquals(listOf(down(1, 1), down(2, 2), up(2, 2)), rest())
    }

    @Test
    fun doesNotWaitForATouchThatAndroidDidNotTake() {
        takes = false
        finger.down(1, 1)
        finger.up()
        assertFalse(finger.isDown)
        takes = true
        played.clear()
        finger.down(2, 2)
        finger.up()
        assertEquals(listOf(down(2, 2), up(2, 2)), rest())
    }

    @Test
    fun theWheelPushesTheContentAndStopsIt() {
        val wheel = Wheel(finger, stepPx = 100f)
        // Towards the user, twice: what is further down comes up, so the finger goes up.
        wheel.turn(-120, 0, 500, 1000, 1080, 2400)
        finger.played()
        wheel.turn(-120, 0, 500, 1000, 1080, 2400)
        wheel.lift()
        assertFalse(wheel.turning)
        assertEquals(
            listOf(
                down(500, 1000), line(500, 1000, 500, 900, 40), line(500, 900, 500, 800, 40),
                Stroke(500, 800, 500, 800, 60), up(500, 800),
            ),
            rest(),
        )
        // To the right, by a wheel that reports less than a step.
        wheel.turn(0, 60, 500, 1000, 1080, 2400)
        wheel.lift()
        assertEquals(line(500, 1000, 450, 1000, 40), rest()[1])
    }

    @Test
    fun theWheelPutsTheFingerDownAnewAtTheEdge() {
        val wheel = Wheel(finger, stepPx = 100f)
        // The pointer is at the very bottom, and the finger has to go down.
        wheel.turn(120, 0, 500, 2399, 1080, 2400)
        assertEquals(listOf(down(500, 2180), line(500, 2180, 500, 2280, 40)), rest())
        wheel.turn(120, 0, 500, 2399, 1080, 2400)
        assertEquals(
            listOf(
                Stroke(500, 2280, 500, 2280, 60), up(500, 2280), down(500, 2180), line(500, 2180, 500, 2280, 40),
            ),
            rest(),
        )
        // A push larger than the screen stays on it.
        wheel.lift()
        rest()
        wheel.turn(120 * 100, 0, 0, 0, 1080, 2400)
        assertTrue(rest().all { it.toY in 0..2399 && it.toX in 0..1079 })
    }
}

class KeyLayoutTest {
    private val layout = KeyLayout()

    private fun press(code: Int) = layout.key(code, true)
    private fun release(code: Int) = layout.key(code, false)

    /** What the keys type one after the other, each pressed and released. */
    private fun type(vararg codes: Int) = codes.joinToString("") { code ->
        val text = (press(code) as? KeyAction.Text)?.text ?: "?"
        assertNull(release(code))
        text
    }

    private fun <T> with(vararg modifiers: Int, work: () -> T): T {
        for (code in modifiers) assertNull(press(code))
        return work().also { for (code in modifiers) release(code) }
    }

    @Test
    fun typesTheRowsOfAKeyboard() {
        assertEquals("1234567890-=", type(*(2..13).toList().toIntArray()))
        assertEquals("qwertyuiop[]", type(*(16..27).toList().toIntArray()))
        assertEquals("asdfghjkl;'`", type(*(30..41).toList().toIntArray()))
        assertEquals("\\zxcvbnm,./", type(*(43..53).toList().toIntArray()))
        assertEquals(" 789-456+1230.*/", type(57, *(71..83).toList().toIntArray(), 55, 98))
        assertEquals("!@#$%^&*()_+", with(42) { type(*(2..13).toList().toIntArray()) })
        assertEquals("QWERTYUIOP{}", with(54) { type(*(16..27).toList().toIntArray()) })
        assertEquals("ASDFGHJKL:\"~", with(42) { type(*(30..41).toList().toIntArray()) })
        assertEquals("|ZXCVBNM<>?", with(42) { type(*(43..53).toList().toIntArray()) })
    }

    @Test
    fun typesPolishLetters() {
        val letters = intArrayOf(30, 46, 18, 38, 49, 24, 31, 45, 44)
        assertEquals("ąćęłńóśźż", with(100) { type(*letters) })
        assertEquals("ĄĆĘŁŃÓŚŹŻ", with(100, 42) { type(*letters) })
        // A letter without one types nothing with the right Alt key.
        assertNull(with(100) { press(16) })
    }

    @Test
    fun capsLockTurnsLettersAndNothingElse() {
        press(58)
        // The auto-repeat of a held Caps Lock does not switch it back.
        press(58)
        release(58)
        assertEquals("A1", type(30, 2))
        assertEquals("a!", with(42) { type(30, 2) })
        assertEquals("Ą", with(100) { type(30) })
        press(58)
        release(58)
        assertEquals("a", type(30))
    }

    @Test
    fun hasTheKeysThatTypeNothing() {
        assertEquals(KeyAction.Press(KeyEvent.KEYCODE_DEL), press(14))
        assertEquals("the auto-repeat", KeyAction.Press(KeyEvent.KEYCODE_DEL), press(14))
        release(14)
        assertEquals(KeyAction.Press(KeyEvent.KEYCODE_ENTER), press(28))
        assertEquals(KeyAction.Press(KeyEvent.KEYCODE_DPAD_LEFT, shift = true), with(42) { press(105) })
        assertEquals(KeyAction.Press(KeyEvent.KEYCODE_DPAD_RIGHT, ctrl = true), with(29) { press(106) })
        // Copy, and redo.
        assertEquals(KeyAction.Press(KeyEvent.KEYCODE_C, ctrl = true), with(29) { press(46) })
        assertEquals(KeyAction.Press(KeyEvent.KEYCODE_Z, shift = true, ctrl = true), with(97, 42) { press(44) })
        assertNull(with(29) { press(2) })
        assertNull("a key this node does not know", press(183))
    }

    @Test
    fun hasTheFewShortcutsOfThePhone() {
        assertEquals(KeyAction.Back, press(1))
        assertNull(press(1))
        release(1)
        assertEquals(KeyAction.Recents, with(56) { press(15) })
        release(15)
        assertEquals(KeyAction.Press(KeyEvent.KEYCODE_TAB), press(15))
        release(15)

        // The Windows key alone goes home, and only when it comes up.
        assertNull(press(125))
        assertNull(press(125))
        assertEquals(KeyAction.Home, release(125))
        press(125)
        assertNull(press(30))
        release(30)
        assertNull(release(125))
        assertEquals("a", type(30))
    }
}
