package hypnagogia.conflux.node

import java.io.DataInputStream
import java.io.IOException

/** Serves the image connections of docs/image-protocol.md from [feed]. */
class ImageChannel(private val feed: ImageFeed) {

    /** The reason of the last refusal, so that a remote that asks every second fills no log. */
    @Volatile
    private var refused: String? = null

    fun serve(connection: Connection) {
        val peer = connection.peer
        val out = connection.socket.outputStream
        val input = DataInputStream(connection.socket.inputStream)
        val version = input.readUnsignedByte()
        if (version != ImageProtocol.VERSION) {
            val text = "This remote uses version $version of the image protocol, and this node needs ${ImageProtocol.VERSION}"
            NodeLog.log("IMAGE", "refused $peer: $text")
            out.send(ImageProtocol.error(text))
            return
        }
        val request = ImageProtocol.readRequest(input)
        val watcher = feed.watch(request)
        var pictures = 0
        var size = ""
        val reason = try {
            while (true) {
                val packet = watcher.next(KEEP_ALIVE_MS)
                if (connection.link.cut) break
                when (packet) {
                    null -> {
                        // Writing this is also how the node notices that the remote has left.
                        out.send(ImageProtocol.keepAlive())
                        // A still screen gives no picture that could be the
                        // keyframe this remote waits for, but a new stream does.
                        if (watcher.lost) feed.restart()
                    }
                    is Packet.Begin -> {
                        val now = "${packet.width}x${packet.height}"
                        // The list again, because a phone that was turned has another size.
                        if (now != size) out.send(ImageProtocol.monitors(packet.width, packet.height))
                        if (size.isEmpty()) {
                            refused = null
                            NodeLog.log("IMAGE", "started for $peer size=$now asked=$request")
                        }
                        size = now
                        out.send(ImageProtocol.config(packet.config))
                    }
                    is Packet.Picture -> {
                        out.send(packet.message)
                        pictures++
                        if (watcher.lost && watcher.isEmpty) feed.requestKeyframe()
                    }
                    is Packet.End -> {
                        out.send(ImageProtocol.error(packet.reason))
                        if (size.isEmpty()) {
                            if (refused != packet.reason) NodeLog.log("IMAGE", "refused $peer: ${packet.reason}")
                            refused = packet.reason
                            return
                        }
                        NodeLog.log("IMAGE", "ended for $peer: ${packet.reason}")
                        return
                    }
                }
            }
            "the node ended the connection"
        } catch (e: IOException) {
            e.message ?: e.javaClass.simpleName
        } finally {
            feed.leave(watcher)
        }
        NodeLog.log("IMAGE", "ended for $peer: $reason, sent $pictures pictures, dropped ${watcher.dropped}")
    }

    private companion object {
        /** How often a still screen sends a sign of life. */
        const val KEEP_ALIVE_MS = 500L
    }
}
