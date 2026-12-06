package hypnagogia.conflux.quest

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * What the headset says about its battery and its power at one moment. A
 * value it does not report is null.
 *
 * This file is kept apart from Android, so that it can be tested on the PC.
 * [BatteryReader] is what fills a reading in.
 */
data class BatteryReading(
    /** The level in percent. */
    val percent: Int? = null,
    val status: Status = Status.UNKNOWN,
    /** Where the power comes from, [Source.NONE] on battery. */
    val source: Source? = null,
    /**
     * The current into the battery in microamperes, negative while more
     * flows out of it. That is how Android defines it. Whether the headset
     * keeps to that sign and that unit is not known before a test.
     */
    val currentUa: Int? = null,
    /** The same as a mean, over a time the headset chooses. */
    val averageCurrentUa: Int? = null,
    val voltageMv: Int? = null,
    /** In tenths of a degree Celsius. */
    val temperatureTenthsC: Int? = null,
    val health: Health? = null,
    val cycles: Int? = null,
    /** What the battery holds, in microampere-hours. */
    val chargeUah: Int? = null,
    /** What the battery holds, in nanowatt-hours. */
    val energyNwh: Long? = null,
    /** The time until the battery is full, in milliseconds. */
    val fullInMs: Long? = null,
    /** The thermal status of Android, from 0 for none to 6 for a shutdown. */
    val thermal: Int? = null,
    val powerSave: Boolean? = null,
) {
    enum class Status(val label: String) {
        CHARGING("charging"),
        DISCHARGING("discharging"),
        NOT_CHARGING("not_charging"),
        FULL("full"),
        UNKNOWN("unknown"),
    }

    /** [label] is for the log and [shown] for the settings panel. */
    enum class Source(val label: String, val shown: String) {
        NONE("none", "None"),
        CHARGER("ac", "Charger"),
        USB("usb", "USB"),
        WIRELESS("wireless", "Wireless"),
        DOCK("dock", "Dock"),
        OTHER("other", "Other"),
    }

    enum class Health(val label: String, val shown: String) {
        GOOD("good", "Good"),
        OVERHEAT("overheat", "Overheated"),
        DEAD("dead", "Dead"),
        OVER_VOLTAGE("over_voltage", "Over voltage"),
        FAILURE("failure", "Failure"),
        COLD("cold", "Cold"),
        UNKNOWN("unknown", BatteryWatch.NOT_REPORTED),
    }

    /** Whether power comes in from outside. Where no source is named, the status has to say it. */
    val plugged: Boolean
        get() = if (source != null) source != Source.NONE else status == Status.CHARGING || status == Status.FULL
}

/**
 * Where a temperature of the battery stands. The lines are those of the
 * JEITA guideline for charging lithium-ion batteries, which chargers are
 * built to: full charging from 10 to 45 °C, less on either side of that,
 * and none below 0 or above 60 °C. Where the headset draws its own lines is
 * not known.
 */
enum class BatteryTemperature(val label: String) {
    COLD("cold"),
    NORMAL("normal"),
    WARM("warm"),
    HOT("hot"),
}

/** What about the battery is worth a warning. */
enum class BatteryWarning(val label: String) {
    NONE("none"),

    /** The headset is plugged in and its battery loses charge all the same. */
    LOSING("losing_charge"),

    /** The level is at or below the one chosen in the settings, and nothing fills the battery. */
    LOW("low"),
}

/**
 * The battery as it was last read, and what follows from it: the rate at
 * which it gains or loses charge, the warning, the texts of the settings
 * panel and the lines of the log.
 *
 * Used from the main thread only.
 */
class BatteryWatch {
    var reading: BatteryReading? = null
        private set

    /**
     * The current into the battery in milliamperes, as the mean of the last
     * half minute. The current of one moment jumps too much to be read.
     */
    var rateMa: Int? = null
        private set

    /** The headset is plugged in, and its battery gives more than it gets. */
    var losing = false
        private set

    var warning = BatteryWarning.NONE
        private set

    /** The currents of the last half minute, each with the time it was read at. */
    private val currents = ArrayDeque<Pair<Long, Int>>()
    private var pluggedBefore: Boolean? = null
    private var loggedAtMs: Long? = null

    /**
     * Takes a reading made at [atMs] and returns the lines it is worth in
     * the log. [lowPercent], [warnLosing] and [log] are what the settings say.
     */
    fun take(now: BatteryReading, atMs: Long, lowPercent: Int, warnLosing: Boolean, log: Boolean): List<String> {
        val plugged = now.plugged
        val replugged = pluggedBefore?.let { it != plugged } ?: false
        // What flowed before the cable went in or out says nothing about now.
        if (replugged || now.currentUa == null) currents.clear()
        now.currentUa?.let { currents.addLast(atMs to it) }
        while (currents.isNotEmpty() && atMs - currents.first().first > RATE_WINDOW_MS) currents.removeFirst()
        val rate = if (currents.isEmpty()) null else (currents.sumOf { it.second.toLong() } / currents.size / 1000).toInt()

        reading = now
        rateMa = rate
        losing = plugged && when {
            // Without a current the status is all there is to go by.
            rate == null -> now.status == BatteryReading.Status.DISCHARGING
            // Once it loses charge it counts as losing until the current
            // turns, so that a current near the line does not flip the warning.
            else -> rate < -STEADY_MA || (losing && rate < 0)
        }
        val was = warning
        warning = warningFor(now, lowPercent, warnLosing)

        val lines = ArrayList<String>()
        val reason = when {
            replugged -> if (plugged) "plugged_in" else "unplugged"
            loggedAtMs == null -> "start"
            atMs - (loggedAtMs ?: atMs) >= LOG_EVERY_MS -> "minute"
            else -> null
        }
        if (log && reason != null) {
            lines += logLine(reason)
            loggedAtMs = atMs
        }
        // A warning is logged whatever the settings say about the log.
        if (warning != was) {
            lines += "warning=${warning.label} was=${was.label} level=${now.percent.orNone()} rate_ma=${rate.orNone()}"
        }
        pluggedBefore = plugged
        return lines
    }

    private fun warningFor(now: BatteryReading, lowPercent: Int, warnLosing: Boolean): BatteryWarning {
        val level = now.percent
        // A low battery that is being filled needs no warning.
        val filling = now.plugged && !losing
        return when {
            lowPercent > 0 && level != null && level <= lowPercent && !filling -> BatteryWarning.LOW
            warnLosing && losing -> BatteryWarning.LOSING
            else -> BatteryWarning.NONE
        }
    }

    // --- The texts of the settings panel -----------------------------------

    fun levelText(): String = reading?.percent?.let { "$it%" } ?: NOT_REPORTED

    /** What the battery is doing, for the line under its level. */
    fun stateText(): String {
        val now = reading ?: return NOT_REPORTED
        return when {
            losing -> "Plugged in, and losing charge"
            !now.plugged ->
                if (now.source == null && now.status == BatteryReading.Status.UNKNOWN) NOT_REPORTED else "On battery"
            now.status == BatteryReading.Status.FULL -> "Full"
            now.status == BatteryReading.Status.CHARGING ->
                listOfNotNull("Charging", fullIn(now.fullInMs)).joinToString(" · ")
            else -> "Plugged in, not charging"
        }
    }

    fun sourceText(): String = reading?.source?.shown ?: NOT_REPORTED

    /** The rate in amperes, with the sign of what the battery gets. */
    fun rateText(): String {
        val ma = rateMa ?: return NOT_REPORTED
        val hundredths = (ma / 10f).roundToInt()
        val amps = String.format(Locale.ROOT, "%.2f A", abs(hundredths) / 100f)
        return when {
            hundredths > 0 -> "+$amps"
            hundredths < 0 -> "−$amps"
            else -> amps
        }
    }

    fun rateDetail(): String {
        val ma = rateMa ?: return "The headset does not say what flows into its battery."
        return when {
            losing -> "Losing charge. The headset uses more than the cable brings."
            ma < -STEADY_MA -> "Losing charge."
            ma > STEADY_MA -> "Gaining charge."
            else -> "Holding its charge."
        }
    }

    fun temperatureBand(): BatteryTemperature? {
        val tenths = reading?.temperatureTenthsC ?: return null
        return when {
            tenths < 100 -> BatteryTemperature.COLD
            tenths < 450 -> BatteryTemperature.NORMAL
            tenths < 600 -> BatteryTemperature.WARM
            else -> BatteryTemperature.HOT
        }
    }

    /** The temperature with the word for where it stands, as `43.0 °C · normal`. */
    fun temperatureText(): String {
        val tenths = reading?.temperatureTenthsC ?: return NOT_REPORTED
        return String.format(Locale.ROOT, "%.1f °C", tenths / 10f) + " · " + temperatureBand()?.label
    }

    /** What that word means for the battery. */
    fun temperatureDetail(): String = when (temperatureBand()) {
        BatteryTemperature.COLD -> "Cold. Below 10 °C a battery of this kind is charged slower, and below 0 °C not at all."
        BatteryTemperature.NORMAL -> "Normal is 10 to 45 °C. Above that a battery of this kind is charged slower or not at all."
        BatteryTemperature.WARM -> "Warm. From 45 °C a battery of this kind is charged slower or not at all."
        BatteryTemperature.HOT -> "Hot. From 60 °C a battery of this kind is not charged."
        null -> ""
    }

    fun voltageText(): String =
        reading?.voltageMv?.let { String.format(Locale.ROOT, "%.2f V", it / 1000f) } ?: NOT_REPORTED

    fun healthText(): String = reading?.health?.shown ?: NOT_REPORTED

    /** A count of zero is what a headset that does not count would say as well. */
    fun cyclesText(): String = reading?.cycles?.takeIf { it > 0 }?.toString() ?: NOT_REPORTED

    fun heatText(): String = when (reading?.thermal) {
        0 -> "Normal"
        1 -> "Light"
        2 -> "Moderate"
        3 -> "Severe"
        4 -> "Critical"
        5 -> "Emergency"
        6 -> "Shutdown"
        else -> NOT_REPORTED
    }

    fun saverText(): String = when (reading?.powerSave) {
        true -> "On"
        false -> "Off"
        null -> NOT_REPORTED
    }

    /**
     * The battery in a few words, for the header of the settings panel. A
     * warning is always said. The rest only when [always] is true, which is
     * the switch of the settings.
     */
    fun headerText(always: Boolean): String {
        val now = reading ?: return ""
        val word = when {
            warning == BatteryWarning.LOW -> "battery low"
            warning == BatteryWarning.LOSING -> "losing charge"
            !always -> return ""
            losing -> "losing charge"
            !now.plugged -> null
            now.status == BatteryReading.Status.FULL -> "full"
            now.status == BatteryReading.Status.CHARGING -> "charging"
            else -> "plugged in"
        }
        return listOfNotNull(now.percent?.let { "$it%" }, word).joinToString(" · ")
    }

    private fun fullIn(ms: Long?): String? {
        if (ms == null || ms <= 0) return null
        val minutes = ((ms + 30_000) / 60_000).coerceAtLeast(1)
        val time = when {
            minutes < 60 -> "$minutes min"
            minutes % 60 == 0L -> "${minutes / 60} h"
            else -> "${minutes / 60} h ${minutes % 60} min"
        }
        return "full in about $time"
    }

    // --- The log -----------------------------------------------------------

    /** Every value as the headset gave it, so that a test shows which of them it fills in. */
    private fun logLine(reason: String): String {
        val now = reading ?: return "reason=$reason"
        val temperature = now.temperatureTenthsC?.let { String.format(Locale.ROOT, "%.1f", it / 10f) }
        return "level=${now.percent.orNone()} status=${now.status.label} plugged=${now.source?.label.orNone()} " +
            "current_ua=${now.currentUa.orNone()} current_avg_ua=${now.averageCurrentUa.orNone()} " +
            "rate_ma=${rateMa.orNone()} losing=$losing voltage_mv=${now.voltageMv.orNone()} " +
            "temp_c=${temperature.orNone()} temp=${temperatureBand()?.label.orNone()} " +
            "health=${now.health?.label.orNone()} cycles=${now.cycles.orNone()} " +
            "charge_uah=${now.chargeUah.orNone()} energy_nwh=${now.energyNwh.orNone()} " +
            "full_in_ms=${now.fullInMs.orNone()} thermal=${now.thermal.orNone()} " +
            "power_save=${now.powerSave.orNone()} warning=${warning.label} reason=$reason"
    }

    private fun Any?.orNone(): String = this?.toString() ?: "none"

    companion object {
        /** What a row shows for a value the headset does not report. */
        const val NOT_REPORTED = "not reported"

        /** A rate within this of zero, in milliamperes, neither gains nor loses. */
        const val STEADY_MA = 50

        const val RATE_WINDOW_MS = 30_000L
        const val LOG_EVERY_MS = 60_000L
    }
}
