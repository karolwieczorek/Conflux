package hypnagogia.conflux.shared

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingProofTest {

    @Test
    fun computesTheProofTheReceiverComputes() {
        // The same numbers are in the tests of the receiver, in trust.rs.
        // They were computed with the hmac module of Python.
        val app = ByteArray(32) { it.toByte() }
        val receiver = ByteArray(32) { (32 + it).toByte() }
        assertEquals(
            "5539ca8396dc57a6fcf771778a35c81edac68ad6cb8bcb4800054ea667720732",
            Pairing.hex(Pairing.proof("ABCDEFGH2345", Pairing.ROLE_APP, app, receiver)),
        )
        assertEquals(
            "a11d6788be278922c0d21a2fc04064151714bbcb77e0dc1a03391989064ccd5b",
            Pairing.hex(Pairing.proof("ABCDEFGH2345", Pairing.ROLE_RECEIVER, app, receiver)),
        )
    }

    @Test
    fun takesACodeHoweverItIsTyped() {
        assertEquals("ABCDEFGH2345", Pairing.normalize("ABCD-EFGH-2345"))
        assertEquals("ABCDEFGH2345", Pairing.normalize("abcd efgh 2345"))
        assertEquals("ABCDEFGH2345", Pairing.normalize("  abcdEFGH2345\n"))
        // Too short, too long, or nothing.
        assertNull(Pairing.normalize("ABCD-EFGH"))
        assertNull(Pairing.normalize("ABCD-EFGH-23456"))
        assertNull(Pairing.normalize(""))
        // A character no code has is dropped, and what is left is too short.
        assertNull(Pairing.normalize("ABCD-EFGH-2340"))
        assertEquals(8, Pairing.typedLength("abcd-efgh-"))
        // 0, O, 1 and I are in no code, so they count for nothing.
        assertEquals(0, Pairing.typedLength("0O1I"))
    }

    @Test
    fun hasThirtyTwoCharactersWithoutLookalikes() {
        assertEquals(32, Pairing.ALPHABET.toSet().size)
        assertTrue("0O1I".none { it in Pairing.ALPHABET })
    }

    @Test
    fun comparesProofs() {
        val proof = ByteArray(32) { 7 }
        assertTrue(Pairing.sameProof(proof, proof.copyOf()))
        assertFalse(Pairing.sameProof(proof, proof.copyOf().also { it[31] = 8 }))
        assertFalse(Pairing.sameProof(proof, ByteArray(31) { 7 }))
    }

    @Test
    fun writesATryToPair() {
        val proof = ByteArray(32) { 9 }
        val request = Pairing.request("phone", proof)
        assertArrayEquals(
            byteArrayOf('C'.code.toByte(), 'F'.code.toByte(), 'X'.code.toByte(), 'P'.code.toByte(), 5) +
                "phone".toByteArray() + proof,
            request,
        )
        // A name that is too long is cut, and the length says how much is left.
        val long = Pairing.request("ż".repeat(200), proof)
        assertEquals(254, long[4].toInt() and 0xFF)
        assertEquals(4 + 1 + 254 + 32, long.size)
    }
}
