package hypnagogia.conflux.shared

import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import java.util.concurrent.atomic.AtomicLong

/**
 * Decides which key events go to the active PC, and sends and logs them.
 *
 * Keys reach it from two places. The accessibility service sees every key
 * before the system does, including the shortcuts Android handles itself. The
 * activity sees what is left, which is everything when the service is off.
 * Both call in on the main thread.
 *
 * While input is captured, two shortcuts belong to the app and reach no PC:
 * Ctrl+Alt+F1 switches to the next PC, and Ctrl+Alt+F2 to the next monitor of
 * the active PC.
 */
object KeyForwarder {
    class Result(val consumed: Boolean, val description: String)

    /** True while input is captured, set by the activity. */
    @Volatile
    var capturing = false

    /** Shows the next monitor of the active PC. Set by the activity, which owns the image. */
    var onScreenSwitch: (() -> Unit)? = null

    /**
     * Scan code of the key that goes to the PC as its Windows key, or zero
     * for none. A headset opens its own menu on the Windows key and takes the
     * input away, and an app cannot keep the key from it. With a stand-in set,
     * the Windows key itself is left to the headset and reaches no PC.
     */
    @Volatile
    var windowsKeyStandIn = 0

    val keysSent = AtomicLong()

    private val tracker = KeyTracker()

    fun handle(e: KeyEvent, via: String): Result {
        val pressed = e.action == KeyEvent.ACTION_DOWN
        var decision = KeyTracker.IGNORED
        if ((pressed || e.action == KeyEvent.ACTION_UP) && isPhysicalKeyboard(e)) {
            decision = tracker.onKey(
                scanCode = e.scanCode,
                pressed = pressed,
                repeat = e.repeatCount > 0,
                capturing = capturing,
                shortcut = isShortcut(e),
            )
        }
        // The code the key goes to the PC under, which differs for the
        // stand-in of the Windows key, and is none for a key that is not sent.
        val sentAs = if (decision.forward) KeyTracker.sentAs(e.scanCode, windowsKeyStandIn) else null
        if (sentAs != null) {
            Pcs.active?.input?.key(sentAs, pressed)
            if (pressed && e.repeatCount == 0) keysSent.incrementAndGet()
        }

        // A key that types a character is logged without saying which one, so
        // that typed text, passwords included, never reaches a log file.
        val typesCharacter = e.isPrintingKey || e.keyCode == KeyEvent.KEYCODE_SPACE
        val description = "act=${if (pressed) "DOWN" else "UP"} " +
            "code=${if (typesCharacter) "(character)" else KeyEvent.keyCodeToString(e.keyCode)} " +
            "scan=${if (typesCharacter) "-" else e.scanCode.toString()} " +
            "src=0x${Integer.toHexString(e.source)} dev=${e.deviceId} " +
            "meta=0x${Integer.toHexString(e.metaState)} repeat=${e.repeatCount} " +
            "forwarded=${sentAs != null}" +
            (if (sentAs != null && sentAs != e.scanCode) " sent_as=$sentAs" else "") +
            " via=$via t=${e.eventTime}"
        RemoteLog.log("KEY", description)

        // After the log line of the key, so that the log reads in order.
        if (decision.command) {
            when (e.keyCode) {
                KeyEvent.KEYCODE_F1 -> Pcs.switchToNext("key")
                KeyEvent.KEYCODE_F2 -> onScreenSwitch?.invoke()
            }
        }
        return Result(decision.take, description)
    }

    /** The active PC changed. Keys held now stay with the PC that was left. */
    fun switched() = tracker.switched()

    /** Ctrl+Alt+F1 or Ctrl+Alt+F2, with either Ctrl and either Alt. */
    private fun isShortcut(e: KeyEvent): Boolean =
        e.isCtrlPressed && e.isAltPressed &&
            (e.keyCode == KeyEvent.KEYCODE_F1 || e.keyCode == KeyEvent.KEYCODE_F2)

    /** True for keys of a keyboard connected to the phone, not its own buttons or the on-screen keyboard. */
    private fun isPhysicalKeyboard(e: KeyEvent): Boolean {
        val device = e.device ?: return false
        val external = if (Build.VERSION.SDK_INT >= 29) device.isExternal else !device.isVirtual
        return external && e.scanCode != 0 && e.isFromSource(InputDevice.SOURCE_KEYBOARD)
    }
}

/**
 * Follows which keys are down and decides what happens to each key event.
 *
 * Not thread-safe; the owner calls it from one thread.
 */
class KeyTracker {
    /**
     * [take] keeps the event from the phone, [forward] sends it to the active
     * PC, and [command] says that the press is a shortcut of the app.
     */
    class Decision(val take: Boolean, val forward: Boolean, val command: Boolean)

    /** Scan codes of keys whose press was taken, so that their release is taken too. */
    private val taken = HashSet<Int>()

    /** Taken keys that were down at a switch. They were pressed for the PC that was left. */
    private val stale = HashSet<Int>()

    /**
     * Taken keys whose press was a shortcut of the app. Their repeats and
     * their release reach no PC either, also after the modifiers were let go.
     */
    private val commands = HashSet<Int>()

    /** [shortcut] says that the key together with the modifiers held is a shortcut of the app. */
    fun onKey(scanCode: Int, pressed: Boolean, repeat: Boolean, capturing: Boolean, shortcut: Boolean): Decision {
        val take: Boolean
        val wasStale: Boolean
        val wasCommand: Boolean
        var command = false
        if (pressed) {
            take = capturing
            // Taking only one half of a press would leave the phone with a
            // key that never went down or never came up.
            if (take) taken.add(scanCode) else taken.remove(scanCode)
            // A new press means the key came up in between, seen or not.
            if (!repeat || !take) {
                stale.remove(scanCode)
                commands.remove(scanCode)
            }
            if (take && !repeat && shortcut) {
                commands.add(scanCode)
                command = true
            }
            wasStale = scanCode in stale
            wasCommand = scanCode in commands
        } else {
            take = taken.remove(scanCode)
            wasStale = stale.remove(scanCode)
            wasCommand = commands.remove(scanCode)
        }
        if (!take) return IGNORED
        return Decision(take = true, forward = !wasStale && !wasCommand, command = command)
    }

    /** The active PC changed, so no key that is down now belongs to the new one. */
    fun switched() {
        stale.addAll(taken)
    }

    companion object {
        val IGNORED = Decision(take = false, forward = false, command = false)

        /** Linux key codes, which is what the input protocol carries. */
        const val LEFT_WINDOWS = 125
        const val RIGHT_WINDOWS = 126

        /**
         * The code a key that is forwarded goes to the PC under, or null when
         * it does not go. [standIn] is the scan code of the key that stands in
         * for the Windows key, or zero for none. With a stand-in, that key
         * becomes the left Windows key, and the Windows keys themselves are
         * not sent, so that a press meant for the headset does not open the
         * Start menu of the PC as well.
         */
        fun sentAs(scanCode: Int, standIn: Int): Int? = when {
            standIn == 0 -> scanCode
            scanCode == standIn -> LEFT_WINDOWS
            scanCode == LEFT_WINDOWS || scanCode == RIGHT_WINDOWS -> null
            else -> scanCode
        }
    }
}
