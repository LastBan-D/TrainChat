package dev.trainchat.ui

import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionFailurePolicy
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.net.WifiErrorKind
import dev.trainchat.ui.join.decodePairingQr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LocaleResourcesTest {
    @Test
    fun `Android locale selection resolves representative watch and update labels`() {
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

    @Test
    fun `englishUiUsesResourcesForInvalidQrAndHotspotError`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val english = Configuration(context.resources.configuration).apply {
            setLocale(java.util.Locale.ENGLISH)
        }
        val enContext = context.createConfigurationContext(english)
        val russian = Configuration(context.resources.configuration).apply {
            setLocale(java.util.Locale.forLanguageTag("ru"))
        }
        val ruContext = context.createConfigurationContext(russian)

        // Invalid QR must be reported through the localized generic resource,
        // never through the Russian technical exception message.
        var decoded: PairingPayload? = null
        var errorText: String? = "not-called"
        decodePairingQr("not-a-room-code", onDecoded = { decoded = it }, onError = { errorText = it })
        assertNull(decoded)
        assertNull("technical exception details must not reach the UI", errorText)
        assertFalse(enContext.getString(R.string.join_bad_code).any { it in 'А'..'я' })

        // Every hotspot/Wi-Fi failure kind maps to a non-empty localized resource.
        WifiErrorKind.entries.forEach { kind ->
            val englishMessage = enContext.getString(ConnectionFailurePolicy.wifiFailureMessageRes(kind))
            assertTrue("English message for $kind is blank", englishMessage.isNotBlank())
            assertFalse("English message for $kind leaks Russian: $englishMessage", englishMessage.any { it in 'А'..'я' })
            val russianMessage = ruContext.getString(ConnectionFailurePolicy.wifiFailureMessageRes(kind))
            assertTrue("Russian message for $kind is blank", russianMessage.isNotBlank())
        }
    }
}
