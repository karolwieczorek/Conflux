package hypnagogia.conflux.mouseprobe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InputQueueTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun encodesTheSampleBytes() {
        // The same bytes are decoded on the receiver side in input.rs.
        val queue = InputQueue()
        queue.move(-5, 12)
        queue.button(InputProtocol.BUTTON_LEFT, true)
        queue.button(InputProtocol.BUTTON_RIGHT, false)
        queue.scroll(-120, 120)
        queue.releaseAll()
        queue.ping(0x1234)
        queue.key(30, true)
        queue.key(100, false)

        val expected = bytes(
            1, 0xFB, 0xFF, 0x0C, 0x00,
            2, 1, 1,
            2, 2, 0,
            3, 0x88, 0xFF, 0x78, 0x00,
            4,
            5, 0x34, 0x12,
            6, 0x1E, 0x00, 1,
            6, 0x64, 0x00, 0,
        )
        assertArrayEquals(expected, queue.drain())
    }

    @Test
    fun mergesMovementThatHasNotBeenSent() {
        val queue = InputQueue()
        queue.move(1, 2)
        queue.move(3, -4)
        assertArrayEquals(bytes(1, 0x04, 0x00, 0xFE, 0xFF), queue.drain())
    }

    @Test
    fun keepsTheOrderOfMovementAndButtons() {
        val queue = InputQueue()
        queue.move(1, 0)
        queue.button(InputProtocol.BUTTON_LEFT, true)
        queue.move(2, 0)
        queue.move(3, 0)
        val expected = bytes(
            1, 0x01, 0x00, 0x00, 0x00,
            2, 1, 1,
            1, 0x05, 0x00, 0x00, 0x00,
        )
        assertArrayEquals(expected, queue.drain())
    }

    @Test
    fun keepsKeysInOrderAndDoesNotMergeRepeats() {
        val queue = InputQueue()
        queue.move(1, 0)
        queue.key(29, true)
        queue.key(105, true)
        queue.key(105, true)
        queue.move(2, 0)
        val expected = bytes(
            1, 0x01, 0x00, 0x00, 0x00,
            6, 0x1D, 0x00, 1,
            6, 0x69, 0x00, 1,
            6, 0x69, 0x00, 1,
            1, 0x02, 0x00, 0x00, 0x00,
        )
        assertArrayEquals(expected, queue.drain())
    }

    @Test
    fun skipsZeroMovementAndZeroScroll() {
        val queue = InputQueue()
        queue.move(0, 0)
        queue.scroll(0, 0)
        assertTrue(queue.isEmpty)
        assertEquals(0, queue.drain().size)
    }

    @Test
    fun startsANewMessageWhenMergedMovementWouldOverflow() {
        val queue = InputQueue()
        queue.move(30_000, 0)
        queue.move(30_000, 0)
        val expected = bytes(
            1, 0x30, 0x75, 0x00, 0x00,
            1, 0x30, 0x75, 0x00, 0x00,
        )
        assertArrayEquals(expected, queue.drain())
    }

    @Test
    fun isEmptyAfterDrainAndAfterClear() {
        val queue = InputQueue()
        queue.move(1, 1)
        queue.drain()
        assertTrue(queue.isEmpty)

        queue.move(1, 1)
        queue.button(InputProtocol.BUTTON_LEFT, true)
        queue.clear()
        assertTrue(queue.isEmpty)
        assertEquals(0, queue.drain().size)
    }

    @Test
    fun handshakeIsTheMagicNumberAndTheVersion() {
        assertArrayEquals(bytes(0x43, 0x46, 0x58, 0x49, 2), InputProtocol.handshake())
    }

    @Test
    fun imageRequestIsTheMagicNumberTheVersionAndThreeFields() {
        // The receiver reads the same layout in video.rs.
        assertArrayEquals(bytes(0x43, 0x46, 0x58, 0x56, 2, 0, 0, 0, 0, 0, 0), VideoProtocol.request(0, 0, 0))
        assertArrayEquals(
            bytes(0x43, 0x46, 0x58, 0x56, 2, 1, 30, 0x40, 0x1F, 0, 0),
            VideoProtocol.request(monitor = 1, fps = 30, bitrateKbps = 8_000),
        )
    }

    @Test
    fun readsTheIdOfAPingReply() {
        assertEquals(0x1234, InputProtocol.replyId(bytes(5, 0x34, 0x12)))
        assertEquals(0xFFFF, InputProtocol.replyId(bytes(5, 0xFF, 0xFF)))
        assertNull(InputProtocol.replyId(bytes(1, 0x34, 0x12)))
        assertNull(InputProtocol.replyId(bytes(5, 0x34)))
    }
}
