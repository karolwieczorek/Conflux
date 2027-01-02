package hypnagogia.conflux.quest

/**
 * Follows which screen the user looks at, and decides when its PC may take
 * the input over.
 *
 * Looking alone moves nothing. A PC that was looked at for [DWELL_MS] becomes
 * the [target], and a click or a tap of Ctrl then moves the input to it.
 *
 * This file is kept apart from Android, so that it can be tested on the PC.
 * Used from the main thread only.
 */
class LookTracker {

    /** Where the look is now, on a screen or on a panel in front of one. Null when it meets no panel. */
    var hit: LookHit? = null
        private set

    /** For how long the look has been on the panel of [hit]. */
    val onPanelMs: Long
        get() = atMs - panelSinceMs

    /** For how long the PC of [hit] has been looked at without a break, while it could have become the target. */
    val onPcMs: Long
        get() = atMs - pcSinceMs

    private var atMs = 0L
    private var panelSinceMs = 0L
    private var pcSinceMs = 0L
    private var active: Int? = null
    private var held = false

    /**
     * Takes a new reading of the look. [panels] are those that are shown,
     * [active] is the number of the PC the input is for, and [held] says
     * that a button of the mouse is down.
     */
    fun take(ray: LookRay, panels: List<LookPanel>, active: Int?, held: Boolean, nowMs: Long) {
        val before = hit?.panel
        val now = follow(ray, panels)
        val panel = now?.panel
        if (panel?.name != before?.name || panel?.pc != before?.pc) panelSinceMs = nowMs
        // A PC that has just lost the input is not the target at once,
        // although the user may have looked at it all the while. Nor is one
        // that was looked at while a button was held.
        if (panel?.pc != before?.pc || active != this.active || held) pcSinceMs = nowMs
        hit = now
        atMs = nowMs
        this.active = active
        this.held = held
    }

    /** Nothing is looked at, or nobody reads where. */
    fun clear() {
        hit = null
    }

    /**
     * The panel the look is on. Near an edge it stays on the panel it was on:
     * until it has left that one by [MARGIN_M], or is that far inside another.
     * Otherwise the target would flicker for a head that rests between two
     * screens.
     */
    private fun follow(ray: LookRay, panels: List<LookPanel>): LookHit? {
        val nearest = ray.nearest(panels)
        val before = hit?.panel ?: return nearest
        if (nearest?.panel?.name == before.name) return nearest
        if (nearest != null && ray.meet(nearest.panel, -MARGIN_M) != null) return nearest
        // The panel as it is now, which may have been moved or hidden since.
        val same = panels.firstOrNull { it.name == before.name && it.pc == before.pc } ?: return nearest
        return ray.meet(same, MARGIN_M) ?: nearest
    }

    /** The screen whose PC a click moves the input to, which is what its frame says. */
    val target: LookHit?
        get() = hit?.takeIf { it.panel.pc != null && it.panel.pc != active && onPcMs >= DWELL_MS }

    /**
     * The screen whose PC a click or a tap of Ctrl is for, null when it is
     * not for the app to act on. While input is off the click goes to no PC
     * anyway, so then the screen that is looked at counts at once, and that
     * of the active PC as well.
     */
    fun chosen(inputOn: Boolean): LookHit? = when {
        held -> null
        inputOn -> target
        else -> hit?.takeIf { it.panel.pc != null }
    }

    companion object {
        /** How long a PC has to be looked at to become the target. */
        const val DWELL_MS = 300L

        /** How far past the edge of a panel the look still counts as on it. At 1.6 m this is a turn of 1.4 degrees. */
        const val MARGIN_M = 0.04f
    }
}

/** Keeps a left click the app used itself from every PC, its press and its release alike. */
class LeftClick {
    private var used = false

    /**
     * Whether the press or the release of a button is for the PC. [use] is
     * asked at the press of the left button, and says whether the app uses
     * the click itself.
     */
    fun isForPc(left: Boolean, pressed: Boolean, use: () -> Boolean): Boolean {
        if (!left) return true
        // A press starts anew, so that a release that never came costs the next click nothing.
        if (pressed) {
            used = use()
            return !used
        }
        val forPc = !used
        used = false
        return forPc
    }
}

/**
 * Notices a tap of Ctrl: the key goes down and up within [TAP_MS], with no
 * other key, mouse button or wheel in between. The Ctrl of a shortcut such as
 * Ctrl+C is none.
 */
class CtrlTap {
    /** The keys that are down. */
    private val down = HashSet<Int>()

    /** The Ctrl key that may still become a tap. */
    private var key: Int? = null
    private var sinceMs = 0L

    /**
     * Takes a key event. [ctrl] says that a tap of this key counts, and
     * [held] that a button of the mouse is down. Returns how long the key was
     * down in milliseconds when this is the end of a tap, and null otherwise.
     */
    fun onKey(code: Int, pressed: Boolean, repeat: Boolean, ctrl: Boolean, held: Boolean, atMs: Long): Long? {
        if (pressed) {
            // A key that is held repeats its press.
            if (repeat && code == key) return null
            val alone = down.none { it != code }
            down.add(code)
            key = code.takeIf { ctrl && alone && !repeat && !held }
            sinceMs = atMs
            return null
        }
        down.remove(code)
        if (code != key) return null
        key = null
        return (atMs - sinceMs).takeIf { it <= TAP_MS }
    }

    /** A button of the mouse was pressed or its wheel turned, so a Ctrl that is down is used with it. */
    fun onMouse() {
        key = null
    }

    /** The app is not in front, so a release may go unseen. No key counts as down any more. */
    fun forget() {
        down.clear()
        key = null
    }

    companion object {
        /** A Ctrl that was down for longer is no tap. Most often it is a shortcut the user thought better of. */
        const val TAP_MS = 300L
    }
}
