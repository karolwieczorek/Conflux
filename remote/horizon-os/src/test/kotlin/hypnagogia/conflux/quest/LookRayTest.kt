package hypnagogia.conflux.quest

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Quaternion
import com.meta.spatial.core.Vector3
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LookRayTest {

    private val monitor = PanelSize(1.6f, 0.9f)

    private fun panel(pose: Pose, name: String = "panel1", pc: Int? = 1, size: PanelSize = monitor) =
        LookPanel(name, pc, pose, size)

    /** A head 1.3 m above the floor, turned [right] and then [up] by these angles in degrees. */
    private fun head(right: Float = 0f, up: Float = 0f, x: Float = 0f, z: Float = 0f) =
        Pose(Vector3(x, 1.3f, z), turn(right, 0f, 1f) * turn(-up, 1f, 0f))

    /** A turn around the x or the y axis. */
    private fun turn(degrees: Float, x: Float, y: Float): Quaternion {
        val half = Math.toRadians(degrees / 2.0)
        return Quaternion(cos(half).toFloat(), sin(half).toFloat() * x, sin(half).toFloat() * y, 0f)
    }

    private fun check(hit: LookHit?, x: Float, y: Float, distanceM: Float) {
        assertNotNull(hit)
        assertEquals("x", x, hit!!.x, 0.001f)
        assertEquals("y", y, hit.y, 0.001f)
        assertEquals("distance", distanceM, hit.distanceM, 0.001f)
    }

    @Test
    fun aLookStraightAheadMeetsTheMiddleOfThePanelThere() {
        check(LookRay.ofHead(head()).meet(panel(around(0f))), 0.5f, 0.5f, 1.6f)
    }

    @Test
    fun aPanelOfTheStartingLayoutIsMetByAHeadTurnedToIt() {
        for (degrees in listOf(55f, -55f, 110f, -110f, 165f)) {
            check(LookRay.ofHead(head(right = degrees)).meet(panel(around(degrees))), 0.5f, 0.5f, 1.6f)
            assertNull(LookRay.ofHead(head()).meet(panel(around(degrees))))
        }
    }

    @Test
    fun aPlaceIsGivenFromTheLeftAndFromTheTop() {
        // At 1.6 m, ten degrees are 0.282 m.
        check(LookRay.ofHead(head(right = 10f)).meet(panel(around(0f))), 0.5f + 0.282f / 1.6f, 0.5f, 1.6247f)
        check(LookRay.ofHead(head(right = -10f)).meet(panel(around(0f))), 0.5f - 0.282f / 1.6f, 0.5f, 1.6247f)
        check(LookRay.ofHead(head(up = 10f)).meet(panel(around(0f))), 0.5f, 0.5f - 0.282f / 0.9f, 1.6247f)
        check(LookRay.ofHead(head(up = -10f)).meet(panel(around(0f))), 0.5f, 0.5f + 0.282f / 0.9f, 1.6247f)
        // The same on a panel that is itself turned.
        check(LookRay.ofHead(head(right = 65f)).meet(panel(around(55f))), 0.5f + 0.282f / 1.6f, 0.5f, 1.6247f)
    }

    @Test
    fun theHeadDoesNotHaveToBeAtTheOrigin() {
        check(LookRay.ofHead(head(x = 0.4f, z = 0.6f)).meet(panel(around(0f))), 0.75f, 0.5f, 1.0f)
    }

    @Test
    fun aLookPastAnEdgeMissesUnlessTheMarginReachesIt() {
        // 0.85 m from the middle, where the panel ends at 0.8 m.
        val ray = LookRay.ofHead(head(x = 0.85f))
        assertNull(ray.meet(panel(around(0f))))
        assertNull(ray.meet(panel(around(0f)), marginM = 0.04f))
        check(ray.meet(panel(around(0f)), marginM = 0.06f), 0.5f + 0.85f / 1.6f, 0.5f, 1.6f)
        // And 0.75 m from it, which a margin that moves the edges inwards leaves out.
        assertNotNull(LookRay.ofHead(head(x = 0.75f)).meet(panel(around(0f))))
        assertNull(LookRay.ofHead(head(x = 0.75f)).meet(panel(around(0f)), marginM = -0.06f))
    }

    @Test
    fun aPanelBehindTheHeadIsNotMet() {
        assertNull(LookRay.ofHead(head(right = 180f)).meet(panel(around(0f))))
    }

    @Test
    fun theNearestPanelHidesTheOnesBehindIt() {
        val screen = panel(around(0f))
        val settings = panel(around(0f, distance = 0.85f), name = "settings", pc = null, size = PanelSize(1f, 0.65f))
        val ray = LookRay.ofHead(head())
        assertEquals("settings", ray.nearest(listOf(screen, settings))?.panel?.name)
        assertEquals("settings", ray.nearest(listOf(settings, screen))?.panel?.name)
        // Past the edge of the settings, and still on the screen.
        assertEquals("panel1", LookRay.ofHead(head(x = 0.6f)).nearest(listOf(settings, screen))?.panel?.name)
        assertNull(ray.nearest(emptyList()))
    }

    @Test
    fun aPoseThatIsNotKnownMeetsNothing() {
        val panels = listOf(panel(around(0f)))
        assertNull(LookRay.ofHead(Pose(Vector3(0f), Quaternion(0f, 0f, 0f, 0f))).nearest(panels))
        assertNull(LookRay.ofHead(Pose(Vector3(Float.NaN), Quaternion(1f, 0f, 0f, 0f))).nearest(panels))
        assertNull(LookRay.ofHead(Pose(Vector3(0f), Quaternion(Float.NaN, 0f, 0f, 0f))).nearest(panels))
    }

    @Test
    fun theLogSaysWhereTheHeadIsAndWhereItPoints() {
        assertEquals("head=0.20,1.30,0.00 along=0.500,0.000,0.866", LookRay.ofHead(head(right = 30f, x = 0.2f)).toString())
    }

    /** A panel where the starting layout of the app puts it, turned to the user. */
    private fun around(degrees: Float, distance: Float = 1.6f): Pose {
        val angle = Math.toRadians(degrees.toDouble())
        val place = Vector3((distance * sin(angle)).toFloat(), 1.3f, (distance * cos(angle)).toFloat())
        return Pose(place, turn(degrees, 0f, 1f))
    }
}
