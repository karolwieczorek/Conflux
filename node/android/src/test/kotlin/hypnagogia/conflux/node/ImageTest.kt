package hypnagogia.conflux.node

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Notes what the feed asks of the encoder, and is one the test works by hand. */
internal class FakeSource : ImageFeed.Source {
    @Volatile var refusal: String? = null
    val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
    override fun refusal() = refusal
    override fun encode(request: ImageRequest) {
        asked += "encode ${request.fps} ${request.bitrateKbps}"
    }

    override fun rest() {
        asked += "rest"
    }

    override fun requestKeyframe() {
        asked += "keyframe"
    }
}

internal fun picture(keyframe: Boolean, vararg data: Byte) =
    Packet.Picture(keyframe, ImageProtocol.picture(keyframe, 0x01020304, ByteBuffer.wrap(data)))

class ImageTest {
    private val source = FakeSource()
    private val feed = ImageFeed(source)
    private val request = ImageRequest(60, 12_000)
    private val config = byteArrayOf(0, 0, 0, 1, 0x67)

    private fun read(vararg bytes: Int) =
        ImageProtocol.readRequest(DataInputStream(ByteArrayInputStream(ByteArray(bytes.size) { bytes[it].toByte() })))

    @Test
    fun readsWhatARemoteAsksFor() {
        assertEquals(ImageRequest(60, 12_000), read(0, 0, 0, 0, 0, 0))
        // A monitor this node does not have, 1 picture per second, 4000 kbit/s.
        assertEquals(ImageRequest(1, 4_000), read(3, 1, 0xA0, 0x0F, 0, 0))
        assertEquals(ImageRequest(120, 100_000), read(0, 255, 0xFF, 0xFF, 0xFF, 0xFF))
        assertEquals(ImageRequest(30, 500), read(0, 30, 1, 0, 0, 0))
    }

    @Test
    fun writesTheMessagesOfTheProtocol() {
        // One monitor, the first shown, 1080 by 2400, primary.
        assertArrayEquals(byteArrayOf(5, 1, 0, 0x38, 0x04, 0x60, 0x09, 1), ImageProtocol.monitors(1080, 2400))
        assertArrayEquals(byteArrayOf(1, 1, 5, 0, 0, 0) + config, ImageProtocol.config(config))
        // Only what lies between the position and the limit of the buffer.
        val data = ByteBuffer.wrap(byteArrayOf(9, 7, 8, 9)).apply { position(1); limit(3) }
        assertArrayEquals(byteArrayOf(2, 1, 4, 3, 2, 1, 2, 0, 0, 0, 7, 8), ImageProtocol.picture(true, 0x01020304, data))
        assertEquals(0, ImageProtocol.picture(false, 0, ByteBuffer.allocate(0))[1].toInt())
        assertArrayEquals(byteArrayOf(3, 2, 0, 'n'.code.toByte(), 'o'.code.toByte()), ImageProtocol.error("no"))
        assertArrayEquals(byteArrayOf(4), ImageProtocol.keepAlive())
    }

    @Test
    fun encodesOnlyWhileSomebodyWatches() {
        val one = feed.watch(request)
        assertEquals(listOf("encode 60 12000"), source.asked)
        // Another remote gets the same stream, which starts again for it.
        val other = feed.watch(ImageRequest(1, 20_000))
        feed.leave(other)
        feed.leave(one)
        feed.leave(one)
        assertEquals(listOf("encode 60 12000", "encode 60 20000", "encode 60 12000", "rest"), source.asked)
        feed.restart()
        assertEquals(4, source.asked.size)
    }

    @Test
    fun givesARemoteItsStreamFromTheStart() {
        val one = feed.watch(request)
        // A picture of a stream that began before this remote came.
        feed.picture(picture(true, 1))
        assertNull(one.next(0))

        feed.begin(1080, 2400, config)
        feed.picture(picture(true, 2))
        feed.picture(picture(false, 3))
        assertEquals(1080, (one.next(0) as Packet.Begin).width)
        assertTrue((one.next(0) as Packet.Picture).keyframe)

        // The phone was turned: what still waited is of no use any more.
        feed.begin(2400, 1080, config)
        assertEquals(2400, (one.next(0) as Packet.Begin).width)
        assertNull(one.next(0))
    }

    @Test
    fun dropsUpToTheNextKeyframeWhenTheNetworkIsSlow() {
        val slow = feed.watch(request)
        feed.begin(1080, 2400, config)
        feed.picture(picture(true, 1))
        repeat(40) { feed.picture(picture(false, 2)) }
        // The queue holds 30: the beginning, the keyframe and 28 of the others.
        assertEquals(12, slow.dropped)
        assertTrue(slow.lost)

        repeat(5) { slow.next(0) }
        // There is room again, but this one refers to pictures that are gone.
        feed.picture(picture(false, 3))
        assertEquals(13, slow.dropped)
        feed.picture(picture(true, 4))
        assertFalse(slow.lost)
        feed.picture(picture(false, 5))
        assertEquals(13, slow.dropped)
        assertEquals(27, generateSequence { slow.next(0) }.count())
    }

    @Test
    fun waitsForTheNewStreamAfterARestart() {
        val one = feed.watch(request)
        feed.begin(1080, 2400, config)
        feed.restart()
        assertEquals(listOf("encode 60 12000", "encode 60 12000"), source.asked)
        one.next(0)
        // Still from the encoder that is about to go.
        feed.picture(picture(false, 1))
        assertNull(one.next(0))
        feed.begin(2400, 1080, config)
        assertTrue(one.next(0) is Packet.Begin)
    }

    @Test
    fun saysWhyThereIsNoImage() {
        source.refusal = "not approved"
        assertEquals("not approved", (feed.watch(request).next(0) as Packet.End).reason)
        assertTrue(source.asked.isEmpty())
        assertEquals(0, feed.watching)

        source.refusal = null
        val one = feed.watch(request)
        feed.begin(1080, 2400, config)
        feed.end("the phone was locked")
        assertEquals("the phone was locked", (one.next(0) as Packet.End).reason)
        assertEquals(0, feed.watching)
        // Nothing is left to stop: the capture ended by itself.
        feed.leave(one)
        assertEquals(1, source.asked.size)
    }

    @Test
    fun findsTheLargestPictureTheEncoderTakes() {
        assertEquals(PictureSize(1080, 2400), PictureSize.fit(1080, 2400, 2) { _, _ -> true })
        // Uneven sides become even ones.
        assertEquals(PictureSize(1080, 2412), PictureSize.fit(1081, 2413, 2) { _, _ -> true })
        val limited = PictureSize.fit(1440, 3200, 16) { width, height -> width <= 1920 && height <= 1920 }!!
        assertTrue("$limited", limited.height in 1800..1920 && limited.width % 16 == 0 && limited.height % 16 == 0)
        assertEquals(3200.0 / 1440, limited.height.toDouble() / limited.width, 0.05)
        assertNull(PictureSize.fit(1080, 2400, 2) { _, _ -> false })
        assertSame(null, PictureSize.fit(1, 1, 2) { _, _ -> true })
    }
}
