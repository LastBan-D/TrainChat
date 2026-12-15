package dev.trainchat.ui

import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocaleResourcesTest {
    @Test
    fun `supported Android locales select complete translated resources`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val english = Configuration(context.resources.configuration).apply {
            setLocale(java.util.Locale.ENGLISH)
        }
        val russian = Configuration(context.resources.configuration).apply {
            setLocale(java.util.Locale.forLanguageTag("ru"))
        }

        assertEquals("Watch", context.createConfigurationContext(english).getString(R.string.common_watch))
        assertEquals("Смотреть", context.createConfigurationContext(russian).getString(R.string.common_watch))
        assertEquals("Check GitHub Releases", context.createConfigurationContext(english).getString(R.string.settings_check_update))
        assertEquals(
            "Проверить GitHub Releases",
            context.createConfigurationContext(russian).getString(R.string.settings_check_update),
        )
    }
}
