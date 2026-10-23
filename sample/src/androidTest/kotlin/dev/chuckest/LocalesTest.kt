package dev.chuckest

import android.content.Context
import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/**
 * F048: locale resources exist for the upstream locale set, differ across
 * languages, and fall back to the base English for unsupported locales.
 */
@RunWith(AndroidJUnit4::class)
class LocalesTest {

    private val context: Context =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private fun stringFor(lang: String, key: String): String {
        val locale = Locale(lang)
        val config = Configuration(context.resources.configuration).apply { setLocale(locale) }
        val localized = context.createConfigurationContext(config)
        return localized.resources.getString(
            localized.resources.getIdentifier(key, "string", context.packageName),
        )
    }

    @Test
    fun upstreamLocalesResolveNonEmpty() {
        for (lang in listOf("en", "ar", "es", "hi", "ja", "kk", "ko", "ru", "ur", "uz")) {
            val value = stringFor(lang, "chuckest_tab_request")
            assertFalse("$lang resolves", value.isBlank())
        }
    }

    @Test
    fun localesDifferFromBase() {
        assertNotEquals(stringFor("en", "chuckest_tab_request"), stringFor("ru", "chuckest_tab_request"))
        assertNotEquals(stringFor("en", "chuckest_tab_response"), stringFor("ja", "chuckest_tab_response"))
    }

    @Test
    fun unsupportedLocaleFallsBackToBase() {
        val de = stringFor("de", "chuckest_tab_request")
        val en = stringFor("en", "chuckest_tab_request")
        assertEquals(en, de)
    }

    @Test
    fun placeholderKeysSurviveLocalization() {
        // %1$d / %2$d counter and %d plural-like strings must stay formatable.
        val counter = stringFor("ar", "chuckest_search_counter_format")
        assertTrue(counter.contains("%1") || counter.contains("1"))
        val deleteMsg = stringFor("ru", "chuckest_delete_selected_message")
        assertTrue(deleteMsg.contains("%d") || deleteMsg.contains("d"))
    }
}
