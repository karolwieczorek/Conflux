package hypnagogia.conflux.shared

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The code that pairs a device with a node and the proof made with it,
 * as docs/pairing-protocol.md lays them down. The hash and the HMAC are those
 * of the platform. Nothing here writes a code to a log.
 */
object Pairing {
    /**
     * How many characters a code has. Which characters a node uses for
     * one is its own business: the app sends the letters and digits that were
     * typed, and the node says whether they are the code.
     */
    const val CODE_LENGTH = 12

    const val ROLE_APP = "app"

    /** The former name of the node. Both sides compute the proof over it, so it stays. */
    const val ROLE_NODE = "receiver"

    const val PROOF_BYTES = 32

    /** The answers of a node to a try to pair. */
    const val PAIRED = 0
    const val WRONG_CODE = 1
    const val NOT_OPEN = 2
    const val STOPPED = 3

    /** Starts a connection that pairs a device. */
    val MAGIC = byteArrayOf('C'.code.toByte(), 'F'.code.toByte(), 'X'.code.toByte(), 'P'.code.toByte())

    private const val PROOF_LABEL = "Conflux pairing proof"
    private const val NAME_LIMIT_BYTES = 255

    private const val GROUP = 4

    /**
     * The letters and digits of what the user typed, the letters as capital
     * ones. Dashes, spaces and everything else are dropped.
     */
    private fun characters(typed: String): String =
        typed.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    /**
     * What the field for the code shows for what was typed into it: capital
     * letters and digits in groups of four with a dash between them, and no
     * more than a code has. The dash stands there as soon as a group is
     * full, before the next character is typed.
     */
    fun format(typed: String): String {
        val code = characters(typed).take(CODE_LENGTH)
        val groups = code.chunked(GROUP).joinToString("-")
        val groupIsFull = code.isNotEmpty() && code.length % GROUP == 0 && code.length < CODE_LENGTH
        return if (groupIsFull) "$groups-" else groups
    }

    /**
     * What the field shows after the dash at [dashAt] was deleted from
     * [shown]: the character in front of the dash goes with it, or the dash
     * would be back at once.
     */
    fun deleteDash(shown: String, dashAt: Int): String =
        format(characters(shown.substring(0, dashAt)).dropLast(1) + characters(shown.substring(dashAt + 1)))

    /** How many characters of a code are in [text], which leaves the dashes out. */
    fun count(text: String): Int = characters(text).length

    /**
     * Where the cursor stands in [shown] with [characters] characters of the
     * code in front of it: behind the last of them, and behind the dash that
     * follows a full group.
     */
    fun positionAfter(shown: String, characters: Int): Int {
        var seen = 0
        var position = 0
        while (position < shown.length && (seen < characters || shown[position] == '-')) {
            if (shown[position] != '-') seen++
            position++
        }
        return position
    }

    /**
     * A code as the user typed it, made ready for the proof: without dashes
     * and spaces, the letters as capital ones. Null when what is left does
     * not have the length of a code.
     */
    fun normalize(typed: String): String? = characters(typed).takeIf { it.length == CODE_LENGTH }

    /** The SHA-256 of a certificate, which stands for the key in it. */
    fun fingerprint(certificate: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(certificate)

    /**
     * The proof of one side: an HMAC-SHA-256 with the code as its key, over
     * the label, the role of the side that proves, and the fingerprints of
     * the app and of the node.
     */
    fun proof(code: String, role: String, app: ByteArray, node: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        mac.update(PROOF_LABEL.toByteArray(Charsets.US_ASCII))
        mac.update(0)
        mac.update(role.toByteArray(Charsets.US_ASCII))
        mac.update(0)
        mac.update(app)
        mac.update(node)
        return mac.doFinal()
    }

    /** Whether two proofs are the same, compared in a time that does not depend on them. */
    fun sameProof(one: ByteArray, other: ByteArray): Boolean = MessageDigest.isEqual(one, other)

    /** What the app sends to be paired: the magic number, its name and its proof. */
    fun request(name: String, proof: ByteArray): ByteArray {
        var bytes = name.toByteArray(Charsets.UTF_8)
        // A name is cut at a character, not in the middle of one.
        var cut = name
        while (bytes.size > NAME_LIMIT_BYTES) {
            cut = cut.dropLast(1)
            bytes = cut.toByteArray(Charsets.UTF_8)
        }
        return MAGIC + byteArrayOf(bytes.size.toByte()) + bytes + proof
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
