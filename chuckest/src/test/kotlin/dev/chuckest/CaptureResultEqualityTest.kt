package dev.chuckest

import dev.chuckest.internal.capture.RequestCapture
import dev.chuckest.internal.capture.ResponseCapture
import dev.chuckest.internal.decoding.ResolvedBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Covers the hand-written equals/hashCode on capture result data classes and
 * [ResolvedBody] ( branch coverage).
 */
class CaptureResultEqualityTest {

    private fun reqResult() = RequestCapture.Result(
        rawBytes = byteArrayOf(1, 2),
        bodyText = "text",
        isEncoded = false,
        observedBytes = 2L,
        truncated = false,
    )

    @Test
    fun requestResultEquality() {
        assertEquals(reqResult(), reqResult())
        assertEquals(reqResult().hashCode(), reqResult().hashCode())

        val rawDifferent = reqResult().copy(rawBytes = byteArrayOf(2, 1))
        assertFalse(rawDifferent == reqResult())
        assertNotEquals(rawDifferent.hashCode(), reqResult().hashCode())

        val textDiff = reqResult().copy(bodyText = "other")
        assertFalse(textDiff == reqResult())

        val encodedDiff = reqResult().copy(isEncoded = true)
        assertFalse(encodedDiff == reqResult())

        val observedDiff = reqResult().copy(observedBytes = 3L)
        assertFalse(observedDiff == reqResult())

        val truncDiff = reqResult().copy(truncated = true)
        assertFalse(truncDiff == reqResult())
    }

    private fun respResult() = ResponseCapture.Result(
        rawBytes = byteArrayOf(1, 2),
        bodyText = "text",
        isEncoded = false,
        observedBytes = 2L,
        truncated = false,
        imageBytes = byteArrayOf(9, 8),
    )

    @Test
    fun responseResultEquality() {
        assertEquals(respResult(), respResult())
        assertEquals(respResult().hashCode(), respResult().hashCode())

        assertEquals(respResult().copy(imageBytes = byteArrayOf(9, 8)), respResult())
        val imgDiff = respResult().copy(imageBytes = byteArrayOf(8, 9))
        assertFalse(imgDiff == respResult())
        assertNotEquals(imgDiff.hashCode(), respResult().hashCode())

        val imgNull = respResult().copy(imageBytes = null)
        assertFalse(imgNull == respResult())
        assertEquals(imgNull, respResult().copy(imageBytes = null))

        val truncDiff = respResult().copy(truncated = true)
        assertFalse(truncDiff == respResult())

        val observedDiff = respResult().copy(observedBytes = 5L)
        assertFalse(observedDiff == respResult())
    }

    @Test
    fun resolvedBodyEquality() {
        val a = ResolvedBody(byteArrayOf(1, 2, 3), supported = true, truncated = false, failed = false)
        val b = ResolvedBody(byteArrayOf(1, 2, 3), supported = true, truncated = false, failed = false)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())

        val bytesDiff = ResolvedBody(byteArrayOf(3, 2, 1), supported = true, truncated = false, failed = false)
        assertFalse(a == bytesDiff)

        val supportDiff = ResolvedBody(byteArrayOf(1, 2, 3), supported = false, truncated = false, failed = false)
        assertFalse(a == supportDiff)

        val truncDiff = ResolvedBody(byteArrayOf(1, 2, 3), supported = true, truncated = true, failed = false)
        assertFalse(a == truncDiff)

        val failedDiff = ResolvedBody(byteArrayOf(1, 2, 3), supported = true, truncated = false, failed = true)
        assertFalse(a == failedDiff)
        assertNotEquals(a.hashCode(), failedDiff.hashCode())
    }
}
