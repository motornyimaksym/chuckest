package dev.chuckest.brotli

import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * codec corpus for [BrotliDecoder].
 *
 * All compressed fixtures are reference encodings of the decoded payloads
 * below (brotli, quality=4, lgwin=22, generic mode); the JSON fixture is
 * byte-identical to the libbrotlienc reference encoding:
 * - `fixture`: 100 UTF-8 JSON lines — 3400 decoded bytes / 52 encoded bytes.
 * - `binaryFixture`: 300 deterministic binary bytes (`(i * 7) % 256`) / 243.
 * - `bigFixture`: `"ab".repeat(50_000)` — 100_000 decoded bytes / 14.
 */
class BrotliDecoderTest {
    private val fixture = Base64.getDecoder().decode(
        "G0cNAETd1l/isiG99SeDIBMEEcQSrIZussQ/TgwLwAkABkqGsjZLoHVC4TeWf39xYmNKAQ==",
    )

    private val binaryFixture = Base64.getDecoder().decode(
        "GysB+K8KbEcHgWRzeJY99tngq8Fzq1TuK7+V38aRj409ZrUOzktt9snBeSG0+SIH55XQ5oscnJdCm30ynIxXfAY4xqMmj8dfMMWOymH/OipbYdFv70J0GvbvwUoaCt+WOyBB99JmvirIa25ST+cAuKvzdfxg/YhOw/5lKlth0W9vSyQzyLv1mbGK/fbeSHIB7up8echrblJPZwk41Ymr8fg3Zst07h81tljFfnsTkcwg79anwaLhZ+1yT0iGbn0uKCg/s2U6HeBUJ67G4++ZYkflsH8rNXk8/pdoHSRDtz4Ri4aftctdI0H30ma+Rih8W+6T",
    )

    private val bigFixture = Base64.getDecoder().decode("W5+GAUAqTCwuCwPLL0A=")

    @Test
    fun decodesCompressedUtf8Content() {
        val text = BrotliDecoder().decode(fixture.inputStream()).use {
            String(it.readBytes(), Charsets.UTF_8)
        }
        assertEquals("{\"ok\":true,\"text\":\"Привіт\"}\n".repeat(100), text)
    }

    @Test
    fun truncatedInputReportsAnIoError() {
        assertThrows(IOException::class.java) {
            BrotliDecoder().decode(fixture.copyOf(2).inputStream()).use { it.readBytes() }
        }
    }

    @Test
    fun closingDecoderClosesItsOwnedCapturedInput() {
        var closed = false
        val captured = object : ByteArrayInputStream(fixture) {
            override fun close() {
                closed = true
                super.close()
            }
        }
        BrotliDecoder().decode(captured).use { it.readBytes() }
        assertTrue(closed)
    }

    @Test
    fun decodesBinaryPayloadExactly() {
        val out = BrotliDecoder().decode(binaryFixture.inputStream()).use { it.readBytes() }
        assertEquals(300, out.size)
        for (index in out.indices) {
            assertEquals((index * 7 % 256).toByte(), out[index])
        }
    }

    @Test
    fun emptyInputReportsAnIoError() {
        // Decoder-level semantics: an empty stream is not a valid Brotli
        // payload for this codec. The core pipeline additionally
        // short-circuits an empty raw capture before any decoder runs.
        assertThrows(IOException::class.java) {
            BrotliDecoder().decode(ByteArray(0).inputStream()).use { it.readBytes() }
        }
    }

    @Test
    fun malformedInputReportsAnIoError() {
        val notBrotli = "plain text that is not a brotli stream at all".toByteArray()
        assertThrows(IOException::class.java) {
            BrotliDecoder().decode(notBrotli.inputStream()).use { it.readBytes() }
        }
    }

    @Test
    fun largeExpansionSupportsBoundedPartialReads() {
        // 14-byte stream expands to 100_000 bytes. Reading it partially must
        // work without unbounded allocation; the core pipeline enforces the
        // actual budget when it consumes the returned stream (F024).
        val buffer = ByteArray(16_384)
        BrotliDecoder().decode(bigFixture.inputStream()).use { stream ->
            assertEquals(16_384, stream.read(buffer))
            // The stream stays usable for further bounded reads.
            assertEquals(16_384, stream.read(buffer))
            var total = 32_768L
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
            }
            assertEquals(100_000L, total)
        }
    }
}
