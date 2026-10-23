package dev.chuckest

import dev.chuckest.internal.collection.CollectorDispatcher
import dev.chuckest.internal.collection.LastCleanupState
import dev.chuckest.internal.collection.RetentionMaintenance
import dev.chuckest.internal.collection.TransactionListener
import dev.chuckest.internal.collection.TransactionWriter
import dev.chuckest.internal.decoding.PlainTextDecoder
import dev.chuckest.internal.export.MinimalJsonWriter
import dev.chuckest.internal.model.Transaction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Last targeted coverage batch : parser malformed sweep, dispatcher
 * multiple-listener/removal/close branches, charset selection quirks, writer
 * nesting.
 */
class FinalBranch4Test {

    private fun raw(body: String) = dev.chuckest.internal.format.BodyFormatter.format(body, "application/json")

    @Test
    fun parserMalformedSweep2() {
        for (bad in listOf(
            "{\"a\":01}",
            "[1 2]",
            "{\"a\" \"b\":1}",
            "{\"a\":{\"b\":}}",
            "{\"a\":\"\\u0Z01\"}",
            "{\"a\":-}",
            "[{},{}]x",
            "{\"a\":1e+}",
            "{\"a\":0.}",
            "{\"a\":\"\\u12\"}",
            "{\"a\":\"\\u123\"}",
            "nul",
            "{\"a\": [1,2,}",
        )) {
            assertEquals("must fallback raw: $bad", bad, raw(bad))
        }
    }

    @Test
    fun parserDeepArrayAndHugeNumberFormat() {
        val arr = "[[[1]]]"
        assertTrue(raw(arr).contains("1"))
        val huge = "{\"n\":-123456789012345678901234567890}"
        assertTrue(raw(huge).contains("\"n\": -123456789012345678901234567890"))
    }

    @Test
    fun writerNestedAlternation() {
        val w = MinimalJsonWriter()
        w.beginArray()
        w.beginObject().name("a").value(1).endObject()
        w.beginObject().name("b").value(2).endObject()
        w.endArray()
        assertEquals("""[{"a":1},{"b":2}]""", w.toString())

        val w2 = MinimalJsonWriter()
        w2.beginObject()
        w2.name("x")
        w2.beginArray()
        w2.value("s")
        w2.endArray()
        w2.endObject()
        assertEquals("""{"x":["s"]}""", w2.toString())
    }

    @Test
    fun dispatcherListenersAddRemoveAndCloseBranches() {
        val d = dispatcher()
        var n1 = 0
        var n2 = 0
        val l1 = object : TransactionListener { override fun onTransactionsChanged() { n1++ } }
        val l2 = object : TransactionListener { override fun onTransactionsChanged() { n2++ } }
        d.addTransactionListener(l1)
        d.addTransactionListener(l2)
        d.onRequestSent(Transaction(id = 0L))
        assertTrue(d.awaitIdle())
        assertEquals(1, n1)
        assertEquals(1, n2)

        d.removeTransactionListener(l1)
        d.onRequestSent(Transaction(id = 0L))
        assertTrue(d.awaitIdle())
        assertEquals(1, n1)
        assertEquals(2, n2)

        // close while idle: termination branch true.
        d.close()
        assertFalse(d.awaitIdle(10L))
    }

    @Test
    fun charsetQuirks() {
        assertEquals(java.nio.charset.Charset.forName("ISO-8859-1"),
            PlainTextDecoder.charsetFor("text/plain; charset=ISO-8859-1; charset=UTF-8"))
        assertEquals(java.nio.charset.StandardCharsets.UTF_8,
            PlainTextDecoder.charsetFor("charset = \"UTF-8\"; foo"))
        assertEquals(java.nio.charset.StandardCharsets.UTF_8,
            PlainTextDecoder.charsetFor("charset="))
        assertEquals(java.nio.charset.Charset.forName("UTF-16"),
            PlainTextDecoder.charsetFor("application/json; charset=\"UTF-16\""))
    }

    private fun dispatcher(): CollectorDispatcher {
        val retention = RetentionMaintenance(
            period = dev.chuckest.api.RetentionManager.Period.ONE_WEEK,
            now = { 1_700_000_000_000L },
            lastCleanup = object : LastCleanupState {
                override fun load(fallback: Long): Long = 0L
                override fun save(timeMillis: Long) = Unit
            },
            deleteBefore = { 0 },
        )
        return CollectorDispatcher(
            writer = object : TransactionWriter {
                override fun insertRequest(transaction: Transaction): Boolean = true
                override fun applyRequestBody(id: Long, bodyText: String?, isEncoded: Boolean, rawBytes: ByteArray?): Boolean = true
                override fun applyResponse(transaction: Transaction, rawBytes: ByteArray?): Boolean = true
                override fun deleteBefore(threshold: Long): Int = 0
                override fun maxId(): Long = 0L
                override fun close() = Unit
            },
            retention = retention,
            postOnMain = { it.run() },
            executor = CollectorDispatcher.boundedSingleThreadExecutor(8),
        )
    }
}
