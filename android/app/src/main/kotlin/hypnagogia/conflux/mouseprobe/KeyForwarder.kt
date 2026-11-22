package hypnagogia.conflux.mouseprobe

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
 * While more than one PC is connected, Scroll Lock switches to the next PC
 * and reaches none of them.
 */
object KeyForwarder {
    class Result(val consumed: Boolean, val description: String)

    /** True while input is captured, set by the activity. */
    @Volatile
    var capturing = false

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
                switchKey = e.keyCode == KeyEvent.KEYCODE_SCROLL_LOCK && Pcs.list.size > 1,
            )
        }
        if (decision.forward) {
            Pcs.active?.input?.key(e.scanCode, pressed)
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
            "forwarded=${decision.forward} via=$via t=${e.eventTime}"
        RemoteLog.log("KEY", description)

        // After the log line of the key, so that the log reads in order.
        if (decision.switch) Pcs.switchToNext("key")
        return Result(decision.take, description)
    }

    /** The active PC changed. Keys held now stay with the PC that was left. */
    fun switched() = tracker.switched()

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
     * PC, and [switch] asks for the next PC.
     */
    class Decision(val take: Boolean, val forward: Boolean, val switch: Boolean)

    /** Scan codes of keys whose press was taken, so that their release is taken too. */
    private val taken = HashSet<Int>()

    /** Taken keys that were down at a switch. They were pressed for the PC that was left. */
    private val stale = HashSet<Int>()

    fun onKey(scanCode: Int, pressed: Boolean, repeat: Boolean, capturing: Boolean, switchKey: Boolean): Decision {
        val take: Boolean
        val wasStale: Boolean
        if (pressed) {
            take = capturing
            // Taking only one half of a press would leave the phone with a
            // key that never went down or never came up.
            if (take) taken.add(scanCode) else taken.remove(scanCode)
            // A new press means the key came up in between, seen or not.
            if (!repeat || !take) stale.remove(scanCode)
            wasStale = scanCode in stale
        } else {
            take = taken.remove(scanCode)
            wasStale = stale.remove(scanCode)
        }
        if (!take) return IGNORED
        if (switchKey) return Decision(take = true, forward = false, switch = pressed && !repeat)
        return Decision(take = true, forward = !wasStale, switch = false)
    }

    /** The active PC changed, so no key that is down now belongs to the new one. */
    fun switched() {
        stale.addAll(taken)
    }

    companion object {
        val IGNORED = Decision(take = false, forward = false, switch = false)
    }
}
