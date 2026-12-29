package dev.trainchat.update

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class GithubRelease(val version: String, val url: String, val build: Int? = null)

sealed interface VersionCheckResult {
    data class UpdateAvailable(val release: GithubRelease) : VersionCheckResult
    data class UpToDate(val release: GithubRelease) : VersionCheckResult
    data class Failed(val reason: Reason) : VersionCheckResult

    enum class Reason { NETWORK, INVALID_RESPONSE, SERVICE_UNAVAILABLE }
}

internal class ReleaseServiceUnavailableException : Exception()

/** Explicit, one-shot release lookup. No background requests or usage analytics. */
object GithubReleaseChecker {
    private val versionPattern = Regex("""^v?(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$""")
    private class InvalidReleaseException : Exception()

    /** Test seam: replaces the HTTP connection factory without touching production defaults. */
    @androidx.annotation.VisibleForTesting
    internal var connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }

    suspend fun check(currentVersion: String, currentCode: Int? = null): VersionCheckResult = check(
        currentVersion,
        currentCode,
        ::fetchLatest,
    )

    @Suppress("ReturnCount") // Каждый исход ручной проверки маппится в отдельный понятный статус.
    internal suspend fun check(
        currentVersion: String,
        currentCode: Int? = null,
        loadLatest: suspend () -> GithubRelease,
    ): VersionCheckResult {
        val current = parseVersion(currentVersion) ?: return VersionCheckResult.Failed(VersionCheckResult.Reason.INVALID_RESPONSE)
        val latest = try {
            loadLatest()
        } catch (_: InvalidReleaseException) {
            return VersionCheckResult.Failed(VersionCheckResult.Reason.INVALID_RESPONSE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ReleaseServiceUnavailableException) {
            return VersionCheckResult.Failed(VersionCheckResult.Reason.SERVICE_UNAVAILABLE)
        } catch (_: IOException) {
            return VersionCheckResult.Failed(VersionCheckResult.Reason.NETWORK)
        } catch (_: Exception) {
            return VersionCheckResult.Failed(VersionCheckResult.Reason.NETWORK)
        }
        val available = parseVersion(latest.version)
            ?: return VersionCheckResult.Failed(VersionCheckResult.Reason.INVALID_RESPONSE)
        val newerBuild = available == current && currentCode != null && (latest.build ?: 0) > currentCode
        return if (available > current || newerBuild) {
            VersionCheckResult.UpdateAvailable(latest)
        } else {
            VersionCheckResult.UpToDate(latest)
        }
    }

    internal fun parseRelease(json: String): GithubRelease? = runCatching {
        val objectValue = Json.parseToJsonElement(json).jsonObject
        val tag = objectValue.getValue("tag_name").jsonPrimitive.content
        val url = objectValue.getValue("html_url").jsonPrimitive.content
        require(url.startsWith("https://github.com/LastBan-D/TrainChat/releases/"))
        require(parseVersion(tag) != null)
        val version = tag.removePrefix("v")
        val pattern = Regex("""TrainChat-${Regex.escape(version)}-build(\d+)\.apk""")
        val assetBuild = objectValue["assets"]?.jsonArray?.mapNotNull { asset ->
            val name = asset.jsonObject["name"]?.jsonPrimitive?.content.orEmpty()
            pattern.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()
        }?.maxOrNull()
        // Published assets use TrainChat-<version>-release.apk. Same-tag
        // rebuilds are distinguished by the versionCode in release notes.
        val releaseBuild = objectValue["body"]?.jsonPrimitive?.content
            ?.let { Regex("""(?im)^versionCode\s*[:=]?\s*(\d+)\s*$""").find(it) }
            ?.groupValues?.get(1)?.toIntOrNull()
        val build = assetBuild ?: releaseBuild
        GithubRelease(version, url, build)
    }.getOrNull()

    private suspend fun fetchLatest(): GithubRelease = withContext(Dispatchers.IO) {
        val connection = connectionFactory(URL("https://api.github.com/repos/LastBan-D/TrainChat/releases/latest"))
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                Dispatchers.IO.dispatch(continuation.context) { connection.disconnect() }
            }
            val result = runCatching {
                try {
                    continuation.context.ensureActive()
                    requestRelease(connection) { continuation.context.ensureActive() }
                } finally {
                    connection.disconnect()
                }
            }
            continuation.resumeWith(result)
        }
    }

    private const val MAX_RESPONSE_BYTES = 256 * 1024

    private fun requestRelease(connection: HttpURLConnection, checkActive: () -> Unit): GithubRelease {
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("User-Agent", "TrainChat-Android")
        checkResponseCode(connection.responseCode)
        val payload = readPayload(connection, checkActive)
        return parseRelease(payload) ?: throw InvalidReleaseException()
    }

    private fun checkResponseCode(responseCode: Int) {
        if (responseCode == 403 || responseCode == 429 || responseCode in 500..599) {
            throw ReleaseServiceUnavailableException()
        }
        if (responseCode !in 200..299) throw IOException("GitHub returned HTTP $responseCode")
    }

    private fun readPayload(connection: HttpURLConnection, checkActive: () -> Unit): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        connection.inputStream.use { input ->
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (out.size() + count > MAX_RESPONSE_BYTES) throw InvalidReleaseException()
                out.write(buffer, 0, count)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun parseVersion(value: String): Version? {
        val match = versionPattern.matchEntire(value) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues[3].toIntOrNull() ?: return null
        return Version(major, minor, patch)
    }

    private data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
        override fun compareTo(other: Version): Int = compareValuesBy(this, other, Version::major, Version::minor, Version::patch)
    }
}
