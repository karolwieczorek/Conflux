package hypnagogia.conflux.quest

import com.meta.spatial.core.Pose
import com.meta.spatial.core.Vector3
import java.util.Locale
import kotlin.math.abs

/**
 * A panel that is shown, as the look of the user meets it.
 *
 * This file is kept apart from Android and from the scene, so that it can be
 * tested on the PC. What it takes from Spatial SDK is arithmetic only.
 */
class LookPanel(
    /** Tells the panels apart. */
    val name: String,
    /** The number of the PC whose screen it is, or null for a panel that only hides what is behind it. */
    val pc: Int?,
    /** The middle of the panel. Its x axis runs to the right along the width and its y axis up along the height. */
    val pose: Pose,
    val size: PanelSize,
)

/**
 * Where the look meets a panel: [x] as a part of its width, from the left,
 * and [y] as a part of its height, from the top. Both are below 0 or above 1
 * for a look that is just past an edge and still counts.
 */
class LookHit(val panel: LookPanel, val x: Float, val y: Float, val distanceM: Float)

/**
 * The line that leaves the head straight ahead. The headset has no eye
 * tracking, so the direction of the head stands for that of the eyes.
 */
class LookRay(private val from: Vector3, private val along: Vector3) {

    /** Where the line meets [panel] with its edges moved outwards by [marginM], or null when it passes it. */
    fun meet(panel: LookPanel, marginM: Float = 0f): LookHit? {
        // Seen from the panel, which then lies flat in z = 0 around the origin.
        val turnBack = panel.pose.q.conjugate()
        val start = turnBack * (from - panel.pose.t)
        val direction = turnBack * along
        val distance = -start.z / direction.z
        // Behind the head, or along the panel. The comparisons are written so
        // that a pose the headset does not know yet, all zeros or not a
        // number, meets nothing.
        if (!(distance > 0f) || distance.isInfinite()) return null
        val x = start.x + direction.x * distance
        val y = start.y + direction.y * distance
        val (width, height) = panel.size
        if (!(abs(x) <= width / 2 + marginM && abs(y) <= height / 2 + marginM)) return null
        return LookHit(panel, x / width + 0.5f, 0.5f - y / height, distance)
    }

    /** Where the line meets the nearest of [panels], which hides those behind it. */
    fun nearest(panels: List<LookPanel>): LookHit? = panels.mapNotNull { meet(it) }.minByOrNull { it.distanceM }

    /** For the log: where the head is, and where it points. */
    override fun toString(): String = String.format(
        Locale.ROOT, "head=%.2f,%.2f,%.2f along=%.3f,%.3f,%.3f", from.x, from.y, from.z, along.x, along.y, along.z,
    )

    companion object {
        /**
         * The line of a head at [head], the pose Spatial SDK gives for the
         * viewer. Forward is +z there, as it is for the panels of this app,
         * which stand along +z from the user. The samples of the SDK turn
         * the same axis by this pose.
         */
        fun ofHead(head: Pose) = LookRay(head.t, head.q * Vector3(0f, 0f, 1f))
    }
}
