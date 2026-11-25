package hypnagogia.conflux.shared

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverInfoTest {

    @Test
    fun questionIsTheMagicNumberAndItsVersion() {
        // The receiver reads the same bytes in hub.rs.
        assertArrayEquals(byteArrayOf(0x43, 0x46, 0x58, 0x51, 1), ReceiverInfo.question())
    }

    @Test
    fun readsTheAnswerOfTheReceiver() {
        // The receiver writes the same line in hub.rs.
        val info = ReceiverInfo.parse("receiver=0.1.2 input=2 image=2 audio=1\n")!!
        assertEquals("0.1.2", info.version)
        assertEquals(2, info.inputProtocol)
        assertEquals(2, info.imageProtocol)
        assertEquals(1, info.audioProtocol)
    }

    @Test
    fun aReceiverFromBeforeSoundNamesNoSoundProtocol() {
        val info = ReceiverInfo.parse("receiver=0.1.1 input=2 image=2\n")!!
        assertEquals("0.1.1", info.version)
        assertNull(info.audioProtocol)
    }

    @Test
    fun skipsWhatItDoesNotKnowAndToleratesWhatIsMissing() {
        val info = ReceiverInfo.parse("name=desk receiver=0.3.0 later")!!
        assertEquals("0.3.0", info.version)
        assertNull(info.inputProtocol)
        assertNull(info.imageProtocol)
    }

    @Test
    fun anAnswerWithoutAVersionIsNoAnswer() {
        assertNull(ReceiverInfo.parse(""))
        assertNull(ReceiverInfo.parse("input=2 image=2"))
        assertNull(ReceiverInfo.parse("receiver="))
    }

    @Test
    fun theSameSeriesIsTheSameFirstTwoNumbers() {
        assertTrue(ReceiverInfo.sameSeries("0.1.0", "0.1.9"))
        assertTrue(ReceiverInfo.sameSeries("v0.1.0", "0.1.12"))
        assertFalse(ReceiverInfo.sameSeries("0.1.9", "0.2.0"))
        assertFalse(ReceiverInfo.sameSeries("0.1.9", "1.1.9"))
    }
}
