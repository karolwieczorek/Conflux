package hypnagogia.conflux.shared

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The code that pairs a device with a receiver and the proof made with it,
 * as docs/pairing-protocol.md lays them down. The hash and the HMAC are those
 * of the platform. Nothing here writes a code to a log.
 */
object Pairing {
    const val CODE_LENGTH = 12

    /** The characters of a code: digits and capital letters without 0, O, 1 and I. */
    const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

    const val ROLE_APP = "app"
    const val ROLE_RECEIVER = "receiver"

    const val PROOF_BYTES = 32

    /** The answers of a receiver to a try to pair. */
    const val PAIRED = 0
    const val WRONG_CODE = 1
    const val NOT_OPEN = 2
    const val STOPPED = 3

    /** Starts a connection that pairs a device. */
    val MAGIC = byteArrayOf('C'.code.toByte(), 'F'.code.toByte(), 'X'.code.toByte(), 'P'.code.toByte())

    private const val PROOF_LABEL = "Conflux pairing proof"
    private const val NAME_LIMIT_BYTES = 255

    /**
     * A code as the user typed it, made ready for the proof: small letters
     * become capital ones, and dashes, spaces and everything else that is not
     * a character of a code are dropped. Null when what is left is not a whole code.
     */
    fun normalize(typed: String): String? {
        val code = typed.uppercase().filter { it in ALPHABET }
        return code.takeIf { it.length == CODE_LENGTH }
    }

    /** How many characters of a code are in [typed] so far, for the field that takes it. */
    fun typedLength(typed: String): Int = typed.uppercase().count { it in ALPHABET }

    /** The SHA-256 of a certificate, which stands for the key in it. */
    fun fingerprint(certificate: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(certificate)

    /**
     * The proof of one side: an HMAC-SHA-256 with the code as its key, over
     * the label, the role of the side that proves, and the fingerprints of
     * the app and of the receiver.
     */
    fun proof(code: String, role: String, app: ByteArray, receiver: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        mac.update(PROOF_LABEL.toByteArray(Charsets.US_ASCII))
        mac.update(0)
        mac.update(role.toByteArray(Charsets.US_ASCII))
        mac.update(0)
        mac.update(app)
        mac.update(receiver)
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
