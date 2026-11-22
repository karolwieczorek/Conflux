package hypnagogia.conflux.mouseprobe

import android.os.Build
import android.view.InputDevice
import android.view.KeyEvent
import java.util.concurrent.atomic.AtomicLong

/**
 * Decides which key events go to the PC, and sends and logs them.
 *
 * Keys reach it from two places. The accessibility service sees every key
 * before the system does, including the shortcuts Android handles itself. The
 * activity sees what is left, which is everything when the service is off.
 * Both call in on the main thread.
 */
object KeyForwarder {
    class Result(val consumed: Boolean, val description: String)

    /** True while input is captured, set by the activity. */
    @Volatile
    var capturing = false

    val keysSent = AtomicLong()

    /** Scan codes of keys whose press was taken, so that their release is taken too. */
    private val taken = HashSet<Int>()

    fun handle(e: KeyEvent, via: String): Result {
        val pressed = e.action == KeyEvent.ACTION_DOWN
        var take = false
        if ((pressed || e.action == KeyEvent.ACTION_UP) && isPhysicalKeyboard(e)) {
            if (pressed) {
                take = capturing
                // Taking only one half of a press would leave the phone with a
                // key that never went down or never came up.
                if (take) taken.add(e.scanCode) else taken.remove(e.scanCode)
            } else {
                take = taken.remove(e.scanCode)
            }
        }
        if (take) {
            InputLink.key(e.scanCode, pressed)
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
            "forwarded=$take via=$via t=${e.eventTime}"
        RemoteLog.log("KEY", description)
        return Result(take, description)
    }

    /** True for keys of a keyboard connected to the phone, not its own buttons or the on-screen keyboard. */
    private fun isPhysicalKeyboard(e: KeyEvent): Boolean {
        val device = e.device ?: return false
        val external = if (Build.VERSION.SDK_INT >= 29) device.isExternal else !device.isVirtual
        return external && e.scanCode != 0 && e.isFromSource(InputDevice.SOURCE_KEYBOARD)
    }
}
