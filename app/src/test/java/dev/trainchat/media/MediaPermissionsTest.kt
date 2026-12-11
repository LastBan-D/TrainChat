package dev.trainchat.media

import android.Manifest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class MediaPermissionsTest {

    private fun grants(vararg granted: String): (String) -> Boolean = { it in granted }

    @Test
    @Config(sdk = [34])
    fun `android 14 asks for video and selected media`() {
        assertArrayEquals(
            arrayOf(
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            ),
            MediaPermissions.required(),
        )
    }

    @Test
    @Config(sdk = [33])
    fun `android 13 asks only for video`() {
        assertArrayEquals(
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO),
            MediaPermissions.required(),
        )
    }

    @Test
    @Config(sdk = [31])
    fun `android 12 asks for external storage`() {
        assertArrayEquals(
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
            MediaPermissions.required(),
        )
    }

    @Test
    @Config(sdk = [34])
    fun `android 14 partial grant is access but not full access`() {
        val partial = grants(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

        assertTrue(MediaPermissions.hasAccess(34, partial))
        assertFalse(MediaPermissions.hasFullAccess(34, partial))
    }

    @Test
    @Config(sdk = [34])
    fun `android 14 full grant is full access`() {
        val full = grants(Manifest.permission.READ_MEDIA_VIDEO)

        assertTrue(MediaPermissions.hasAccess(34, full))
        assertTrue(MediaPermissions.hasFullAccess(34, full))
    }

    @Test
    @Config(sdk = [34])
    fun `android 14 denied is no access`() {
        val denied = grants()

        assertFalse(MediaPermissions.hasAccess(34, denied))
        assertFalse(MediaPermissions.hasFullAccess(34, denied))
    }

    @Test
    @Config(sdk = [31])
    fun `android 12 external storage is full access`() {
        val granted = grants(Manifest.permission.READ_EXTERNAL_STORAGE)

        assertTrue(MediaPermissions.hasAccess(31, granted))
        assertTrue(MediaPermissions.hasFullAccess(31, granted))
    }
}
