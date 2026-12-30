package hypnagogia.conflux.node

import android.view.KeyEvent

/** What a key does on the phone. */
sealed class KeyAction {
    data class Text(val text: String) : KeyAction()

    /** A key that types nothing, by its code in [KeyEvent], with the modifiers that change what it does. */
    data class Press(val keyCode: Int, val shift: Boolean = false, val ctrl: Boolean = false) : KeyAction()
    object Back : KeyAction()
    object Home : KeyAction()
    object Recents : KeyAction()
}

/**
 * Turns the physical keys of docs/input-protocol.md into characters and actions.
 *
 * Windows does that with its own keyboard layout, and Android offers none to an
 * app that types. So the layout is this one: the US layout, with the Polish
 * letters on the right Alt key, as in the layout Polish (Programmers).
 *
 * It keeps which keys are down, and nothing of what was typed.
 */
class KeyLayout {
    private val held = HashSet<Int>()
    private var capsLock = false

    /** Whether the Windows key went down and no other key since. */
    private var windowsAlone = false

    /** What the press or the release of the key with the Linux code [code] does, if anything. */
    fun key(code: Int, pressed: Boolean): KeyAction? {
        val repeat = pressed && code in held
        if (pressed) held += code else held -= code

        if (code == LEFT_WINDOWS || code == RIGHT_WINDOWS) {
            val alone = windowsAlone
            windowsAlone = pressed
            return if (!pressed && alone) KeyAction.Home else null
        }
        if (!pressed) return null
        windowsAlone = false
        if (LEFT_WINDOWS in held || RIGHT_WINDOWS in held) return null

        val shift = LEFT_SHIFT in held || RIGHT_SHIFT in held
        val ctrl = LEFT_CTRL in held || RIGHT_CTRL in held
        val alt = LEFT_ALT in held
        val altGr = RIGHT_ALT in held
        when (code) {
            CAPS_LOCK -> {
                if (!repeat) capsLock = !capsLock
                return null
            }
            ESCAPE -> return if (repeat) null else KeyAction.Back
            TAB -> if (alt) return if (repeat) null else KeyAction.Recents
        }
        if (alt) return null
        KEYS[code]?.let { return KeyAction.Press(it, shift, ctrl) }

        val characters = CHARACTERS[code] ?: return null
        val plain = characters[0]
        val letter = plain in 'a'..'z'
        val capital = shift != capsLock
        return when {
            altGr -> POLISH[plain]?.let { KeyAction.Text(if (capital) it.uppercase() else it) }
            // Copy, paste and the like, which a text field knows by the letter.
            ctrl -> if (letter) KeyAction.Press(KeyEvent.KEYCODE_A + (plain - 'a'), shift, ctrl = true) else null
            letter -> KeyAction.Text(if (capital) plain.uppercase() else plain.toString())
            else -> KeyAction.Text((if (shift) characters.last() else plain).toString())
        }
    }

    private companion object {
        const val ESCAPE = 1
        const val TAB = 15
        const val LEFT_CTRL = 29
        const val LEFT_SHIFT = 42
        const val RIGHT_SHIFT = 54
        const val LEFT_ALT = 56
        const val CAPS_LOCK = 58
        const val RIGHT_CTRL = 97
        const val RIGHT_ALT = 100
        const val LEFT_WINDOWS = 125
        const val RIGHT_WINDOWS = 126

        /** The keys that type no character. */
        val KEYS: Map<Int, Int> = mapOf(
            14 to KeyEvent.KEYCODE_DEL,
            TAB to KeyEvent.KEYCODE_TAB,
            28 to KeyEvent.KEYCODE_ENTER,
            96 to KeyEvent.KEYCODE_ENTER,
            102 to KeyEvent.KEYCODE_MOVE_HOME,
            103 to KeyEvent.KEYCODE_DPAD_UP,
            104 to KeyEvent.KEYCODE_PAGE_UP,
            105 to KeyEvent.KEYCODE_DPAD_LEFT,
            106 to KeyEvent.KEYCODE_DPAD_RIGHT,
            107 to KeyEvent.KEYCODE_MOVE_END,
            108 to KeyEvent.KEYCODE_DPAD_DOWN,
            109 to KeyEvent.KEYCODE_PAGE_DOWN,
            111 to KeyEvent.KEYCODE_FORWARD_DEL,
        )

        /** What each key types, without and with Shift. One character stands for both. */
        val CHARACTERS: Map<Int, String> = buildMap {
            row(2, "1!", "2@", "3#", "4$", "5%", "6^", "7&", "8*", "9(", "0)", "-_", "=+")
            row(16, "q", "w", "e", "r", "t", "y", "u", "i", "o", "p", "[{", "]}")
            row(30, "a", "s", "d", "f", "g", "h", "j", "k", "l", ";:", "'\"", "`~")
            row(43, "\\|", "z", "x", "c", "v", "b", "n", "m", ",<", ".>", "/?")
            put(57, " ")
            // The key between the left Shift and Z that some keyboards have.
            put(86, "\\|")
            // The number pad, which types numbers whatever its lock says.
            put(55, "*")
            row(71, "7", "8", "9", "-", "4", "5", "6", "+", "1", "2", "3", "0", ".")
            put(98, "/")
        }

        val POLISH: Map<Char, String> = mapOf(
            'a' to "ą", 'c' to "ć", 'e' to "ę", 'l' to "ł", 'n' to "ń", 'o' to "ó", 's' to "ś", 'x' to "ź", 'z' to "ż",
            'u' to "€",
        )

        /** Puts the keys of a row, whose codes follow each other from [first] on. */
        private fun MutableMap<Int, String>.row(first: Int, vararg keys: String) =
            keys.forEachIndexed { index, characters -> put(first + index, characters) }
    }
}
