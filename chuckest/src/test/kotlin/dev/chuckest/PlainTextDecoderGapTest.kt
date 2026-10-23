package dev.chuckest

import dev.chuckest.internal.decoding.PlainTextDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Branch coverage for [PlainTextDecoder] : BOMs, charset parsing
 * corners, binary detection boundaries and strict-decode failures.
 */
class PlainTextDecoderGapTest {

    private fun utf8(s: String) = s.toByteArray(StandardCharsets.UTF_8)

    @Test
    fun emptyBytesAreEmptyText() {
        assertEquals("" to false, PlainTextDecoder.decode(ByteArray(0), null))
    }

    @Test
    fun utf8BomDecodesWithoutBom() {
        val bytes = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + utf8("Привіт")
        val (text, encoded) = PlainTextDecoder.decode(bytes, null)
        assertEquals("Привіт", text)
        assertFalse(encoded)
    }

    @Test
    fun utf16LeAndBeBomDecode() {
        val le = byteArrayOf(0xff.toByte(), 0xfe.toByte()) + "hello".toByteArray(StandardCharsets.UTF_16LE)
        val (a, encA) = PlainTextDecoder.decode(le, null)
        assertEquals("hello", a); assertFalse(encA)

        val be = byteArrayOf(0xfe.toByte(), 0xff.toByte()) + "hello".toByteArray(StandardCharsets.UTF_16BE)
        val (b, encB) = PlainTextDecoder.decode(be, null)
        assertEquals("hello", b); assertFalse(encB)
    }

    @Test
    fun utf16BomWithDecodablePayloadStaysDecoded() {
        // 0x0100 0x0200 are valid UTF-16 code points, so strict decode wins.
        val le = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x00, 0x01, 0x00, 0x02)
        val (text, encoded) = PlainTextDecoder.decode(le, null)
        assertEquals("ĀȀ", text)
        assertFalse(encoded)
    }

    @Test
    fun utf16BomWithTruncatedPairFallsBackToBinaryCheck() {
        // One lone code unit after the BOM is too ambiguous -> binary check.
        val le = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x00)
        val (text, encoded) = PlainTextDecoder.decode(le, null)
        assertEquals("", text)
        assertTrue(encoded)
    }

    @Test
    fun charsetParsingCoversCornerCases() {
        assertEquals(StandardCharsets.UTF_8, PlainTextDecoder.charsetFor(null))
        assertEquals(StandardCharsets.UTF_8, PlainTextDecoder.charsetFor(""))
        assertEquals(StandardCharsets.UTF_8, PlainTextDecoder.charsetFor("text/plain"))
        assertEquals(StandardCharsets.UTF_8, PlainTextDecoder.charsetFor("text/plain; charset=no-such-charset"))
        assertEquals(Charset.forName("windows-1251"), PlainTextDecoder.charsetFor("TEXT/PLAIN; charset=\"windows-1251\""))
        assertEquals(Charset.forName("koi8-r"), PlainTextDecoder.charsetFor("text/plain; charset=koi8-r; foo=bar"))
        assertEquals(StandardCharsets.UTF_8, PlainTextDecoder.charsetFor("text/plain; charset="))
        assertEquals(StandardCharsets.UTF_8, PlainTextDecoder.charsetFor("text/plain; charset=x"))
        assertEquals(Charset.forName("UTF-16"), PlainTextDecoder.charsetFor("charset=UTF-16"))
    }

    @Test
    fun binaryDetectionAtBoundary() {
        // 1024 threshold: control byte at index 1023 -> binary; at 1025 -> text.
        val withControlAt1023 = ByteArray(1024) { 'a'.code.toByte() }.apply { this[1023] = 0x00 }
        assertFalse(PlainTextDecoder.isProbablyPlainText(withControlAt1023))

        val withControlAt1025 = ByteArray(1026) { 'a'.code.toByte() }.apply { this[1025] = 0x00 }
        assertTrue(PlainTextDecoder.isProbablyPlainText(withControlAt1025))

        val controlAt0 = ByteArray(10) { 0x00 }
        assertFalse(PlainTextDecoder.isProbablyPlainText(controlAt0))

        assertTrue(PlainTextDecoder.isProbablyPlainText(ByteArray(0)))
    }

    @Test
    fun strictDecodeReportsMalformedAsEncoded() {
        // Invalid UTF-8 sequence must yield ("", true) not crash.
        val bad = byteArrayOf(0x61, 0xc3.toByte(), 0x28, 0x62)
        val (text, encoded) = PlainTextDecoder.decode(bad, "text/plain; charset=UTF-8")
        assertEquals("", text)
        assertTrue(encoded)
    }

    @Test
    fun binaryWithoutBomIsOmitted() {
        val binary = byteArrayOf(0, 1, 2, 3, 4)
        val (text, encoded) = PlainTextDecoder.decode(binary, null)
        assertEquals("", text)
        assertTrue(encoded)
    }
}
