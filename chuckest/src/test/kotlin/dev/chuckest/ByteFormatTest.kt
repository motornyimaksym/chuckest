package dev.chuckest

import dev.chuckest.internal.support.formatBytes
import org.junit.Assert.assertEquals
import org.junit.Test

/** unit tests for the human byte format used by list rows (F032). */
class ByteFormatTest {

    @Test
    fun formatsBytesBelowKilobyteVerbatim() {
        assertEquals("0 B", formatBytes(0L))
        assertEquals("1 B", formatBytes(1L))
        assertEquals("1023 B", formatBytes(1023L))
    }

    @Test
    fun formatsKilobytesWithOneDecimal() {
        assertEquals("1.0 KB", formatBytes(1024L))
        assertEquals("1.5 KB", formatBytes(1536L))
        assertEquals("1023.4 KB", formatBytes(1048000L))
    }

    @Test
    fun formatsMegabytesWithOneDecimal() {
        assertEquals("1.0 MB", formatBytes(1048576L))
        assertEquals("1.5 MB", formatBytes(1572864L))
    }

    @Test
    fun unknownSizeRendersAsDash() {
        assertEquals("—", formatBytes(-1L))
    }
}
