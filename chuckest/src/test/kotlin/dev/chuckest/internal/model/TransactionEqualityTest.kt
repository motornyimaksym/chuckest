package dev.chuckest.internal.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Systematic JVM coverage for the hand-written [Transaction] equals/hashCode
 * (every nullable field both null and set; array identity handled by
 * contentEquals) — branch coverage.
 */
class TransactionEqualityTest {

    private fun full() = Transaction(
        id = 7L,
        requestDate = 1000L,
        responseDate = 2000L,
        tookMs = 150L,
        protocol = "http/1.1",
        method = "POST",
        url = "http://example.com/p",
        hostIp = "1.2.3.4",
        host = "example.com",
        path = "/p",
        scheme = "http",
        responseTlsVersion = "TLSv1.3",
        responseCipherSuite = "AES128",
        requestPayloadSize = 10L,
        requestContentType = "application/json",
        requestHeaders = listOf("A" to "b"),
        requestHeadersSize = 4L,
        requestBody = "{}",
        isRequestBodyEncoded = false,
        requestRawPath = "tx.req",
        responseCode = 200,
        responseMessage = "OK",
        error = null,
        responsePayloadSize = 5L,
        responseContentType = "text/plain",
        responseHeaders = listOf("B" to "c"),
        responseHeadersSize = 4L,
        responseBody = "hi",
        isResponseBodyEncoded = false,
        responseRawPath = "tx.resp",
        responseImageData = byteArrayOf(1, 2, 3),
        graphQlDetected = true,
        graphQlOperationName = "Op",
    )

    private fun assertDifferent(other: Transaction, what: String) {
        assertFalse("$what must break equality", full() == other)
        assertNotEquals("$what must change hash", full().hashCode(), other.hashCode())
    }

    @Test
    fun equalInstancesAreEqualAndHashEqual() {
        val a = full()
        val b = a.copy()
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun imageBytesAreComparedByContent() {
        val a = full()
        val b = a.copy(responseImageData = byteArrayOf(1, 2, 3))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())

        val c = a.copy(responseImageData = byteArrayOf(3, 2, 1))
        assertDifferent(c, "image bytes content")
        val d = a.copy(responseImageData = null)
        assertDifferent(d, "image null vs present")
        val e = full().copy(responseImageData = null)
        val f = full().copy(responseImageData = null)
        assertEquals(e, f)
    }

    @Test
    fun everyNullableFieldParticipates() {
        assertDifferent(full().copy(requestDate = null), "requestDate")
        assertDifferent(full().copy(requestDate = 1001L), "requestDate value")
        assertDifferent(full().copy(responseDate = null), "responseDate")
        assertDifferent(full().copy(tookMs = null), "tookMs")
        assertDifferent(full().copy(protocol = null), "protocol")
        assertDifferent(full().copy(method = null), "method")
        assertDifferent(full().copy(url = null), "url")
        assertDifferent(full().copy(hostIp = null), "hostIp")
        assertDifferent(full().copy(host = null), "host")
        assertDifferent(full().copy(path = null), "path")
        assertDifferent(full().copy(scheme = null), "scheme")
        assertDifferent(full().copy(responseTlsVersion = null), "tls")
        assertDifferent(full().copy(responseCipherSuite = null), "cipher")
        assertDifferent(full().copy(requestPayloadSize = null), "reqPayloadSize")
        assertDifferent(full().copy(requestContentType = null), "reqContentType")
        assertDifferent(full().copy(requestHeaders = null), "reqHeaders null")
        assertDifferent(full().copy(requestHeaders = listOf("A" to "x")), "reqHeaders value")
        assertDifferent(full().copy(requestHeadersSize = null), "reqHeadersSize")
        assertDifferent(full().copy(requestBody = null), "reqBody")
        assertDifferent(full().copy(isRequestBodyEncoded = true), "reqEncoded")
        assertDifferent(full().copy(requestRawPath = null), "reqRawPath")
        assertDifferent(full().copy(responseCode = null), "respCode")
        assertDifferent(full().copy(responseMessage = null), "respMessage")
        assertDifferent(full().copy(error = "boom"), "error null->set")
        assertDifferent(full().copy(responsePayloadSize = null), "respPayloadSize")
        assertDifferent(full().copy(responseContentType = null), "respContentType")
        assertDifferent(full().copy(responseHeaders = null), "respHeaders null")
        assertDifferent(full().copy(responseHeaders = listOf("B" to "z")), "respHeaders value")
        assertDifferent(full().copy(responseHeadersSize = null), "respHeadersSize")
        assertDifferent(full().copy(responseBody = null), "respBody")
        assertDifferent(full().copy(isResponseBodyEncoded = true), "respEncoded")
        assertDifferent(full().copy(responseRawPath = null), "respRawPath")
        assertDifferent(full().copy(graphQlDetected = false), "graphql flag")
        assertDifferent(full().copy(graphQlOperationName = null), "graphql name")
    }

    @Test
    fun errorFieldsCompareByValue() {
        val a = full().copy(error = "timeout")
        val b = full().copy(error = "timeout")
        assertEquals(a, b)
        assertDifferent(full().copy(error = "other"), "error value")
    }

    @Test
    fun toStringIsStableAndIncludesStatus() {
        val s = full().toString()
        assert(s.contains("id=7"))
        assert(s.contains("POST"))
        assert(s.contains("Complete"))
    }
}
