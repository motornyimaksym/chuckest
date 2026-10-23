package dev.chuckest.internal.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the transaction model (F025/F031): lifecycle status
 * derivation and value equality, including ByteArray identity.
 */
class TransactionTest {

    @Test
    fun statusIsDerivedFromPersistedState() {
        assertEquals(
            Transaction.Status.Requested,
            Transaction(requestDate = 1L).status
        )
        assertEquals(
            Transaction.Status.Requested,
            Transaction(requestDate = 1L, responseDate = 2L).status
        )
        assertEquals(
            Transaction.Status.Complete,
            Transaction(requestDate = 1L, responseCode = 204).status
        )
        assertEquals(
            Transaction.Status.Complete,
            Transaction(requestDate = 1L, responseCode = 500, responseMessage = "ERR").status
        )
        // An error wins: a partial record with an error is Failed, never Complete.
        assertEquals(
            Transaction.Status.Failed,
            Transaction(requestDate = 1L, responseCode = 200, error = "reset").status
        )
    }

    @Test
    fun sslIsDerivedFromScheme() {
        assertTrue(Transaction(scheme = "https").isSsl)
        assertTrue(Transaction(scheme = "HTTPS").isSsl)
        assertFalse(Transaction(scheme = "http").isSsl)
        assertFalse(Transaction(scheme = null).isSsl)
    }

    @Test
    fun equalityIncludesImageDataBytesNotIdentity() {
        val base = Transaction(requestDate = 1L, responseImageData = byteArrayOf(1, 2))
        val sameBytes = Transaction(requestDate = 1L, responseImageData = byteArrayOf(1, 2))
        val differentBytes = Transaction(requestDate = 1L, responseImageData = byteArrayOf(1, 3))
        val noImage = Transaction(requestDate = 1L)

        assertEquals(base, sameBytes)
        assertNotEquals(base, differentBytes)
        assertNotEquals(base, noImage)
        assertNull(noImage.responseImageData)
    }

    @Test
    fun equalityIsSymmetricForImageData() {
        val base = Transaction(requestDate = 1L, responseImageData = byteArrayOf(1, 2))
        val sameBytes = Transaction(requestDate = 1L, responseImageData = byteArrayOf(1, 2))
        assertTrue("base == sameBytes", base == sameBytes)
        assertTrue("base.equals(sameBytes)", base.equals(sameBytes))
        assertTrue("sameBytes.equals(base)", sameBytes.equals(base))
    }

    @Test
    fun copyPreservesAllFieldsExceptTheChangedOne() {
        val original = Transaction(
            id = 7L,
            requestDate = 1L,
            method = "GET",
            path = "/a",
            responseCode = 200,
            responseHeaders = listOf("A" to "1", "A" to "2"),
        )
        val updated = original.copy(path = "/b")

        assertEquals(7L, updated.id)
        assertEquals("/b", updated.path)
        assertEquals(original.responseHeaders, updated.responseHeaders)
        assertEquals(Transaction.Status.Complete, updated.status)
    }

    @Test
    fun copySharesHeaderListSoConsumersMustTreatItAsImmutable() {
        val original = Transaction(requestHeaders = listOf("A" to "1"))
        val copy = original.copy(responseCode = 404)
        // Data-class copy shares the list reference: the model is immutable by
        // contract (no setters), consumers must not mutate the shared list.
        assertEquals(original.requestHeaders, copy.requestHeaders)
        assertEquals(404, copy.responseCode)
    }
}
