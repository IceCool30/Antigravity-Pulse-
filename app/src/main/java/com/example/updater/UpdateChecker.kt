package com.example.updater

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Latest published GitHub Release payload for Antigravity Pulse.
 *
 * @param tagName Release tag (e.g. `v1.2.4`).
 * @param releaseNotes Raw release body (may be null when GitHub omits it).
 * @param publishedAt ISO-8601 publish timestamp (may be null).
 * @param apkAssetUrl Browser download URL for the matching `Antigravity-Pulse-<tag>.apk` asset.
 * @param apkSizeBytes Reported asset size in bytes (may be null).
 * @param sha256SumsUrl Browser download URL for the release's `SHA256SUMS.txt` asset.
 * @param sha256 Optional SHA-256 supplied directly by the fallback manifest.
 * @param apkAssetName Exact filename of the APK asset for `SHA256SUMS.txt` verification.
 */
data class LatestRelease(
    val tagName: String,
    val releaseNotes: String?,
    val publishedAt: String?,
    val apkAssetUrl: String?,
    val apkSizeBytes: Long?,
    val sha256SumsUrl: String?,
    val sha256: String? = null,
    val apkAssetName: String? = null
) {
    /** Numeric release version without the leading `v` (e.g. `1.2.4`). */
    val versionName: String = tagName.trim().removePrefix("v").removePrefix("V")
}

sealed interface UpdateCheckResult {
    data class Success(
        val release: LatestRelease,
        val source: String
    ) : UpdateCheckResult

    data class Error(
        val userMessage: String,
        val technicalDetails: String
    ) : UpdateCheckResult
}

object UpdateChecker {
    const val REPO_OWNER = "IceCool30"
    const val REPO_NAME = "Antigravity-Pulse-"

    private const val GITHUB_RELEASES_PATH_PREFIX = "/$REPO_OWNER/$REPO_NAME/releases/"
    private const val API_RELEASES_PATH_PREFIX = "/repos/$REPO_OWNER/$REPO_NAME/releases"
    private const val RAW_REPO_PATH_PREFIX = "/$REPO_OWNER/$REPO_NAME/"
    private const val JSDELIVR_REPO_PATH_PREFIX = "/gh/$REPO_OWNER/$REPO_NAME@"

    internal val TAG_NAME_REGEX = Regex("^[vV]?[0-9]+(\\.[0-9]+)*([._-][a-zA-Z0-9]+)?$")

    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    /**
     * Direct GitHub HTML latest-release endpoint. Its HTTP 302 Location header points straight
     * to `/releases/tag/<tag>` with zero REST API rate limit.
     */
    const val LATEST_RELEASE_WEB_URL =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"

    /**
     * Raw, unauthenticated, rate-limit-free fallback. Updated with every release.
     */
    const val UPDATE_MANIFEST_URL =
        "https://raw.githubusercontent.com/$REPO_OWNER/$REPO_NAME/main/app/update-manifest.json"

    /**
     * Global CDN mirror of the update manifest for mobile carriers that throttle raw.githubusercontent.com.
     */
    const val CDN_MANIFEST_URL =
        "https://cdn.jsdelivr.net/gh/$REPO_OWNER/$REPO_NAME@main/app/update-manifest.json"

    const val CHECK_TIMEOUT_MS = 15_000L
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val MAX_REDIRECTS = 6
    private const val TAG = "PulseUpdateChecker"

    private val _latestAvailableRelease = MutableStateFlow<LatestRelease?>(null)
    val latestAvailableRelease: StateFlow<LatestRelease?> = _latestAvailableRelease.asStateFlow()

    internal fun isValidTagName(tagName: String): Boolean {
        val trimmed = tagName.trim()
        return trimmed.isNotEmpty() && TAG_NAME_REGEX.matches(trimmed)
    }

    private data class ParsedSemVer(
        val core: List<Int>,
        val preRelease: List<String>
    )

    private fun parseSemVer(raw: String): ParsedSemVer? {
        val stripped = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('+')
        if (stripped.isBlank()) return null

        val dashIndex = stripped.indexOf('-')
        val corePart = if (dashIndex >= 0) stripped.substring(0, dashIndex) else stripped
        val prePart = if (dashIndex >= 0) stripped.substring(dashIndex + 1).trim() else ""

        if (corePart.isBlank()) return null
        val coreSegments = corePart.split('.').map { segment ->
            segment.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
        if (coreSegments.isEmpty()) return null

        val preIdentifiers = if (prePart.isNotEmpty()) {
            prePart.split('.').filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
        return ParsedSemVer(core = coreSegments, preRelease = preIdentifiers)
    }

    /**
     * Compares two SemVer pre-release identifiers (e.g., `rc2` vs `rc1`, `rc10` vs `rc2`,
     * `beta` vs `alpha`, `1` vs `2`).
     */
    private fun comparePreReleaseIdentifier(a: String, b: String): Int {
        val aNum = a.toLongOrNull()
        val bNum = b.toLongOrNull()
        if (aNum != null && bNum != null) return aNum.compareTo(bNum)
        if (aNum != null) return -1
        if (bNum != null) return 1

        // Natural comparison for identifiers with numeric suffixes (e.g. rc10 > rc2)
        val aPrefix = a.takeWhile { !it.isDigit() }
        val bPrefix = b.takeWhile { !it.isDigit() }
        val aSuffix = a.drop(aPrefix.length)
        val bSuffix = b.drop(bPrefix.length)
        if (aPrefix.equals(bPrefix, ignoreCase = true) && aSuffix.isNotEmpty() && bSuffix.isNotEmpty()) {
            val aSuffixNum = aSuffix.toLongOrNull()
            val bSuffixNum = bSuffix.toLongOrNull()
            if (aSuffixNum != null && bSuffixNum != null) {
                return aSuffixNum.compareTo(bSuffixNum)
            }
        }
        return a.compareTo(b, ignoreCase = true)
    }

    /**
     * Pure semantic version comparison with SemVer pre-release precedence:
     * - Numeric dot-separated segments are compared component-wise (`1.10.0 > 1.9.9`).
     * - Stable releases outrank pre-releases of the same core version (`1.2.8 > 1.2.8-rc1`).
     * - Pre-releases compare identifiers naturally (`1.2.8-rc2 > 1.2.8-rc1`).
     */
    internal fun isNewer(latest: String, current: String): Boolean {
        val latestVer = parseSemVer(latest) ?: return false
        val currentVer = parseSemVer(current) ?: return true

        val maxCore = maxOf(latestVer.core.size, currentVer.core.size)
        for (index in 0 until maxCore) {
            val latestValue = latestVer.core.getOrElse(index) { 0 }
            val currentValue = currentVer.core.getOrElse(index) { 0 }
            if (latestValue != currentValue) return latestValue > currentValue
        }

        val latestPre = latestVer.preRelease
        val currentPre = currentVer.preRelease
        if (latestPre.isEmpty() && currentPre.isEmpty()) return false
        if (latestPre.isEmpty() && currentPre.isNotEmpty()) return true
        if (latestPre.isNotEmpty() && currentPre.isEmpty()) return false

        val minPre = minOf(latestPre.size, currentPre.size)
        for (index in 0 until minPre) {
            val cmp = comparePreReleaseIdentifier(latestPre[index], currentPre[index])
            if (cmp != 0) return cmp > 0
        }
        return latestPre.size > currentPre.size
    }

    /**
     * Backwards-compatible helper returning the latest release or null on error.
     */
    suspend fun checkForUpdate(context: Context): LatestRelease? {
        return when (val result = checkForUpdateDetailed(context)) {
            is UpdateCheckResult.Success -> result.release
            is UpdateCheckResult.Error -> null
        }
    }

    /**
     * Resilient 4-tier release lookup confined to [Dispatchers.IO]:
     * 1. GitHub Releases REST API (`api.github.com`)
     * 2. Direct GitHub `/releases/latest` HTTP redirect (`github.com`, no API rate limit)
     * 3. Raw GitHub manifest (`raw.githubusercontent.com`, cache-busted)
     * 4. jsDelivr CDN mirror (`cdn.jsdelivr.net`, carrier-block fallback)
     */
    suspend fun checkForUpdateDetailed(context: Context): UpdateCheckResult = withContext(Dispatchers.IO) {
        if (BuildConfig.VERSION_NAME.isBlank()) {
            return@withContext UpdateCheckResult.Error(
                userMessage = "App version metadata is missing.",
                technicalDetails = "BuildConfig.VERSION_NAME is blank"
            )
        }

        val diagnostics = mutableListOf<String>()

        // Tier 1: GitHub Releases REST API
        val apiResult = runCatching { fetchFromApi() }
        apiResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        apiResult.getOrNull()?.let { release ->
            recordDiscoveredRelease(release)
            return@withContext UpdateCheckResult.Success(release, source = "GitHub Releases API")
        }
        apiResult.exceptionOrNull()?.let { err ->
            val msg = "API: ${err.message ?: err.javaClass.simpleName}"
            diagnostics += msg
            Log.w(TAG, msg)
        }

        // Tier 2: Direct GitHub web /releases/latest redirect (zero API rate limit)
        val redirectResult = runCatching { fetchFromLatestRedirect() }
        redirectResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        redirectResult.getOrNull()?.let { redirectRelease ->
            // Best-effort enrichment from manifest if it matches the same tag
            val enrichResult = runCatching {
                val manifest = fetchFromManifestUrl("$UPDATE_MANIFEST_URL?ts=${System.currentTimeMillis()}")
                if (manifest.versionName == redirectRelease.versionName) {
                    redirectRelease.copy(
                        releaseNotes = manifest.releaseNotes ?: redirectRelease.releaseNotes,
                        publishedAt = manifest.publishedAt ?: redirectRelease.publishedAt,
                        apkSizeBytes = manifest.apkSizeBytes ?: redirectRelease.apkSizeBytes,
                        sha256 = manifest.sha256 ?: redirectRelease.sha256,
                        apkAssetName = manifest.apkAssetName ?: redirectRelease.apkAssetName
                    )
                } else {
                    redirectRelease
                }
            }
            enrichResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val enriched = enrichResult.getOrDefault(redirectRelease)
            recordDiscoveredRelease(enriched)
            return@withContext UpdateCheckResult.Success(enriched, source = "GitHub Releases")
        }
        redirectResult.exceptionOrNull()?.let { err ->
            val msg = "GitHub redirect: ${err.message ?: err.javaClass.simpleName}"
            diagnostics += msg
            Log.w(TAG, msg)
        }

        // Tier 3: Raw GitHub manifest (cache-busted)
        val rawManifestResult = runCatching {
            fetchFromManifestUrl("$UPDATE_MANIFEST_URL?ts=${System.currentTimeMillis()}")
        }
        rawManifestResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        rawManifestResult.getOrNull()?.let { release ->
            recordDiscoveredRelease(release)
            return@withContext UpdateCheckResult.Success(release, source = "Release Manifest")
        }
        rawManifestResult.exceptionOrNull()?.let { err ->
            val msg = "Raw manifest: ${err.message ?: err.javaClass.simpleName}"
            diagnostics += msg
            Log.w(TAG, msg)
        }

        // Tier 4: jsDelivr CDN mirror of update-manifest.json
        val cdnResult = runCatching {
            fetchFromManifestUrl("$CDN_MANIFEST_URL?ts=${System.currentTimeMillis()}")
        }
        cdnResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        cdnResult.getOrNull()?.let { release ->
            recordDiscoveredRelease(release)
            return@withContext UpdateCheckResult.Success(release, source = "CDN Mirror")
        }
        cdnResult.exceptionOrNull()?.let { err ->
            val msg = "CDN manifest: ${err.message ?: err.javaClass.simpleName}"
            diagnostics += msg
            Log.w(TAG, msg)
        }

        val detailString = diagnostics.joinToString(" | ").ifBlank { "No release metadata returned" }
        val userMessage = when {
            detailString.contains("UnknownHostException", ignoreCase = true) ||
                detailString.contains("Unable to resolve host", ignoreCase = true) ->
                "Unable to reach GitHub right now. Check your internet or DNS connection and try again."
            detailString.contains("Timeout", ignoreCase = true) ->
                "Connection to GitHub timed out. Please retry when your connection stabilizes."
            detailString.contains("HTTP 403", ignoreCase = true) ||
                detailString.contains("HTTP 429", ignoreCase = true) ->
                "GitHub temporarily rate-limited update checks from this network. Please retry in a moment."
            else ->
                "Could not fetch release info right now ($detailString)."
        }
        UpdateCheckResult.Error(userMessage = userMessage, technicalDetails = detailString)
    }

    private fun recordDiscoveredRelease(release: LatestRelease) {
        if (isNewer(release.tagName, BuildConfig.VERSION_NAME)) {
            _latestAvailableRelease.value = release
        } else {
            _latestAvailableRelease.value = null
        }
    }

    /**
     * Strict HTTPS + host + repository path prefix allowlist for self-update endpoints.
     * Asset redirect hosts (`objects.githubusercontent.com` / `release-assets.githubusercontent.com`)
     * are accepted ONLY when [allowAssetRedirectHosts] is `true` (following a redirect from a
     * verified `github.com/IceCool30/Antigravity-Pulse-/releases/` URL).
     */
    internal fun isTrustedUpdateHost(
        urlString: String,
        allowAssetRedirectHosts: Boolean = false
    ): Boolean {
        return try {
            val trimmed = urlString.trim()
            if (trimmed.contains('\\')) return false
            val uri = URI(trimmed)
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (uri.rawUserInfo != null) return false

            val rawPath = uri.rawPath.orEmpty()
            val normalizedPath = uri.normalize().path.orEmpty()
            if (rawPath.contains("..") || rawPath.contains("%2e", ignoreCase = true) ||
                rawPath.contains("%5c", ignoreCase = true) || normalizedPath.contains("..")
            ) {
                return false
            }

            val host = uri.host?.lowercase()?.trimEnd('.').orEmpty()
            when (host) {
                "github.com" -> normalizedPath.startsWith(GITHUB_RELEASES_PATH_PREFIX)
                "api.github.com" -> normalizedPath.startsWith(API_RELEASES_PATH_PREFIX)
                "raw.githubusercontent.com" -> normalizedPath.startsWith(RAW_REPO_PATH_PREFIX)
                "cdn.jsdelivr.net" -> normalizedPath.startsWith(JSDELIVR_REPO_PATH_PREFIX)
                "objects.githubusercontent.com",
                "release-assets.githubusercontent.com" -> allowAssetRedirectHosts && normalizedPath.startsWith("/")
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    internal fun isVerifiedGithubReleaseUrl(urlString: String): Boolean {
        return try {
            val uri = URI(urlString.trim())
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.rawUserInfo == null &&
                uri.host?.lowercase()?.trimEnd('.') == "github.com" &&
                uri.normalize().path.orEmpty().startsWith(GITHUB_RELEASES_PATH_PREFIX) &&
                !uri.rawPath.orEmpty().contains("..")
        } catch (_: Exception) {
            false
        }
    }

    private fun openHttpsFollowingRedirects(
        initialUrl: String,
        acceptHeader: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): Pair<Int, String> {
        var currentUrl = initialUrl
        var cameFromGithubRelease = false
        repeat(MAX_REDIRECTS + 1) {
            if (!isTrustedUpdateHost(currentUrl, allowAssetRedirectHosts = cameFromGithubRelease)) {
                throw SecurityException("Blocked untrusted update host: $currentUrl")
            }
            if (isVerifiedGithubReleaseUrl(currentUrl)) {
                cameFromGithubRelease = true
            }
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = CHECK_TIMEOUT_MS.toInt()
                connection.readTimeout = CHECK_TIMEOUT_MS.toInt()
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Accept", acceptHeader)
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("Pragma", "no-cache")
                connection.setRequestProperty(
                    "User-Agent",
                    "AntigravityPulse/${BuildConfig.VERSION_NAME} (Android-AutoUpdate)"
                )
                extraHeaders.forEach { (k, v) -> connection.setRequestProperty(k, v) }

                val responseCode = connection.responseCode
                if (responseCode in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank()) {
                        throw IllegalStateException("HTTP $responseCode redirect without Location")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    return@repeat
                }
                val stream: InputStream? =
                    if (responseCode in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                return responseCode to body
            } finally {
                connection.disconnect()
            }
        }
        throw IllegalStateException("Too many redirects while checking for updates")
    }

    private fun fetchFromApi(): LatestRelease {
        val (code, body) = openHttpsFollowingRedirects(
            initialUrl = LATEST_RELEASE_API_URL,
            acceptHeader = "application/vnd.github+json",
            extraHeaders = mapOf("X-GitHub-Api-Version" to "2022-11-28")
        )
        if (code !in 200..299 || body.isBlank()) {
            throw IllegalStateException("HTTP $code")
        }
        return parseReleaseJson(JSONObject(body))
            ?: throw IllegalStateException("Missing tag or APK asset in GitHub API payload")
    }

    internal fun parseReleaseJson(json: JSONObject): LatestRelease? {
        val tagName = json.optString("tag_name").trim()
        if (!isValidTagName(tagName)) return null
        val releaseNotes = if (json.has("body") && !json.isNull("body")) json.optString("body") else null
        val publishedAt = if (json.has("published_at") && !json.isNull("published_at")) json.optString("published_at") else null
        val assets = json.optJSONArray("assets") ?: JSONArray()

        var exactApkUrl: String? = null
        var exactApkSize: Long? = null
        var exactApkName: String? = null
        var fallbackApkUrl: String? = null
        var fallbackApkSize: Long? = null
        var fallbackApkName: String? = null
        var sha256SumsUrl: String? = null

        val expectedAssetName = "Antigravity-Pulse-$tagName.apk"
        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val assetName = asset.optString("name").trim()
            val downloadUrl = asset.optString("browser_download_url").trim()
            val size = asset.optLong("size").takeIf { it > 0 }
            if (downloadUrl.isBlank() || !isTrustedUpdateHost(downloadUrl)) continue
            when {
                assetName.equals(expectedAssetName, ignoreCase = true) -> {
                    exactApkUrl = downloadUrl
                    exactApkSize = size
                    exactApkName = assetName
                }
                assetName.endsWith(".apk", ignoreCase = true) && fallbackApkUrl == null -> {
                    fallbackApkUrl = downloadUrl
                    fallbackApkSize = size
                    fallbackApkName = assetName
                }
                assetName.equals("SHA256SUMS.txt", ignoreCase = true) -> {
                    sha256SumsUrl = downloadUrl
                }
            }
        }
        val resolvedApkUrl = exactApkUrl ?: fallbackApkUrl ?: return null
        val resolvedApkSize = if (exactApkUrl != null) exactApkSize else fallbackApkSize
        val resolvedApkName = if (exactApkUrl != null) exactApkName else fallbackApkName
        return LatestRelease(
            tagName = tagName,
            releaseNotes = releaseNotes,
            publishedAt = publishedAt,
            apkAssetUrl = resolvedApkUrl,
            apkSizeBytes = resolvedApkSize,
            sha256SumsUrl = sha256SumsUrl,
            apkAssetName = resolvedApkName
        )
    }

    private fun fetchFromLatestRedirect(): LatestRelease {
        val connection = URL(LATEST_RELEASE_WEB_URL).openConnection() as HttpURLConnection
        val code: Int
        val location: String
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CHECK_TIMEOUT_MS.toInt()
            connection.readTimeout = CHECK_TIMEOUT_MS.toInt()
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty(
                "User-Agent",
                "AntigravityPulse/${BuildConfig.VERSION_NAME} (Android-AutoUpdate)"
            )
            code = connection.responseCode
            location = connection.getHeaderField("Location").orEmpty()
        } finally {
            connection.disconnect()
        }

        if (code !in listOf(301, 302, 303, 307, 308) || location.isBlank()) {
            throw IllegalStateException("HTTP $code (no redirect target)")
        }
        val tagName = extractTagFromReleaseRedirectUrl(location)
            ?: throw IllegalStateException("Could not parse release tag from $location")
        val assetName = "Antigravity-Pulse-$tagName.apk"
        return LatestRelease(
            tagName = tagName,
            releaseNotes = null,
            publishedAt = null,
            apkAssetUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tagName/$assetName",
            apkSizeBytes = null,
            sha256SumsUrl = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tagName/SHA256SUMS.txt",
            sha256 = null,
            apkAssetName = assetName
        )
    }

    internal fun extractTagFromReleaseRedirectUrl(location: String): String? {
        val marker = "/releases/tag/"
        val idx = location.indexOf(marker)
        if (idx < 0) return null
        val rawTag = location.substring(idx + marker.length)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .trim()
        return rawTag.takeIf { isValidTagName(it) }
    }

    private fun fetchFromManifestUrl(url: String): LatestRelease {
        val (code, body) = openHttpsFollowingRedirects(
            initialUrl = url,
            acceptHeader = "application/json, text/plain, */*"
        )
        if (code !in 200..299 || body.isBlank()) {
            throw IllegalStateException("HTTP $code")
        }
        return parseManifestJson(JSONObject(body))
            ?: throw IllegalStateException("Invalid manifest JSON")
    }

    internal fun parseManifestJson(json: JSONObject): LatestRelease? {
        val tagName = json.optString("tagName").ifBlank { json.optString("tag_name") }.trim()
        val apkUrl = json.optString("apkUrl").ifBlank { json.optString("apkAssetUrl") }.trim()
        if (!isValidTagName(tagName) || apkUrl.isBlank() || !isTrustedUpdateHost(apkUrl)) return null
        val rawShaSumsUrl = json.optString("sha256SumsUrl").trim().ifBlank { null }
        val safeShaSumsUrl = rawShaSumsUrl?.takeIf { isTrustedUpdateHost(it) }
        val sha256 = json.optString("sha256").trim().ifBlank { null }
        val explicitAssetName = json.optString("apkAssetName").trim().ifBlank { null }
            ?: apkUrl.substringAfterLast('/').substringBefore('?').trim().takeIf {
                it.endsWith(".apk", ignoreCase = true) && !it.contains("..") && !it.contains('\\')
            }
        return LatestRelease(
            tagName = tagName,
            releaseNotes = json.optString("releaseNotes").ifBlank { null },
            publishedAt = json.optString("publishedAt").ifBlank { null },
            apkAssetUrl = apkUrl,
            apkSizeBytes = json.optLong("apkSizeBytes").takeIf { it > 0 },
            sha256SumsUrl = safeShaSumsUrl,
            sha256 = sha256,
            apkAssetName = explicitAssetName
        )
    }
}
