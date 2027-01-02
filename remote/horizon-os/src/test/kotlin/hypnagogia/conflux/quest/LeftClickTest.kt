package hypnagogia.conflux.quest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeftClickTest {

    private val click = LeftClick()

    private fun press(used: Boolean) = click.isForPc(left = true, pressed = true) { used }

    private fun release() = click.isForPc(left = true, pressed = false) { error("asked at a release") }

    @Test
    fun aClickTheAppDoesNotUseGoesToThePc() {
        assertTrue(press(used = false))
        assertTrue(release())
    }

    @Test
    fun aClickTheAppUsesReachesNoPc() {
        assertFalse(press(used = true))
        assertFalse(release())
        // The next one does.
        assertTrue(press(used = false))
        assertTrue(release())
    }

    @Test
    fun anotherButtonIsNeverKept() {
        var asked = 0
        assertFalse(press(used = true))
        assertTrue(click.isForPc(left = false, pressed = true) { asked++; true })
        assertTrue(click.isForPc(left = false, pressed = false) { asked++; true })
        assertEquals(0, asked)
        assertFalse(release())
    }

    @Test
    fun aReleaseThatNeverCameCostsTheNextClickNothing() {
        assertFalse(press(used = true))
        assertTrue(press(used = false))
        assertTrue(release())
    }
}
