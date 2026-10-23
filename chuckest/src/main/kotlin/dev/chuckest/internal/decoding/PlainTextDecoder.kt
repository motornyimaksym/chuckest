package dev.chuckest.internal.decoding

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Strict charset decoding and bounded-fragment binary detection for display text.
 * UTF-16 BOM decoding requires two code units after the BOM; one code unit is too ambiguous to trust as text.
 */
internal object PlainTextDecoder {
    private const val BINARY_CHECK_BYTES = 1024

    fun decode(bytes: ByteArray, contentType: String?): Pair<String, Boolean> {
        if (bytes.isEmpty()) return "" to false

        // A real BOM identifies the byte encoding more reliably than a possibly
        // stale Content-Type charset declaration.
        when {
            bytes.startsWith(UTF8_BOM) -> {
                val payload = bytes.copyOfRange(UTF8_BOM.size, bytes.size)
                if (!isProbablyPlainText(payload)) return "" to true
                return strictDecode(payload, StandardCharsets.UTF_8)
            }

            bytes.size >= 6 && bytes.startsWith(UTF16_LE_BOM) -> {
                val decoded = strictDecode(bytes.copyOfRange(2, bytes.size), StandardCharsets.UTF_16LE)
                if (!decoded.second) return decoded
            }

            bytes.size >= 6 && bytes.startsWith(UTF16_BE_BOM) -> {
                val decoded = strictDecode(bytes.copyOfRange(2, bytes.size), StandardCharsets.UTF_16BE)
                if (!decoded.second) return decoded
            }
        }

        if (!isProbablyPlainText(bytes)) return "" to true
        return strictDecode(bytes, charsetFor(contentType))
    }

    fun charsetFor(contentType: String?): Charset {
        val charsetName = contentType
            ?.lowercase(Locale.ROOT)
            ?.split(';')
            ?.asSequence()
            ?.map(String::trim)
            ?.firstOrNull { it.startsWith("charset") && it.substringAfter("charset").trimStart().startsWith("=") }
            ?.substringAfter('=')
            ?.trim()
            ?.trim('"', '\'')
            ?.takeIf(String::isNotEmpty)
            ?: return StandardCharsets.UTF_8

        return try {
            Charset.forName(charsetName)
        } catch (_: Exception) {
            StandardCharsets.UTF_8
        }
    }

    /** Returns false when the first 1024 bytes contain binary control bytes. */
    fun isProbablyPlainText(bytes: ByteArray): Boolean {
        val count = minOf(bytes.size, BINARY_CHECK_BYTES)
        for (index in 0 until count) {
            val value = bytes[index].toInt() and 0xff
            if (value == 0x00 || value in 0x01..0x08 || value == 0x0b || value == 0x0c || value in 0x0e..0x1f) {
                return false
            }
        }
        return true
    }

    private fun strictDecode(bytes: ByteArray, charset: Charset): Pair<String, Boolean> = try {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString() to false
    } catch (_: Exception) {
        "" to true
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private val UTF8_BOM = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte())
    private val UTF16_LE_BOM = byteArrayOf(0xff.toByte(), 0xfe.toByte())
    private val UTF16_BE_BOM = byteArrayOf(0xfe.toByte(), 0xff.toByte())
}
