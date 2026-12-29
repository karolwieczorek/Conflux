package hypnagogia.conflux.quest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessorWatchTest {

    /** A sample whose threads are given as number, name and time. Thread 1 is the main one. */
    private fun sample(atMs: Long, appMs: Long, vararg threads: Triple<Int, String, Long>) = ProcessorSample(
        atMs,
        appMs,
        threads.associate { it.first to ThreadTime(it.second, it.third, main = it.first == 1) },
        cores = 8,
    )

    @Test
    fun oneSampleIsNoMeasurement() {
        val watch = ProcessorWatch()
        assertNull(watch.take(sample(0, 1_000), log = true))
        assertNull(watch.percent)
        assertEquals("measuring", watch.percentText())
        assertEquals("", watch.partsText())
    }

    @Test
    fun theShareIsProcessorTimeOverTime() {
        val watch = ProcessorWatch()
        watch.take(sample(0, 1_000), log = false)
        watch.take(sample(5_000, 4_100), log = false)
        assertEquals(62, watch.percent)
        assertEquals("62%", watch.percentText())
        assertEquals("Of one core, as the mean of the last half minute. The headset has 8 cores.", watch.percentDetail())
    }

    @Test
    fun anAppThatKeepsTwoCoresBusyUsesTwoHundredPercent() {
        val watch = ProcessorWatch()
        watch.take(sample(0, 0), log = false)
        watch.take(sample(5_000, 10_000), log = false)
        assertEquals(200, watch.percent)
    }

    @Test
    fun theShareIsTheMeanOfTheLastHalfMinute() {
        val watch = ProcessorWatch()
        watch.take(sample(0, 0), log = false)
        // Busy for five seconds, then idle.
        for (second in 5..30 step 5) watch.take(sample(second * 1_000L, 5_000), log = false)
        assertEquals(17, watch.percent)
        // The busy seconds are older than half a minute by now.
        watch.take(sample(35_000, 5_000), log = false)
        assertEquals(0, watch.percent)
    }

    @Test
    fun threadsAreGroupedByWhatTheyDo() {
        fun group(name: String) = ProcessorWatch.groupOf(name, main = false)
        // The names as the system keeps them: fifteen characters.
        assertEquals("Picture of PC 1, monitor 2", group("pc=1 monitor=2 "))
        assertEquals("Picture of PC 1", group("pc=1 video-link"))
        assertEquals("Sound", group("pc=2 audio-link"))
        assertEquals("Sound", group("AudioTrack"))
        assertEquals("Input and logs", group("pc=1 input-repl"))
        assertEquals("Input and logs", group("remote-log"))
        assertEquals("Main thread", ProcessorWatch.groupOf("a.conflux.quest", main = true))
        // A thread of another kind goes by its name, and the threads of a pool count as one.
        assertEquals("RenderThread", group("RenderThread"))
        assertEquals("Binder:#_#", group("Binder:12345_3"))
    }

    @Test
    fun thePartsAndTheRestAddUpToTheWhole() {
        val watch = ProcessorWatch()
        watch.take(
            sample(
                0, 0,
                Triple(1, "a.conflux.quest", 0L),
                Triple(2, "pc=1 monitor=1 ", 0L),
                Triple(3, "pc=1 monitor=1 ", 0L),
                Triple(4, "RenderThread", 0L),
            ),
            log = false,
        )
        watch.take(
            sample(
                10_000, 6_200,
                Triple(1, "a.conflux.quest", 1_900L),
                // The link and the output of one monitor are one part.
                Triple(2, "pc=1 monitor=1 ", 800L),
                Triple(3, "pc=1 monitor=1 ", 600L),
                Triple(4, "RenderThread", 500L),
                // Started after the first sample.
                Triple(5, "pc=1 audio-link", 400L),
            ),
            log = false,
        )
        assertEquals(62, watch.percent)
        assertEquals(
            "Main thread · 19%\nPicture of PC 1, monitor 1 · 14%\nRenderThread · 5%\nSound · 4%\nRest · 20%",
            watch.partsText(),
        )
    }

    @Test
    fun aLineOfProcIsReadForItsNameAndItsTimes() {
        assertEquals(
            "pc=1 monitor=2 " to 300L,
            ProcessorWatch.parseStat("1234 (pc=1 monitor=2 ) S 1 2 3 4 5 6 7 8 9 10 250 50 0 0 20 0 1 0 99"),
        )
        // A name may hold brackets and spaces.
        assertEquals("Thread (x) 1" to 10L, ProcessorWatch.parseStat("77 (Thread (x) 1) R 0 0 0 0 0 0 0 0 0 0 7 3 0 0"))
        assertNull(ProcessorWatch.parseStat(""))
        assertNull(ProcessorWatch.parseStat("77 (short) R 0 0"))
        assertNull(ProcessorWatch.parseStat("no brackets at all"))
    }

    @Test
    fun theLogGetsALineAMinute() {
        val watch = ProcessorWatch()
        assertNull(watch.take(sample(0, 0, Triple(1, "a.conflux.quest", 0L)), log = true))
        val first = watch.take(sample(5_000, 3_100, Triple(1, "a.conflux.quest", 1_000L)), log = true)
        assertEquals("app_pct=62 cores=8 window_s=5 parts=\"Main thread=20\"", first)
        assertNull(watch.take(sample(10_000, 6_200, Triple(1, "a.conflux.quest", 2_000L)), log = true))
        val second = watch.take(sample(65_000, 40_300, Triple(1, "a.conflux.quest", 13_000L)), log = true)
        assertTrue(second, second!!.startsWith("app_pct="))
        // With the log switched off in the settings there is none.
        assertNull(ProcessorWatch().apply { take(sample(0, 0), log = false) }.take(sample(5_000, 100), log = false))
    }
}
