package dev.consumer.full

import dev.chuckest.api.Chuckest
import dev.chuckest.api.ContentEncodingDecoder
import dev.chuckest.api.ExportFormat
import dev.chuckest.brotli.BrotliDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Executed JVM contracts against the PUBLISHED full artifacts (local Maven
 * repository): the facade reports the inspector active, the optional Brotli
 * decoder is present and explicitly implementable, and the internal storage
 * classes really exist in the full artifact. Kotlin and Java call-site
 * compilation is covered by FullUsage/JavaUsage building as part of this
 * module.
 */
class FullApiContractTest {

    @Test
    fun fullFacadeReportsInspectorActive() {
        assertTrue(Chuckest.isOp)
        assertTrue(FullUsage.isInspectorActive())
        assertTrue(JavaUsage.isInspectorActive())
    }

    @Test
    fun optionalBrotliDecoderIsPresentAndExplicitlyRegistrable() {
        val decoder: ContentEncodingDecoder = BrotliDecoder()
        assertNotNull(decoder)
        assertEquals("dev.chuckest.brotli.BrotliDecoder", decoder.javaClass.name)
        assertTrue(FullUsage.decoder is BrotliDecoder)
    }

    @Test
    fun fullArtifactContainsTheRealInspectorStorageClasses() {
        val store = Class.forName("dev.chuckest.internal.storage.TransactionStore")
        assertNotNull(store)
    }

    @Test
    fun exportFormatConstantsMatchTheContract() {
        assertEquals("LOG", ExportFormat.LOG.name)
        assertEquals("HAR", ExportFormat.HAR.name)
    }
}
