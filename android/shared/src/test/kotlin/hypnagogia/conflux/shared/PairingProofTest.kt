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
        // Every letter and digit is taken. Whether they are the code is for the receiver to say.
        assertEquals("ABCDEFGH2340", Pairing.normalize("ABCD-EFGH-2340"))
        assertEquals("O1I0O1I0O1I0", Pairing.normalize("o1i0-o1i0-o1i0"))
    }

    @Test
    fun groupsTheCodeAsItIsTyped() {
        assertEquals("", Pairing.format(""))
        assertEquals("A", Pairing.format("a"))
        assertEquals("ABC", Pairing.format("abc"))
        // The dash stands there as soon as a group is full.
        assertEquals("ABCD-", Pairing.format("abcd"))
        assertEquals("ABCD-", Pairing.format("ABCD-"))
        assertEquals("ABCD-E", Pairing.format("abcde"))
        assertEquals("ABCD-EFGH-", Pairing.format("ABCD-EFGH"))
        assertEquals("ABCD-EFGH-2", Pairing.format("ABCD-EFGH2"))
        // A whole code ends without one.
        assertEquals("ABCD-EFGH-2345", Pairing.format("abcdefgh2345"))
        // No more than a code has, however much is typed or pasted.
        assertEquals("ABCD-EFGH-2345", Pairing.format("ABCD-EFGH-2345-6789"))
        assertEquals("ABCD-EFGH-2345", Pairing.format(" abcd efgh 2345 "))
        // What is already grouped stays as it is.
        assertEquals("ABCD-EFGH-2345", Pairing.format(Pairing.format("abcdefgh2345")))
        // Every letter and digit is taken.
        assertEquals("0O1I-", Pairing.format("0o1i"))
    }

    @Test
    fun deletingADashTakesTheCharacterBeforeIt() {
        assertEquals("ABC", Pairing.deleteDash("ABCD-", 4))
        assertEquals("ABCD-EFG", Pairing.deleteDash("ABCD-EFGH-", 9))
        // In the middle the characters behind it move up.
        assertEquals("ABCE-FGH", Pairing.deleteDash("ABCD-EFGH-", 4))
        assertEquals("ABCD-EFG2-345", Pairing.deleteDash("ABCD-EFGH-2345", 9))
    }

    @Test
    fun putsTheCursorBehindTheDash() {
        assertEquals(0, Pairing.positionAfter("", 0))
        assertEquals(3, Pairing.positionAfter("ABC", 3))
        // After the fourth character the cursor is behind the dash, ready for the fifth.
        assertEquals(5, Pairing.positionAfter("ABCD-", 4))
        assertEquals(6, Pairing.positionAfter("ABCD-E", 5))
        assertEquals(10, Pairing.positionAfter("ABCD-EFGH-", 8))
        assertEquals(14, Pairing.positionAfter("ABCD-EFGH-2345", 12))
        // In the middle of a group it stays where it was.
        assertEquals(2, Pairing.positionAfter("ABCD-EFGH", 2))
        assertEquals(3, Pairing.count("ab-c"))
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
