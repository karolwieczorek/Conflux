package hypnagogia.conflux.quest

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StoredTest {

    @Test
    fun monitorsSurviveStoring() {
        val stored = Stored.encodeMonitors(
            listOf(KnownMonitor(1920, 1080, primary = true), KnownMonitor(1680, 1050, primary = false)),
        )
        assertEquals("1920x1080p 1680x1050", stored)

        val read = Stored.decodeMonitors(stored)
        assertEquals(2, read.size)
        assertEquals(1920, read[0].width)
        assertEquals(1080, read[0].height)
        assertTrue(read[0].primary)
        assertEquals(1680, read[1].width)
        assertEquals(1050, read[1].height)
        assertFalse(read[1].primary)
    }

    @Test
    fun noMonitorsAreStoredAsNothing() {
        assertEquals("", Stored.encodeMonitors(emptyList()))
        assertTrue(Stored.decodeMonitors("").isEmpty())
        assertTrue(Stored.decodeMonitors(null).isEmpty())
    }

    @Test
    fun aDamagedListOfMonitorsIsNoList() {
        // Half a list would number the monitors wrongly, so none is better.
        assertTrue(Stored.decodeMonitors("1920x1080p 1680").isEmpty())
        assertTrue(Stored.decodeMonitors("1920x1080 axb").isEmpty())
        assertTrue(Stored.decodeMonitors("0x1080").isEmpty())
        assertTrue(Stored.decodeMonitors("1920x1080x3").isEmpty())
    }

    @Test
    fun indexesAreStoredInOrder() {
        assertEquals("0,2,5", Stored.encodeIndexes(setOf(5, 0, 2)))
        assertEquals(setOf(0, 2, 5), Stored.decodeIndexes("0,2,5"))
    }

    @Test
    fun noIndexIsDifferentFromNothingStored() {
        // Every monitor switched off is a choice, and is stored as an empty text.
        assertEquals("", Stored.encodeIndexes(emptySet()))
        assertTrue(Stored.decodeIndexes("").isEmpty())
    }

    @Test
    fun whatIsNoIndexIsLeftOut() {
        assertEquals(setOf(1, 3), Stored.decodeIndexes("1, x, -2, 3"))
    }

    @Test
    fun aPlaceSurvivesStoring() {
        val place = floatArrayOf(0.5f, 1.3f, -1.6f, 0.92f, 0f, 0.39f, 0f)
        assertArrayEquals(place, Stored.decodeFloats(Stored.encodeFloats(place), 7), 0f)
    }

    @Test
    fun aPlaceWithTheWrongCountOfNumbersIsNone() {
        assertNull(Stored.decodeFloats("1.0 2.0 3.0", 7))
        assertNull(Stored.decodeFloats(null, 7))
        assertNull(Stored.decodeFloats("1 2 3 4 5 6 seven", 7))
        assertNull(Stored.decodeFloats("1 2 3 4 5 6 NaN", 7))
    }
}
