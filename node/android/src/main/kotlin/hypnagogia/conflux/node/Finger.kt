package hypnagogia.conflux.node

import kotlin.math.roundToInt

/** One piece of a touch: a straight line, or a moment in one place. */
data class Stroke(
    val fromX: Int,
    val fromY: Int,
    val toX: Int,
    val toY: Int,
    val durationMs: Long,
    /** The finger comes down with this piece. */
    val begins: Boolean = false,
    /** The finger goes up with it. */
    val ends: Boolean = false,
)

/**
 * A finger that is put on the screen, moved and lifted when the remote says so.
 *
 * Android plays a touch in pieces, and a piece that is handed over while
 * another still plays ends the whole touch. So the pieces wait for each other
 * here, and movement that has not been played yet is merged into one. The
 * finger stays down between two pieces for as long as it takes, which is what
 * makes a long press.
 *
 * [play] hands a piece to Android and says whether it was taken. The end of it
 * is told by [played] or [taken]. Used from one thread.
 */
class Finger(private val play: (Stroke) -> Boolean) {

    private sealed class Step {
        class Down(val x: Int, val y: Int) : Step()
        class Move(val x: Int, val y: Int, val ms: Long) : Step()
        class Rest(val ms: Long) : Step()
        object Up : Step()
    }

    private val waiting = ArrayDeque<Step>()
    private var playing = false
    private var x = 0
    private var y = 0

    /** Whether the finger is down once everything that waits was played. */
    var isDown = false
        private set

    fun down(x: Int, y: Int) {
        up()
        isDown = true
        add(Step.Down(x, y))
    }

    fun move(x: Int, y: Int, ms: Long = MOVE_MS) {
        if (!isDown) return
        // Only the last place counts of a movement that has not begun.
        if (waiting.lastOrNull() is Step.Move) waiting.removeLast()
        add(Step.Move(x, y, ms))
    }

    /** Keeps the finger still for [ms], so that lifting it afterwards throws nothing. */
    fun rest(ms: Long) {
        if (isDown) add(Step.Rest(ms))
    }

    fun up() {
        if (!isDown) return
        isDown = false
        add(Step.Up)
    }

    /** The last piece was played to its end. */
    fun played() {
        playing = false
        next()
    }

    /** Android took the finger off the screen, for example because the user touched it. */
    fun taken() {
        playing = false
        // What waits for this touch is of no use. A later touch still is.
        while (waiting.isNotEmpty() && waiting.first() !is Step.Down) waiting.removeFirst()
        if (waiting.isEmpty()) isDown = false
        next()
    }

    private fun add(step: Step) {
        waiting += step
        next()
    }

    private fun next() {
        while (!playing) {
            val stroke = when (val step = waiting.removeFirstOrNull() ?: return) {
                is Step.Down -> {
                    x = step.x
                    y = step.y
                    Stroke(x, y, x, y, TOUCH_MS, begins = true)
                }
                is Step.Move -> {
                    if (step.x == x && step.y == y) continue
                    Stroke(x, y, step.x, step.y, step.ms).also {
                        x = step.x
                        y = step.y
                    }
                }
                is Step.Rest -> Stroke(x, y, x, y, step.ms)
                Step.Up -> Stroke(x, y, x, y, TOUCH_MS, ends = true)
            }
            playing = true
            if (!play(stroke)) return taken()
        }
    }

    private companion object {
        const val TOUCH_MS = 1L

        /** Short enough to follow a mouse, and long enough for Android to report where the finger is on its way. */
        const val MOVE_MS = 10L
    }
}

/**
 * Turns the wheel of a mouse into a [finger] that pushes the content. The
 * finger stays down while the wheel turns, so the content follows it step by
 * step, and it is still for a moment before it goes up, so nothing flies on.
 *
 * [stepPx] is how far one step of the wheel pushes.
 */
class Wheel(private val finger: Finger, private val stepPx: Float) {
    private var x = 0f
    private var y = 0f

    /** Whether the finger is down for the wheel. */
    var turning = false
        private set

    /** The wheel turned while the pointer was at [pointerX], [pointerY] of a screen of [width] by [height]. */
    fun turn(vertical: Int, horizontal: Int, pointerX: Int, pointerY: Int, width: Int, height: Int) {
        // Away from the user shows what is further up, so the finger goes down.
        val pushX = -horizontal * stepPx / STEP
        val pushY = vertical * stepPx / STEP
        if (!turning || x + pushX !in room(width) || y + pushY !in room(height)) {
            // At the edge the finger is put down anew, as a hand would do it.
            lift()
            x = start(pointerX, pushX, width)
            y = start(pointerY, pushY, height)
            finger.down(x.roundToInt(), y.roundToInt())
            turning = true
        }
        x = (x + pushX).coerceIn(room(width))
        y = (y + pushY).coerceIn(room(height))
        finger.move(x.roundToInt(), y.roundToInt(), TURN_MS)
    }

    /** The wheel stands still. */
    fun lift() {
        if (!turning) return
        turning = false
        finger.rest(STILL_MS)
        finger.up()
    }

    /** At the pointer, or as far from the edge as this push needs. */
    private fun start(pointer: Int, push: Float, size: Int): Float {
        val room = room(size)
        val from = (room.start - minOf(push, 0f)).coerceAtMost(room.endInclusive)
        val to = (room.endInclusive - maxOf(push, 0f)).coerceAtLeast(from)
        return pointer.toFloat().coerceIn(from, to)
    }

    /** The edges themselves belong to the gestures of Android. */
    private fun room(size: Int): ClosedFloatingPointRange<Float> = size * EDGE..size * (1 - EDGE)

    private companion object {
        /** One step of a wheel, as the protocol counts. */
        const val STEP = 120f
        const val EDGE = 0.05f
        const val TURN_MS = 40L

        /** Android takes a finger that did not move for 40 ms as one that stands. */
        const val STILL_MS = 60L
    }
}
