package hypnagogia.conflux.quest

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import hypnagogia.conflux.shared.RemoteLog

/**
 * Reads the battery and the power of the headset from Android. No permission
 * is needed for any of it.
 *
 * Which of these values the headset fills in is not known before a test. So
 * every one of them may be missing, and a call that fails is logged once and
 * not made again.
 */
class BatteryReader(private val context: Context) {

    private val battery: BatteryManager? = context.getSystemService(BatteryManager::class.java)
    private val power: PowerManager? = context.getSystemService(PowerManager::class.java)

    /** The calls that failed. */
    private val failed = HashSet<String>()

    fun read(): BatteryReading {
        // Android keeps its last broadcast about the battery, and asking for
        // it without a receiver returns that one.
        val last = attempt("broadcast") { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
        val level = last.number(BatteryManager.EXTRA_LEVEL)?.takeIf { it >= 0 }
        val scale = last.number(BatteryManager.EXTRA_SCALE)?.takeIf { it > 0 }

        return BatteryReading(
            percent = if (level != null && scale != null) level * 100 / scale
            else property(BatteryManager.BATTERY_PROPERTY_CAPACITY, "capacity")?.takeIf { it in 0..100 },
            status = when (last.number(BatteryManager.EXTRA_STATUS)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> BatteryReading.Status.CHARGING
                BatteryManager.BATTERY_STATUS_DISCHARGING -> BatteryReading.Status.DISCHARGING
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> BatteryReading.Status.NOT_CHARGING
                BatteryManager.BATTERY_STATUS_FULL -> BatteryReading.Status.FULL
                else -> BatteryReading.Status.UNKNOWN
            },
            source = when (last.number(BatteryManager.EXTRA_PLUGGED)) {
                null -> null
                0 -> BatteryReading.Source.NONE
                BatteryManager.BATTERY_PLUGGED_AC -> BatteryReading.Source.CHARGER
                BatteryManager.BATTERY_PLUGGED_USB -> BatteryReading.Source.USB
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> BatteryReading.Source.WIRELESS
                BatteryManager.BATTERY_PLUGGED_DOCK -> BatteryReading.Source.DOCK
                else -> BatteryReading.Source.OTHER
            },
            currentUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, "current now"),
            averageCurrentUa = property(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE, "current average"),
            voltageMv = last.number(BatteryManager.EXTRA_VOLTAGE)?.takeIf { it > 0 },
            temperatureTenthsC = last.number(BatteryManager.EXTRA_TEMPERATURE),
            health = when (last.number(BatteryManager.EXTRA_HEALTH)) {
                null -> null
                BatteryManager.BATTERY_HEALTH_GOOD -> BatteryReading.Health.GOOD
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> BatteryReading.Health.OVERHEAT
                BatteryManager.BATTERY_HEALTH_DEAD -> BatteryReading.Health.DEAD
                BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> BatteryReading.Health.OVER_VOLTAGE
                BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> BatteryReading.Health.FAILURE
                BatteryManager.BATTERY_HEALTH_COLD -> BatteryReading.Health.COLD
                else -> BatteryReading.Health.UNKNOWN
            },
            cycles = last.number(BatteryManager.EXTRA_CYCLE_COUNT),
            chargeUah = property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER, "charge counter"),
            energyNwh = attempt("energy counter") {
                battery?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
            }?.takeIf { it != Long.MIN_VALUE },
            fullInMs = attempt("charge time") { battery?.computeChargeTimeRemaining() }?.takeIf { it >= 0 },
            thermal = attempt("thermal status") { power?.currentThermalStatus },
            powerSave = attempt("power save") { power?.isPowerSaveMode },
        )
    }

    /** A number of the broadcast, null when the broadcast does not carry it. */
    private fun Intent?.number(name: String): Int? =
        this?.getIntExtra(name, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }

    /** A property of the battery. Android answers with the lowest number for one the device does not have. */
    private fun property(id: Int, what: String): Int? =
        attempt(what) { battery?.getIntProperty(id) }?.takeIf { it != Int.MIN_VALUE }

    private inline fun <T> attempt(what: String, block: () -> T?): T? {
        if (what in failed) return null
        return try {
            block()
        } catch (e: Exception) {
            failed += what
            RemoteLog.log("BATTERY", "unreadable what=\"$what\" error=${e.javaClass.name}: ${e.message}")
            null
        }
    }
}
