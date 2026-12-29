package dev.trainchat.update

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GithubReleaseCheckerTest {
    @Test
    fun newerApkForSameTag() = runBlocking {
        val releaseUrl = "https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.2"
        val latest = requireNotNull(
            GithubReleaseChecker.parseRelease(
                """{"tag_name":"v2.4.2","html_url":"$releaseUrl","assets":[{"name":"TrainChat-2.4.2-build39.apk"}]}""",
            ),
        )
        assertTrue(GithubReleaseChecker.check("2.4.2", 38) { latest } is VersionCheckResult.UpdateAvailable)
        assertTrue(GithubReleaseChecker.check("2.4.2", 39) { latest } is VersionCheckResult.UpToDate)
        assertTrue(GithubReleaseChecker.check("2.4.3", 40) { latest } is VersionCheckResult.UpToDate)
    }

    @Test
    fun `published release apk uses versionCode from release notes`() = runBlocking {
        val url = "https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.4"
        val latest = requireNotNull(
            GithubReleaseChecker.parseRelease(
                """{"tag_name":"v2.4.4","html_url":"$url","body":"VersionCode: 42\nInstall over the previous version.",""" +
                    """"assets":[{"name":"TrainChat-2.4.4-release.apk"}]}""",
            ),
        )
        assertEquals(42, latest.build)
        assertTrue(GithubReleaseChecker.check("2.4.4", 41) { latest } is VersionCheckResult.UpdateAvailable)
        assertTrue(GithubReleaseChecker.check("2.4.4", 42) { latest } is VersionCheckResult.UpToDate)
    }

    @Test
    fun `parses only releases from the project repository`() {
        assertEquals(
            GithubRelease("2.5.0", "https://github.com/LastBan-D/TrainChat/releases/tag/v2.5.0"),
            GithubReleaseChecker.parseRelease(
                """{"tag_name":"v2.5.0","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v2.5.0"}""",
            ),
        )
        assertEquals(
            null,
            GithubReleaseChecker.parseRelease(
                """{"tag_name":"v2.5.0","html_url":"https://attacker.example/release"}""",
            ),
        )
    }

    @Test
    fun `malformed asset entries and non numeric builds are ignored`() {
        val url = "https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.3"
        val release = requireNotNull(
            GithubReleaseChecker.parseRelease(
                """{"tag_name":"v2.4.3","html_url":"$url","assets":[{},{"name":"TrainChat-2.4.3-buildX.apk"},{"name":"trainchat.apk"}]}""",
            ),
        )
        assertEquals("2.4.3", release.version)
        assertEquals(null, release.build)
        assertEquals(null, GithubReleaseChecker.parseRelease("""{"tag_name":"v2.4.3","html_url":"$url","assets":{}}"""))
        assertEquals(null, GithubReleaseChecker.parseRelease("""{"tag_name":"v2.4.3","html_url":"$url","assets":[{"name":{"x":1}}]}"""))
    }

    @Test
    fun `compares installed version and ignores development suffix`() = runBlocking {
        val newer = GithubReleaseChecker.check("2.4.0-dev") {
            GithubRelease("v2.5.0", "https://github.com/LastBan-D/TrainChat/releases/tag/v2.5.0")
        }
        val current = GithubReleaseChecker.check("2.4.0") {
            GithubRelease("v2.4.0", "https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0")
        }
        val older = GithubReleaseChecker.check("2.4.2") {
            GithubRelease("v2.4.1", "https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.1")
        }

        assertTrue(newer is VersionCheckResult.UpdateAvailable)
        assertTrue(current is VersionCheckResult.UpToDate)
        assertTrue(older is VersionCheckResult.UpToDate)
    }

    @Test
    fun `overflow in any installed or available version component is invalid`() = runBlocking {
        val releaseUrl = "https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.2"
        val invalid = VersionCheckResult.Failed(VersionCheckResult.Reason.INVALID_RESPONSE)
        for (version in listOf("2147483648.4.2", "2.2147483648.2", "2.4.2147483648")) {
            assertEquals(invalid, GithubReleaseChecker.check(version) { error("loader must not be called") })
            assertEquals(invalid, GithubReleaseChecker.check("2.4.1") { GithubRelease(version, releaseUrl) })
        }
    }

    @Test
    fun `network failure is a user visible result`() = runBlocking {
        val result = GithubReleaseChecker.check("2.4.0") { throw IOException("offline") }
        assertEquals(VersionCheckResult.Failed(VersionCheckResult.Reason.NETWORK), result)
    }

    @Test
    fun `GitHub rate limit is reported as a temporary service failure`() = runBlocking {
        val result = GithubReleaseChecker.check("2.4.0") { throw ReleaseServiceUnavailableException() }
        assertEquals(VersionCheckResult.Failed(VersionCheckResult.Reason.SERVICE_UNAVAILABLE), result)
    }

    @Test
    fun `coroutine cancellation is not converted into a network failure`() = runBlocking {
        val cancellation = CancellationException("cancelled")
        val thrown = runCatching {
            GithubReleaseChecker.check("2.4.0") { throw cancellation }
        }.exceptionOrNull()

        assertTrue(thrown === cancellation)
    }
}
