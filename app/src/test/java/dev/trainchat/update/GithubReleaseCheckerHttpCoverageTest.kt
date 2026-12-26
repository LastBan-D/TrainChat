package dev.trainchat.update

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    private open class FakeHttpConnection(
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
        val connection = checkNotNull(created)
        assertEquals("https://api.github.com/repos/LastBan-D/TrainChat/releases/latest", connection.url.toString())
        assertEquals("GET", connection.requestMethodValue)
        assertEquals(false, connection.instanceFollowRedirects)
        return result to connection
    }

    @Test
    fun `oversized response is rejected and disconnected`() {
        val json = """{"tag_name":"v3.0.0","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v3.0.0"}"""
        val (result, connection) = checkWith(200, " ".repeat(256 * 1024) + json)
        assertEquals(VersionCheckResult.Failed(VersionCheckResult.Reason.INVALID_RESPONSE), result)
        assertTrue(connection.disconnected)
    }

    @Test
    fun `response and stream failures both disconnect`() = runBlocking {
        for (failEarly in listOf(true, false)) {
            val connection = object : FakeHttpConnection(URL("https://example.org"), 200) {
                override fun getResponseCode(): Int = if (failEarly) throw java.io.IOException() else 200
                override fun getInputStream(): ByteArrayInputStream = throw java.io.IOException()
            }
            GithubReleaseChecker.connectionFactory = { connection }
            assertEquals(VersionCheckResult.Failed(VersionCheckResult.Reason.NETWORK), GithubReleaseChecker.check("2.4.2"))
            assertTrue(connection.disconnected)
        }
    }

    @Test
    fun `cancellation disconnects a blocked response`() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val released = java.util.concurrent.CountDownLatch(1)
        val connection = object : FakeHttpConnection(URL("https://example.org"), 200) {
            override fun getResponseCode(): Int {
                waiting.complete(Unit)
                check(released.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return 200
            }

            override fun disconnect() {
                super.disconnect()
                released.countDown()
            }
        }
        GithubReleaseChecker.connectionFactory = { connection }
        withTimeout(3_000) {
            val job = launch { GithubReleaseChecker.check("2.4.2") }
            waiting.await()
            job.cancelAndJoin()
            assertTrue(connection.disconnected)
        }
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
