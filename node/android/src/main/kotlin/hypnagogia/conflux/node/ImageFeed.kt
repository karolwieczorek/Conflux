package hypnagogia.conflux.node

import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** What a remote that watches is to be sent next. */
sealed class Packet {
    /** A new stream begins: another size, or the same one from a new encoder. */
    class Begin(val width: Int, val height: Int, val config: ByteArray) : Packet()

    /** One picture, as the message that carries it. */
    class Picture(val keyframe: Boolean, val message: ByteArray) : Packet()

    /** There is no image any more, for the reason given. */
    class End(val reason: String) : Packet()
}

/** One remote that watches, and the pictures that wait for its network. */
class Watcher(val request: ImageRequest) {
    private val queue = LinkedBlockingDeque<Packet>()

    /** False until the first stream made for this remote begins. */
    private var begun = false

    /**
     * Whether pictures were dropped and none was sent since. The next ones refer
     * to those that are gone, so nothing can be shown until a keyframe.
     */
    @Volatile
    var lost = false
        private set

    /** Pictures dropped because the network could not keep up. */
    @Volatile
    var dropped = 0
        private set

    val isEmpty: Boolean get() = queue.isEmpty()

    /** The next thing to send, or null when there is none for [timeoutMs]. */
    fun next(timeoutMs: Long): Packet? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    @Synchronized
    internal fun begin(packet: Packet.Begin) {
        // What still waits belongs to the stream before.
        queue.clear()
        queue += packet
        begun = true
        lost = false
    }

    @Synchronized
    internal fun picture(packet: Packet.Picture) {
        if (!begun) return
        if ((lost && !packet.keyframe) || queue.size >= QUEUE_PICTURES) {
            lost = true
            dropped++
            return
        }
        lost = false
        queue += packet
    }

    @Synchronized
    internal fun end(packet: Packet.End) {
        queue.clear()
        queue += packet
        begun = false
    }

    /** From here on only a new stream is of use. */
    @Synchronized
    internal fun awaitStream() {
        begun = false
        lost = false
    }

    private companion object {
        /**
         * How many pictures may wait for the network. When more pile up, they
         * are dropped up to the next keyframe, so that the image stays current
         * instead of falling behind.
         */
        const val QUEUE_PICTURES = 30
    }
}

/**
 * Brings the pictures of the one screen to every remote that watches it.
 *
 * Android lets an app capture into one surface for each approval, so there is
 * one encoder for all remotes. It runs while somebody watches. A remote that
 * comes later needs a stream from its start, and so all of them get a new one:
 * the protocol allows that at any time, and it costs the others half a second.
 */
class ImageFeed(private val source: Source) {

    /** The capture and the encoder. None of these waits for the work to be done. */
    interface Source {
        /** Why there can be no image now, in words for the user of the remote. Null when there can. */
        fun refusal(): String?

        /** Starts a new stream in place of the one that runs, if one does. */
        fun encode(request: ImageRequest)

        /** Captures and encodes nothing from here on. */
        fun rest()

        /** Asks for a keyframe with the next picture. */
        fun requestKeyframe()
    }

    private val watchers = ArrayList<Watcher>()

    /** Pictures and bytes made since the app started, for the screen and the log. */
    val pictures = AtomicLong()
    val bytes = AtomicLong()

    val watching: Int @Synchronized get() = watchers.size

    val dropped: Int @Synchronized get() = watchers.sumOf { it.dropped }

    @Synchronized
    fun watch(request: ImageRequest): Watcher {
        val watcher = Watcher(request)
        val refusal = source.refusal()
        if (refusal != null) {
            watcher.end(Packet.End(refusal))
            return watcher
        }
        watchers += watcher
        source.encode(wanted())
        return watcher
    }

    @Synchronized
    fun leave(watcher: Watcher) {
        val before = wanted()
        if (!watchers.remove(watcher)) return
        when {
            watchers.isEmpty() -> source.rest()
            wanted() != before -> source.encode(wanted())
        }
    }

    /** Starts the stream again, for example because the phone was turned. */
    @Synchronized
    fun restart() {
        if (watchers.isEmpty()) return
        for (watcher in watchers) watcher.awaitStream()
        source.encode(wanted())
    }

    fun requestKeyframe() = source.requestKeyframe()

    /** From the encoder: a stream begins. */
    @Synchronized
    fun begin(width: Int, height: Int, config: ByteArray) {
        val packet = Packet.Begin(width, height, config)
        for (watcher in watchers) watcher.begin(packet)
    }

    /** From the encoder: a picture of the stream that began last. */
    @Synchronized
    fun picture(packet: Packet.Picture) {
        pictures.incrementAndGet()
        bytes.addAndGet(packet.message.size.toLong())
        for (watcher in watchers) watcher.picture(packet)
    }

    /** From the capture: there is no image any more. */
    @Synchronized
    fun end(reason: String) {
        val packet = Packet.End(reason)
        for (watcher in watchers) watcher.end(packet)
        watchers.clear()
    }

    /** One stream serves everybody, so it is the best that anybody asked for. */
    private fun wanted() = ImageRequest(
        fps = watchers.maxOfOrNull { it.request.fps } ?: 0,
        bitrateKbps = watchers.maxOfOrNull { it.request.bitrateKbps } ?: 0,
    )
}
