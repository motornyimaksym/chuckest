package dev.chuckest

import dev.chuckest.internal.decoding.ContentDecoderChain
import dev.chuckest.internal.export.LogExporter
import dev.chuckest.internal.export.MinimalJsonWriter
import dev.chuckest.internal.model.Transaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Micro-batch for the last branch points.
 */
class FinalBranch3Test {

    @Test
    fun gzipMalformedGivesFailedFlag() {
        val badGzip = byteArrayOf(
            0x1f.toByte(), 0x8b.toByte(), 0x08.toByte(), 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x03, 0x00,
        )
        val r = ContentDecoderChain.resolveContentEncoding(badGzip, "gzip", emptyList(), 1000)
        assertTrue(r.failed)
        assertFalse(r.supported)
    }

    @Test
    fun logEncodedUrlMode() {
        val t = Transaction(
            method = "GET",
            url = "http://example.com/путь?q=привіт",
            scheme = "http",
            responseCode = 200,
            responseMessage = "OK",
        )
        val out = LogExporter.formatSingle(t, encodeUrls = true)
        assertTrue(out.contains("%D0%BF%D1%83%D1%82%D1%8C"))
        assertTrue(out.contains("q=%D0%BF%D1%80%D0%B8%D0%B2%D1%96%D1%82"))

        val decoded = LogExporter.formatSingle(t, encodeUrls = false)
        assertTrue(decoded.contains("/путь?q=привіт"))
    }

    @Test
    fun writerBooleansAtRootAndDeep() {
        val w = MinimalJsonWriter()
        w.value(true)
        assertEquals("true", w.toString())

        val w2 = MinimalJsonWriter()
        w2.beginArray()
        w2.value(false)
        w2.value(0)
        w2.value(1L)
        w2.endArray()
        assertEquals("[false,0,1]", w2.toString())
    }

    @Test
    fun headersJsonSpaceNoiseAndSlashEscape() {
        val decoded = dev.chuckest.internal.support.HeadersJson.decode("""[ ["a","x/y"] ,["b", "2"] ]""")
        assertEquals(listOf("a" to "x/y", "b" to "2"), decoded)
        val encoded = dev.chuckest.internal.support.HeadersJson.encode(listOf("p" to "q/r"))
        assertEquals("""[["p","q/r"]]""", encoded)
    }
}
