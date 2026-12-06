package hypnagogia.conflux.quest

import hypnagogia.conflux.quest.BatteryReading.Source
import hypnagogia.conflux.quest.BatteryReading.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryWatchTest {

    /** A watch that took one reading, with the settings as they are at first. */
    private fun watchOf(reading: BatteryReading, lowPercent: Int = 20, warnLosing: Boolean = true): BatteryWatch =
        BatteryWatch().apply { take(reading, 0, lowPercent, warnLosing, log = true) }

    private fun plugged(percent: Int, currentMa: Int, status: Status = Status.CHARGING) =
        BatteryReading(percent = percent, status = status, source = Source.USB, currentUa = currentMa * 1000)

    private fun onBattery(percent: Int) =
        BatteryReading(percent = percent, status = Status.DISCHARGING, source = Source.NONE, currentUa = -1_900_000)

    @Test
    fun aChargingHeadsetSaysSo() {
        val watch = watchOf(plugged(84, 420).copy(fullInMs = 70 * 60_000L))
        assertEquals("84%", watch.levelText())
        assertEquals("Charging · full in about 1 h 10 min", watch.stateText())
        assertEquals("USB", watch.sourceText())
        assertEquals("+0.42 A", watch.rateText())
        assertEquals("Gaining charge.", watch.rateDetail())
        assertEquals(BatteryWarning.NONE, watch.warning)
        assertEquals("84% · charging", watch.headerText(always = true))
        // With the switch of the settings off, the header says only a warning.
        assertEquals("", watch.headerText(always = false))
    }

    @Test
    fun theTimeUntilFullIsSaidInHoursAndMinutes() {
        fun state(minutes: Long) = watchOf(plugged(50, 400).copy(fullInMs = minutes * 60_000L)).stateText()
        assertEquals("Charging · full in about 45 min", state(45))
        assertEquals("Charging · full in about 2 h", state(120))
        // The headset has no time to give.
        assertEquals("Charging", watchOf(plugged(50, 400)).stateText())
        assertEquals("Full", watchOf(plugged(100, 0, Status.FULL)).stateText())
        assertEquals("Plugged in, not charging", watchOf(plugged(80, 0, Status.NOT_CHARGING)).stateText())
    }

    @Test
    fun pluggedInAndLosingChargeIsAWarning() {
        val watch = watchOf(plugged(61, -350))
        assertTrue(watch.losing)
        assertEquals(BatteryWarning.LOSING, watch.warning)
        assertEquals("Plugged in, and losing charge", watch.stateText())
        assertEquals("−0.35 A", watch.rateText())
        assertEquals("Losing charge. The headset uses more than the cable brings.", watch.rateDetail())
        assertEquals("61% · losing charge", watch.headerText(always = true))
        assertEquals("61% · losing charge", watch.headerText(always = false))
    }

    @Test
    fun losingChargeIsNoWarningWhenTheSettingsSaySo() {
        val watch = watchOf(plugged(61, -350), warnLosing = false)
        assertTrue(watch.losing)
        assertEquals(BatteryWarning.NONE, watch.warning)
        assertEquals("61% · losing charge", watch.headerText(always = true))
        assertEquals("", watch.headerText(always = false))
    }

    @Test
    fun onBatteryIsNoWarningUntilTheBatteryIsLow() {
        val high = watchOf(onBattery(47))
        assertFalse(high.losing)
        assertEquals(BatteryWarning.NONE, high.warning)
        assertEquals("On battery", high.stateText())
        assertEquals("None", high.sourceText())
        assertEquals("Losing charge.", high.rateDetail())
        assertEquals("47%", high.headerText(always = true))

        val low = watchOf(onBattery(20))
        assertEquals(BatteryWarning.LOW, low.warning)
        assertEquals("20% · battery low", low.headerText(always = false))

        assertEquals(BatteryWarning.NONE, watchOf(onBattery(20), lowPercent = 10).warning)
        assertEquals(BatteryWarning.NONE, watchOf(onBattery(3), lowPercent = 0).warning)
    }

    @Test
    fun aLowBatteryThatIsBeingFilledIsNoWarning() {
        assertEquals(BatteryWarning.NONE, watchOf(plugged(12, 800)).warning)
        // Plugged in and losing charge all the same: low is the graver of the two.
        assertEquals(BatteryWarning.LOW, watchOf(plugged(12, -300)).warning)
        assertEquals(BatteryWarning.LOW, watchOf(plugged(12, -300), warnLosing = false).warning)
    }

    @Test
    fun theRateIsTheMeanOfTheLastHalfMinute() {
        val watch = BatteryWatch()
        watch.take(plugged(50, 400), 0, 20, true, true)
        assertEquals(400, watch.rateMa)
        watch.take(plugged(50, 200), 2_000, 20, true, true)
        assertEquals(300, watch.rateMa)
        // Both of them are older than half a minute by now.
        watch.take(plugged(50, 100), 40_000, 20, true, true)
        assertEquals(100, watch.rateMa)
    }

    @Test
    fun theRateStartsAgainWhenTheCableGoesInOrOut() {
        val watch = BatteryWatch()
        watch.take(onBattery(50), 0, 20, true, true)
        watch.take(plugged(50, 400), 2_000, 20, true, true)
        assertEquals(400, watch.rateMa)
    }

    @Test
    fun aCurrentNearTheLineDoesNotFlipTheWarning() {
        val watch = BatteryWatch()
        watch.take(plugged(60, -100), 0, 20, true, true)
        assertTrue(watch.losing)
        // Less than before, and still out of the battery.
        watch.take(plugged(60, -30), 40_000, 20, true, true)
        assertTrue(watch.losing)
        watch.take(plugged(60, 10), 80_000, 20, true, true)
        assertFalse(watch.losing)

        // So small a current does not start the warning.
        assertFalse(watchOf(plugged(60, -30)).losing)
        assertEquals("Holding its charge.", watchOf(plugged(60, -30)).rateDetail())
    }

    @Test
    fun withoutACurrentTheStatusSaysWhetherItLosesCharge() {
        val discharging = BatteryReading(percent = 60, status = Status.DISCHARGING, source = Source.USB)
        assertTrue(watchOf(discharging).losing)
        assertNull(watchOf(discharging).rateMa)

        val charging = BatteryReading(percent = 60, status = Status.CHARGING, source = Source.USB)
        assertFalse(watchOf(charging).losing)
    }

    @Test
    fun whatTheHeadsetDoesNotReportIsSaidSo() {
        val watch = watchOf(BatteryReading())
        val missing = BatteryWatch.NOT_REPORTED
        assertEquals(missing, watch.levelText())
        assertEquals(missing, watch.stateText())
        assertEquals(missing, watch.sourceText())
        assertEquals(missing, watch.rateText())
        assertEquals(missing, watch.temperatureText())
        assertEquals(missing, watch.voltageText())
        assertEquals(missing, watch.healthText())
        assertEquals(missing, watch.cyclesText())
        assertEquals(missing, watch.heatText())
        assertEquals(missing, watch.saverText())
        assertEquals("", watch.headerText(always = true))
        assertEquals(BatteryWarning.NONE, watch.warning)

        // Before the first reading it is the same.
        assertEquals(missing, BatteryWatch().levelText())
        assertEquals("", BatteryWatch().headerText(always = true))
    }

    @Test
    fun theDetailsAreWrittenWithTheirUnits() {
        val watch = watchOf(
            plugged(84, 420).copy(
                temperatureTenthsC = 345,
                voltageMv = 4210,
                health = BatteryReading.Health.GOOD,
                cycles = 212,
                thermal = 1,
                powerSave = false,
            ),
        )
        assertEquals("34.5 °C · normal", watch.temperatureText())
        assertEquals("4.21 V", watch.voltageText())
        assertEquals("Good", watch.healthText())
        assertEquals("212", watch.cyclesText())
        assertEquals("Light", watch.heatText())
        assertEquals("Off", watch.saverText())
        // A headset that does not count its cycles says zero as well.
        assertEquals(BatteryWatch.NOT_REPORTED, watchOf(plugged(84, 420).copy(cycles = 0)).cyclesText())
    }

    @Test
    fun theTemperatureIsPlacedOnTheScaleOfCharging() {
        fun at(tenths: Int) = watchOf(plugged(84, 420).copy(temperatureTenthsC = tenths))
        assertEquals(BatteryTemperature.COLD, at(99).temperatureBand())
        assertEquals(BatteryTemperature.NORMAL, at(100).temperatureBand())
        assertEquals(BatteryTemperature.NORMAL, at(449).temperatureBand())
        assertEquals(BatteryTemperature.WARM, at(450).temperatureBand())
        assertEquals(BatteryTemperature.WARM, at(599).temperatureBand())
        assertEquals(BatteryTemperature.HOT, at(600).temperatureBand())

        // What the first test on the headset showed.
        assertEquals("43.0 °C · normal", at(430).temperatureText())
        assertEquals("46.0 °C · warm", at(460).temperatureText())
        assertTrue(at(460).temperatureDetail().startsWith("Warm."))
        assertEquals("-5.0 °C · cold", at(-50).temperatureText())

        val unknown = watchOf(plugged(84, 420))
        assertNull(unknown.temperatureBand())
        assertEquals("", unknown.temperatureDetail())
    }

    @Test
    fun theLogGetsALineAtTheStartEveryMinuteAndWithTheCable() {
        val watch = BatteryWatch()
        val start = watch.take(plugged(84, 420), 0, 20, true, true)
        assertEquals(1, start.size)
        assertTrue(start[0], start[0].startsWith("level=84 status=charging plugged=usb current_ua=420000 "))
        assertTrue(start[0], start[0].endsWith("warning=none reason=start"))
        // What the headset does not report is written as none.
        assertTrue(start[0], start[0].contains("cycles=none"))

        assertTrue(watch.take(plugged(84, 420), 2_000, 20, true, true).isEmpty())
        assertTrue(watch.take(plugged(84, 420), 60_000, 20, true, true).single().endsWith("reason=minute"))
        assertTrue(watch.take(onBattery(84), 62_000, 20, true, true).single().endsWith("reason=unplugged"))
        assertTrue(watch.take(plugged(84, 420), 64_000, 20, true, true).single().endsWith("reason=plugged_in"))
    }

    @Test
    fun aWarningIsLoggedWhateverTheSettingsSayAboutTheLog() {
        val watch = BatteryWatch()
        assertTrue(watch.take(onBattery(47), 0, 20, true, log = false).isEmpty())
        assertEquals(
            listOf("warning=low was=none level=20 rate_ma=-1900"),
            watch.take(onBattery(20), 2_000, 20, true, log = false),
        )
        assertTrue(watch.take(onBattery(19), 4_000, 20, true, log = false).isEmpty())
        // Switching the warning off in the settings ends it.
        assertEquals(
            listOf("warning=none was=low level=19 rate_ma=-1900"),
            watch.take(onBattery(19), 6_000, 0, true, log = false),
        )
    }
}
