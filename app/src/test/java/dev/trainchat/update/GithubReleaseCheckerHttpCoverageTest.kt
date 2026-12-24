package dev.trainchat.update

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Covers HTTP status mapping and payload validation of the release checker without external network. */
class GithubReleaseCheckerHttpCoverageTest {
    private var originalFactory: ((URL) -> HttpURLConnection)? = null

    @Before
    fun setUp() {
        originalFactory = GithubReleaseChecker.connectionFactory
        GithubReleaseChecker.connectionFactory = { FakeHttpConnection(it, statusCode = 200) }
    }

    @After
    fun tearDown() {
        originalFactory?.let { GithubReleaseChecker.connectionFactory = it }
    }

    private class FakeHttpConnection(
        url: URL,
        private val statusCode: Int,
        private val payload: String = """{"tag_name":"v2.5.0","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v2.5.0"}""",
    ) : HttpURLConnection(url) {
        var disconnected = false
        var requestMethodValue: String? = null
        var connectTimeoutMs = 0
        var readTimeoutMs = 0
        val headers = mutableMapOf<String, String>()

        override fun connect() = Unit
        override fun disconnect() {
            disconnected = true
        }
        override fun usingProxy() = false
        override fun getResponseCode() = statusCode
        override fun getInputStream() = ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8))
        override fun setRequestMethod(method: String) {
            requestMethodValue = method
        }
        override fun getRequestMethod(): String = requestMethodValue ?: "GET"
        override fun setConnectTimeout(timeout: Int) {
            connectTimeoutMs = timeout
        }
        override fun setReadTimeout(timeout: Int) {
            readTimeoutMs = timeout
        }
        override fun setRequestProperty(key: String, value: String) {
            headers[key] = value
        }
    }

    private fun checkWith(
        code: Int,
        payload: String = """{"tag_name":"v2.5.0","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v2.5.0"}""",
        current: String = "2.4.2",
    ): Pair<VersionCheckResult, FakeHttpConnection> {
        var created: FakeHttpConnection? = null
        GithubReleaseChecker.connectionFactory = { FakeHttpConnection(it, code, payload).also { created = it } }
        val result = runBlocking { GithubReleaseChecker.check(current) }
        return result to checkNotNull(created)
    }

    @Test
    fun `rate limits and server errors map to service unavailable`() {
        for (code in listOf(403, 429, 500, 503, 599)) {
            val (result, connection) = checkWith(code)
            assertEquals(
                "HTTP $code must be SERVICE_UNAVAILABLE",
                VersionCheckResult.Failed(VersionCheckResult.Reason.SERVICE_UNAVAILABLE),
                result,
            )
            assertTrue("connection must be disconnected for HTTP $code", connection.disconnected)
            assertEquals("GET", connection.requestMethodValue)
            assertEquals(10_000, connection.connectTimeoutMs)
            assertEquals(10_000, connection.readTimeoutMs)
            assertEquals("application/vnd.github+json", connection.headers["Accept"])
            assertEquals("TrainChat-Android", connection.headers["User-Agent"])
        }
    }

    @Test
    fun `other non success codes map to network failure`() {
        for (code in listOf(100, 302, 404)) {
            val (result, connection) = checkWith(code)
            assertEquals("HTTP $code must be NETWORK", VersionCheckResult.Failed(VersionCheckResult.Reason.NETWORK), result)
            assertTrue("HTTP $code must disconnect", connection.disconnected)
        }
    }

    @Test
    fun `valid release payload produces update available or up to date`() {
        val newer = checkWith(200, current = "2.4.2")
        assertEquals(
            VersionCheckResult.UpdateAvailable(GithubRelease("2.5.0", "https://github.com/LastBan-D/TrainChat/releases/tag/v2.5.0")),
            newer.first,
        )
        assertTrue("successful response must disconnect", newer.second.disconnected)
        assertEquals(
            VersionCheckResult.UpToDate(GithubRelease("2.4.0", "https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0")),
            checkWith(200, """{"tag_name":"v2.4.0","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v2.4.0"}""").first,
        )
    }

    @Test
    fun `invalid payloads map to invalid response`() {
        val invalid = VersionCheckResult.Failed(VersionCheckResult.Reason.INVALID_RESPONSE)
        val payloads = listOf(
            "not json",
            """{"tag_name":"v2.5.0"}""",
            """{"html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v2.5.0"}""",
            """{"tag_name":"v2.5.0","html_url":"https://evil.example/release"}""",
            """{"tag_name":"nightly","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/nightly"}""",
            """{"tag_name":12,"html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v2.5.0"}""",
            """[]""",
        )
        for (payload in payloads) {
            val (result, connection) = checkWith(200, payload)
            assertEquals("invalid payload $payload", invalid, result)
            assertTrue("invalid payload $payload must disconnect", connection.disconnected)
        }
    }
}
