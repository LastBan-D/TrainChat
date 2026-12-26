package dev.trainchat.di

import android.content.Intent
import android.net.Uri
import dev.trainchat.media.releasePersistableUriGrant
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PersistableUriGrantTest {
    @Test
    fun `old read grant is released once with read flag`() {
        var releasedUri: Uri? = null
        var releasedFlags = 0

        releasePersistableUriGrant("content://library/old", { uri, flags ->
            releasedUri = uri
            releasedFlags = flags
        })

        assertEquals(Uri.parse("content://library/old"), releasedUri)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, releasedFlags)
    }

    @Test
    fun `missing grant is ignored and revoked grant errors are contained`() {
        var calls = 0
        releasePersistableUriGrant(null) { _, _ -> calls++ }
        releasePersistableUriGrant("content://library/revoked") { _, _ ->
            calls++
            error("already revoked")
        }

        assertEquals(1, calls)
    }
}
