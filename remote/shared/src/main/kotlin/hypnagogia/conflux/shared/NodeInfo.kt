package hypnagogia.conflux.shared

import java.io.IOException

/**
 * What a node says about itself: its version and the versions of the
 * protocols it speaks. The exchange is described in docs/info-protocol.md.
 */
class NodeInfo(
    val version: String,
    val inputProtocol: Int?,
    val imageProtocol: Int?,
    /** Null for a node from before v0.1.2, which sends no sound. */
    val audioProtocol: Int? = null,
) {

    companion object {
        private const val QUESTION_VERSION = 1
        private const val CONNECT_TIMEOUT_MS = 3_000

        /** A node that does not know the question never answers, so the wait is short. */
        private const val ANSWER_TIMEOUT_MS = 2_000
        private const val MAX_ANSWER_BYTES = 1_024

        /** What the phone sends: the magic number and the version of the question. */
        fun question(): ByteArray = byteArrayOf(
            'C'.code.toByte(), 'F'.code.toByte(), 'X'.code.toByte(), 'Q'.code.toByte(), QUESTION_VERSION.toByte(),
        )

        /**
         * Reads the answer, one line of `key=value` pairs separated by spaces.
         * Keys it does not know are skipped. Null when no version is named.
         * The node names its own under `receiver`, which it was called before.
         */
        fun parse(line: String): NodeInfo? {
            val fields = HashMap<String, String>()
            for (pair in line.trim().split(' ')) {
                val equals = pair.indexOf('=')
                if (equals > 0) fields[pair.substring(0, equals)] = pair.substring(equals + 1)
            }
            val version = fields["receiver"]?.takeIf { it.isNotEmpty() } ?: return null
            return NodeInfo(
                version,
                fields["input"]?.toIntOrNull(),
                fields["image"]?.toIntOrNull(),
                fields["audio"]?.toIntOrNull(),
            )
        }

        /**
         * Whether two versions have the same `X.Y`. An app and a node that
         * do work together, as docs/versioning.md lays down.
         */
        fun sameSeries(one: String, other: String): Boolean = series(one) == series(other)

        private fun series(version: String): List<String> = version.removePrefix("v").split('.').take(2)

        /**
         * Asks the node at [endpoint]. Null when it does not answer, or
         * when this device is not paired with it. Blocks, so not for the main
         * thread.
         */
        fun ask(endpoint: RemoteLog.Endpoint): NodeInfo? {
            val socket = try {
                SecureLink.open(endpoint, CONNECT_TIMEOUT_MS)
            } catch (_: IOException) {
                return null
            }
            return try {
                socket.soTimeout = ANSWER_TIMEOUT_MS
                socket.getOutputStream().write(question())
                val input = socket.getInputStream()
                val answer = ByteArray(MAX_ANSWER_BYTES)
                var length = 0
                while (length < answer.size) {
                    val count = input.read(answer, length, answer.size - length)
                    if (count < 0) break
                    length += count
                    if (answer[length - 1] == '\n'.code.toByte()) break
                }
                parse(String(answer, 0, length, Charsets.UTF_8))
            } catch (_: IOException) {
                null
            } finally {
                try {
                    socket.close()
                } catch (_: IOException) {
                }
            }
        }
    }
}
