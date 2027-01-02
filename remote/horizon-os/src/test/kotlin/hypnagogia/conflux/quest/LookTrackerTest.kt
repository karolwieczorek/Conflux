package hypnagogia.conflux.quest

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The panels of these tests stand next to each other, one metre ahead. The
 * head looks straight ahead and moves sideways, so a look is given as the
 * place it meets, in metres to the right.
 */
class LookTrackerTest {

    private val tracker = LookTracker()

    /** Two screens of PC 1, one of PC 2 right next to them, and one more of PC 2. */
    private val left = panel("left", 1, 0f)
    private val middle = panel("middle", 1, 1f)
    private val right = panel("right", 2, 2f)
    private val far = panel("far", 2, 3f)
    private val panels = listOf(left, middle, right, far)

    private fun panel(name: String, pc: Int?, x: Float, distance: Float = 1f, width: Float = 1f) =
        LookPanel(name, pc, Pose(Vector3(x, 0f, distance), Quaternion(1f, 0f, 0f, 0f)), PanelSize(width, 0.6f))

    private fun look(
        x: Float,
        atMs: Long,
        active: Int? = 1,
        held: Boolean = false,
        panels: List<LookPanel> = this.panels,
    ) = tracker.take(LookRay(Vector3(x, 0f, 0f), Vector3(0f, 0f, 1f)), panels, active, held, atMs)

    private fun target() = tracker.target?.panel?.name

    private fun on() = tracker.hit?.panel?.name

    @Test
    fun aPcBecomesTheTargetAfterAMoment() {
        look(2f, atMs = 1_000)
        assertEquals("right", on())
        assertNull(target())
        look(2.1f, atMs = 1_200)
        assertNull(target())
        look(2.2f, atMs = 1_300)
        assertEquals("right", target())
        assertEquals(0.7f, tracker.target!!.x, 0.001f)
        assertEquals(300L, tracker.onPcMs)
    }

    @Test
    fun theActivePcIsNeverTheTarget() {
        look(0f, atMs = 0)
        look(0f, atMs = 10_000)
        assertEquals("left", on())
        assertNull(target())
    }

    @Test
    fun aGlanceThatMovesOnStartsAnew() {
        look(2f, atMs = 0)
        look(1f, atMs = 200)
        look(2f, atMs = 400)
        look(2f, atMs = 600)
        assertNull(target())
        look(2f, atMs = 700)
        assertEquals("right", target())
    }

    @Test
    fun theTargetGoesWithTheLook() {
        look(2f, atMs = 0)
        look(2f, atMs = 300)
        assertEquals("right", target())
        look(1f, atMs = 400)
        assertNull(target())
        look(2f, atMs = 500)
        assertNull(target())
        look(9f, atMs = 900)
        assertNull(on())
        assertNull(target())
    }

    @Test
    fun anotherScreenOfTheSamePcIsTheTargetAtOnce() {
        look(2f, atMs = 0)
        look(2f, atMs = 300)
        look(3f, atMs = 400)
        assertEquals("far", target())
        assertEquals(0L, tracker.onPanelMs)
        assertEquals(400L, tracker.onPcMs)
    }

    @Test
    fun theLookRestsOnAScreenUntilItIsWellInsideTheNext() {
        // The two meet at 1.5.
        look(1.49f, atMs = 0)
        assertEquals("middle", on())
        look(1.52f, atMs = 100)
        assertEquals("middle", on())
        assertEquals(1.02f, tracker.hit!!.x, 0.001f)
        look(1.55f, atMs = 200)
        assertEquals("right", on())
        look(1.48f, atMs = 300)
        assertEquals("right", on())
        look(1.45f, atMs = 400)
        assertEquals("middle", on())
    }

    @Test
    fun aTargetDoesNotFlickerAtItsEdge() {
        look(2f, atMs = 0)
        for (step in 3..20) {
            look(if (step % 2 == 0) 1.48f else 1.52f, atMs = step * 100L)
            assertEquals("right", target())
        }
    }

    @Test
    fun theLookLeavesAScreenThatHasNothingNextToItPastTheMargin() {
        look(3.49f, atMs = 0)
        look(3.53f, atMs = 300)
        assertEquals("far", target())
        look(3.55f, atMs = 400)
        assertNull(on())
        // To come back it has to be on the screen itself.
        look(3.53f, atMs = 500)
        assertNull(on())
        look(3.49f, atMs = 600)
        assertEquals("far", on())
        assertNull(target())
    }

    @Test
    fun aPanelInFrontOfAScreenHidesIt() {
        val settings = panel("settings", null, 2f, distance = 0.5f, width = 0.4f)
        val shown = panels + settings
        look(2f, atMs = 0, panels = shown)
        look(2f, atMs = 1_000, panels = shown)
        assertEquals("settings", on())
        assertNull(target())
        assertNull(tracker.chosen(inputOn = false))
        // Beside it the screen is the one that is looked at.
        look(2.3f, atMs = 1_100, panels = shown)
        look(2.3f, atMs = 1_400, panels = shown)
        assertEquals("right", target())
        // Back over the settings, and then they are closed.
        look(2.1f, atMs = 1_500, panels = shown)
        assertEquals("settings", on())
        look(2.1f, atMs = 1_600)
        assertEquals("right", on())
        assertNull(target())
    }

    @Test
    fun theScreenThatWasLookedAtMayBeGone() {
        look(2f, atMs = 0)
        look(2f, atMs = 300)
        look(2f, atMs = 400, panels = panels - right)
        assertNull(on())
        assertNull(target())
        // The same panel shows a screen of another PC now.
        look(2f, atMs = 500)
        look(2f, atMs = 900)
        look(2f, atMs = 1_000, panels = listOf(panel("right", 3, 2f)))
        assertNull(target())
        look(2f, atMs = 1_300, panels = listOf(panel("right", 3, 2f)))
        assertEquals(3, tracker.target?.panel?.pc)
    }

    @Test
    fun aPcThatLostTheInputHasToBeLookedAtAnew() {
        look(0f, atMs = 0, active = 1)
        look(0f, atMs = 5_000, active = 1)
        // The input was moved by the shortcut, and the head did not turn.
        look(0f, atMs = 5_100, active = 2)
        assertNull(target())
        look(0f, atMs = 5_400, active = 2)
        assertEquals("left", target())
    }

    @Test
    fun nothingIsATargetWhileAButtonIsHeld() {
        look(2f, atMs = 0)
        look(2f, atMs = 300)
        assertEquals("right", target())
        look(2f, atMs = 400, held = true)
        assertNull(target())
        look(2f, atMs = 5_000, held = true)
        assertNull(target())
        assertNull(tracker.chosen(inputOn = true))
        // After a drag the look counts from its end.
        look(2f, atMs = 5_100)
        assertNull(target())
        look(2f, atMs = 5_300)
        assertEquals("right", target())
    }

    @Test
    fun whileInputIsOnAClickIsForTheTargetOnly() {
        look(2f, atMs = 0)
        assertNull(tracker.chosen(inputOn = true))
        look(2f, atMs = 300)
        assertEquals("right", tracker.chosen(inputOn = true)?.panel?.name)
        look(0f, atMs = 400)
        look(0f, atMs = 4_000)
        assertNull(tracker.chosen(inputOn = true))
        look(9f, atMs = 5_000)
        assertNull(tracker.chosen(inputOn = true))
    }

    @Test
    fun whileInputIsOffAClickIsForWhateverScreenIsLookedAt() {
        look(2f, atMs = 0)
        assertEquals("right", tracker.chosen(inputOn = false)?.panel?.name)
        look(0f, atMs = 100)
        assertEquals("left", tracker.chosen(inputOn = false)?.panel?.name)
        look(9f, atMs = 200)
        assertNull(tracker.chosen(inputOn = false))
        look(2f, atMs = 300, held = true)
        assertNull(tracker.chosen(inputOn = false))
    }

    @Test
    fun clearingForgetsTheLook() {
        look(2f, atMs = 0)
        look(2f, atMs = 300)
        tracker.clear()
        assertNull(on())
        assertNull(target())
        look(2f, atMs = 400)
        assertNull(target())
    }
}
