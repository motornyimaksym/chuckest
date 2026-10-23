package dev.consumer.noop

import dev.chuckest.api.Chuckest
import dev.chuckest.api.ExportFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Executed JVM contracts against the PUBLISHED no-op artifact (local Maven
 * repository): the identical facade reports the inspector inactive, and the
 * real inspector's storage/UI/notification/decoder classes must NOT be on the
 * publication classpath. Kotlin and Java call-site compilation is covered by
 * NoopUsage/NoopJavaUsage building as part of this module.
 */
class NoopApiContractTest {

    @Test
    fun noopFacadeReportsInspectorInactive() {
        assertFalse(Chuckest.isOp)
        assertFalse(NoopUsage.isInspectorActive())
        assertFalse(NoopJavaUsage.isInspectorActive())
    }

    @Test
    fun noopArtifactDoesNotShipInspectorStorageClasses() {
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName("dev.chuckest.internal.storage.TransactionStore")
        }
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName("dev.chuckest.internal.ui.TransactionListActivity")
        }
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName("dev.chuckest.brotli.BrotliDecoder")
        }
    }

    @Test
    fun noopStillExposesThePublicFacade() {
        assertNotNull(Class.forName("dev.chuckest.api.ChuckestInterceptor"))
        assertNotNull(Class.forName("dev.chuckest.api.ChuckestCollector"))
        assertNotNull(Class.forName("dev.chuckest.api.Chuckest"))
    }

    @Test
    fun exportFormatConstantsMatchTheContract() {
        assertEquals("LOG", ExportFormat.LOG.name)
        assertEquals("HAR", ExportFormat.HAR.name)
    }
}
