package com.example.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.SystemClock
import androidx.core.content.pm.PackageInfoCompat
import com.example.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

enum class UpdateDownloadStatus {
    IDLE,
    DOWNLOADING,
    VERIFYING,
    SUCCESS,
    FAILED
}

data class UpdateDownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val percent: Int
)

data class UpdateDownloadState(
    val status: UpdateDownloadStatus,
    val progress: UpdateDownloadProgress?,
    val error: String?,
    val downloadedFile: File? = null
)

/**
 * Downloads the candidate APK from GitHub Releases into `cacheDir/update/`, computes and verifies
 * its SHA-256 against the release `SHA256SUMS.txt` (preferring Release checksums over manifest),
 * and validates the APK's package name, version code (anti-downgrade), and signing certificate
 * digest against the currently installed app before allowing installation.
 */
object UpdateDownloader {

    private val _state = MutableStateFlow(UpdateDownloadState(UpdateDownloadStatus.IDLE, null, null))
    val state: StateFlow<UpdateDownloadState> = _state.asStateFlow()

    private val downloadMutex = Mutex()

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val DOWNLOAD_TIMEOUT_MS = 90_000
    private const val IO_BUFFER_SIZE = 65_536
    private const val MAX_REDIRECTS = 6
    private const val MAX_APK_SIZE_BYTES = 250L * 1024L * 1024L
    private const val PROGRESS_EMIT_INTERVAL_MS = 100L

    /** Resets the download state machine (e.g. after a user taps Retry). */
    fun reset() {
        _state.value = UpdateDownloadState(UpdateDownloadStatus.IDLE, null, null)
    }

    /**
     * Downloads + SHA-256 + APK signature/version verifies the APK for [release].
     * Serialized/guarded via [downloadMutex] so concurrent calls never clobber temp files.
     */
    suspend fun downloadApk(context: Context, release: LatestRelease): File = withContext(Dispatchers.IO) {
        if (!downloadMutex.tryLock()) {
            throw IllegalStateException("An update download is already in progress.")
        }
        try {
            downloadApkLocked(context, release)
        } finally {
            downloadMutex.unlock()
        }
    }

    private suspend fun downloadApkLocked(context: Context, release: LatestRelease): File {
        if (!UpdateChecker.isValidTagName(release.tagName)) {
            failAndThrow("Invalid release tag format: ${release.tagName}")
        }

        val apkFileName = resolveSafeApkFileName(release)
        val apkUrl = release.apkAssetUrl
            ?: failAndThrow("Release ${release.tagName} did not include a downloadable APK asset.")

        if (!UpdateChecker.isTrustedUpdateHost(apkUrl, allowAssetRedirectHosts = false)) {
            failAndThrow("Blocked untrusted download host for $apkFileName.")
        }

        // Prefer SHA256SUMS.txt from the GitHub Release over manifest sha256 whenever available
        val expectedSha256 = release.sha256SumsUrl?.let { sumsUrl ->
            if (!UpdateChecker.isTrustedUpdateHost(sumsUrl, allowAssetRedirectHosts = false)) {
                failAndThrow("Blocked untrusted checksum host.")
            }
            downloadText(sumsUrl)?.let { parseSha256Sums(it, apkFileName) }
        }
            ?: release.sha256?.takeIf { it.matches(Regex("(?i)[a-f0-9]{64}")) }
            ?: failAndThrow("Release ${release.tagName} did not include a verifiable SHA-256 checksum.")

        val updateDir = File(context.cacheDir, "update")
        if (!updateDir.exists() && !updateDir.mkdirs()) {
            failAndThrow("Could not create local update cache directory.")
        }
        val canonicalUpdateDir = updateDir.canonicalFile

        // Clean up any stale older APKs in cacheDir/update before writing the new file
        updateDir.listFiles()?.forEach { existing ->
            if (existing.isFile && (existing.name.endsWith(".apk", ignoreCase = true) ||
                    existing.name.endsWith(".part", ignoreCase = true))
            ) {
                existing.delete()
            }
        }

        val apkFile = File(updateDir, apkFileName)
        val tempFile = File(updateDir, "$apkFileName.part").apply { delete() }

        if (apkFile.canonicalFile.parentFile != canonicalUpdateDir ||
            tempFile.canonicalFile.parentFile != canonicalUpdateDir
        ) {
            failAndThrow("Refused update file path outside cache directory.")
        }

        _state.value = UpdateDownloadState(
            status = UpdateDownloadStatus.DOWNLOADING,
            progress = UpdateDownloadProgress(
                bytesDownloaded = 0L,
                totalBytes = release.apkSizeBytes ?: 0L,
                percent = 0
            ),
            error = null,
            downloadedFile = null
        )

        val actualSha256 = try {
            downloadFileAndHash(
                urlString = apkUrl,
                targetFile = tempFile,
                fallbackTotalBytes = release.apkSizeBytes ?: -1L
            )
        } catch (ce: CancellationException) {
            tempFile.delete()
            _state.value = UpdateDownloadState(UpdateDownloadStatus.IDLE, null, null)
            throw ce
        } catch (err: Exception) {
            tempFile.delete()
            failAndThrow(err.message ?: "Download interrupted. Please retry.", err)
        }

        _state.value = UpdateDownloadState(
            status = UpdateDownloadStatus.VERIFYING,
            progress = null,
            error = null,
            downloadedFile = null
        )

        if (actualSha256 != expectedSha256.trim().lowercase()) {
            tempFile.delete()
            failAndThrow("SHA-256 checksum mismatch for $apkFileName. Refusing to install an unverified APK.")
        }

        // Verify APK package name, anti-downgrade versionCode, and signing certificate match
        val verificationFailure = verifyDownloadedApk(context, tempFile)
        if (verificationFailure != null) {
            tempFile.delete()
            failAndThrow(verificationFailure)
        }

        if (apkFile.exists()) {
            apkFile.delete()
        }
        if (!tempFile.renameTo(apkFile)) {
            tempFile.copyTo(apkFile, overwrite = true)
            tempFile.delete()
        }

        _state.value = UpdateDownloadState(
            status = UpdateDownloadStatus.SUCCESS,
            progress = UpdateDownloadProgress(
                bytesDownloaded = apkFile.length(),
                totalBytes = apkFile.length(),
                percent = 100
            ),
            error = null,
            downloadedFile = apkFile
        )
        return apkFile
    }

    private fun resolveSafeApkFileName(release: LatestRelease): String {
        val candidate = release.apkAssetName?.trim().orEmpty()
        val isSafeName = candidate.isNotEmpty() &&
            candidate.endsWith(".apk", ignoreCase = true) &&
            !candidate.contains('/') &&
            !candidate.contains('\\') &&
            !candidate.contains("..") &&
            candidate.matches(Regex("^[a-zA-Z0-9._-]+\\.apk$"))
        return if (isSafeName) candidate else "Antigravity-Pulse-${release.tagName}.apk"
    }

    /**
     * Verifies that [candidateApkFile] is a valid Android APK matching:
     * 1. Current app's `packageName`
     * 2. Strictly newer `longVersionCode` (prevents downgrade/replay attacks)
     * 3. At least one matching SHA-256 signing certificate digest with the installed package
     *
     * Returns `null` if all checks pass, or a user-readable failure reason otherwise.
     */
    internal fun verifyDownloadedApk(context: Context, candidateApkFile: File): String? {
        if (!candidateApkFile.exists() || candidateApkFile.length() <= 0L) {
            return "Downloaded APK file is missing or empty."
        }
        val pm = context.packageManager
        val archiveInfo = getPackageArchiveInfoCompat(pm, candidateApkFile.absolutePath)
            ?: return "Downloaded file is not a valid Android APK package."

        if (archiveInfo.packageName != context.packageName) {
            return "APK package name mismatch (${archiveInfo.packageName}). Refusing to install."
        }

        val installedInfo = getInstalledPackageInfoCompat(pm, context.packageName)
            ?: return "Unable to inspect installed package signature for verification."

        val installedVersionCode = PackageInfoCompat.getLongVersionCode(installedInfo)
        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
        if (archiveVersionCode <= installedVersionCode) {
            return "Refusing update downgrade (downloaded versionCode $archiveVersionCode <= installed $installedVersionCode)."
        }

        val installedCertDigests = extractSigningCertSha256Digests(installedInfo)
        val archiveCertDigests = extractSigningCertSha256Digests(archiveInfo)
        if (installedCertDigests.isEmpty() || archiveCertDigests.isEmpty()) {
            return "Could not extract signing certificates to verify APK authenticity."
        }
        if (installedCertDigests.intersect(archiveCertDigests).isEmpty()) {
            return "APK signing certificate does not match the installed app. Refusing to install."
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun getPackageArchiveInfoCompat(pm: PackageManager, apkPath: String): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkPath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES)
            }
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfoCompat(pm: PackageManager, packageName: String): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSigningCertSha256Digests(packageInfo: PackageInfo): Set<String> {
        val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = packageInfo.signingInfo
            when {
                signingInfo == null -> emptyArray()
                signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners ?: emptyArray()
                else -> signingInfo.signingCertificateHistory ?: signingInfo.apkContentsSigners ?: emptyArray()
            }
        } else {
            packageInfo.signatures ?: emptyArray()
        }
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.mapNotNull { sig ->
            try {
                digest.reset()
                digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            } catch (_: Exception) {
                null
            }
        }.toSet()
    }

    private fun failAndThrow(message: String, cause: Throwable? = null): Nothing {
        _state.value = UpdateDownloadState(
            status = UpdateDownloadStatus.FAILED,
            progress = null,
            error = message,
            downloadedFile = null
        )
        throw IllegalStateException(message, cause)
    }

    private fun openFollowingRedirects(
        initialUrl: String,
        acceptHeader: String
    ): HttpURLConnection {
        var currentUrl = initialUrl
        var cameFromGithubRelease = false
        repeat(MAX_REDIRECTS + 1) {
            if (!UpdateChecker.isTrustedUpdateHost(
                    currentUrl,
                    allowAssetRedirectHosts = cameFromGithubRelease
                )
            ) {
                throw SecurityException("Blocked redirect to untrusted host: $currentUrl")
            }
            if (UpdateChecker.isVerifiedGithubReleaseUrl(currentUrl)) {
                cameFromGithubRelease = true
            }
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            var handOffConnection = false
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = DOWNLOAD_TIMEOUT_MS
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Accept", acceptHeader)
                connection.setRequestProperty(
                    "User-Agent",
                    "AntigravityPulse/${BuildConfig.VERSION_NAME} (Android-AutoUpdate)"
                )
                val code = connection.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank()) {
                        throw IllegalStateException("HTTP $code redirect without Location header")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    return@repeat
                }
                if (code !in 200..299) {
                    throw IllegalStateException("Download server returned HTTP $code")
                }
                handOffConnection = true
                return connection
            } finally {
                if (!handOffConnection) {
                    connection.disconnect()
                }
            }
        }
        throw IllegalStateException("Too many redirects while downloading update")
    }

    private suspend fun downloadFileAndHash(
        urlString: String,
        targetFile: File,
        fallbackTotalBytes: Long
    ): String {
        val connection = openFollowingRedirects(
            initialUrl = urlString,
            acceptHeader = "application/octet-stream, */*"
        )
        try {
            val headerLength = connection.contentLengthLong
            if (headerLength > MAX_APK_SIZE_BYTES) {
                throw IllegalStateException("APK exceeds maximum allowed size (250 MB).")
            }
            val totalBytes = if (headerLength > 0L) headerLength else fallbackTotalBytes
            val digest = MessageDigest.getInstance("SHA-256")
            var totalDownloaded = 0L
            var lastEmittedPercent = -1
            var lastEmitAtMs = 0L

            connection.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val bytesRead = input.read(buffer)
                        if (bytesRead < 0) break
                        totalDownloaded += bytesRead
                        if (totalDownloaded > MAX_APK_SIZE_BYTES) {
                            throw IllegalStateException("APK download exceeded maximum allowed size (250 MB).")
                        }
                        output.write(buffer, 0, bytesRead)
                        digest.update(buffer, 0, bytesRead)

                        val percent = if (totalBytes > 0L) {
                            ((totalDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        val nowMs = SystemClock.elapsedRealtime()
                        if (percent != lastEmittedPercent &&
                            (nowMs - lastEmitAtMs >= PROGRESS_EMIT_INTERVAL_MS || percent == 100)
                        ) {
                            lastEmittedPercent = percent
                            lastEmitAtMs = nowMs
                            _state.value = UpdateDownloadState(
                                status = UpdateDownloadStatus.DOWNLOADING,
                                progress = UpdateDownloadProgress(
                                    bytesDownloaded = totalDownloaded,
                                    totalBytes = totalBytes.coerceAtLeast(totalDownloaded),
                                    percent = percent
                                ),
                                error = null,
                                downloadedFile = null
                            )
                        }
                    }
                    output.flush()
                }
            }
            if (totalDownloaded <= 0L) {
                throw IllegalStateException("Downloaded APK was empty (0 bytes).")
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadText(urlString: String): String? {
        return try {
            val connection = openFollowingRedirects(
                initialUrl = urlString,
                acceptHeader = "text/plain, */*"
            )
            try {
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Parses a `SHA256SUMS.txt` blob (`<sha256>  <filename>`) and returns the expected hash for the
     * requested APK file name (falling back to the sole `.apk` entry if the file name matches loosely).
     */
    internal fun parseSha256Sums(sumsText: String, apkFileName: String): String? {
        var fallbackApkHash: String? = null
        var apkEntryCount = 0
        for (rawLine in sumsText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val tokens = line.split(Regex("\\s+"))
            if (tokens.size < 2) continue
            val hash = tokens[0].trim().lowercase()
            if (!hash.matches(Regex("[a-f0-9]{64}"))) continue
            val name = tokens[1].trim().trimStart('*')
            if (name.equals(apkFileName, ignoreCase = true)) return hash
            if (name.endsWith(".apk", ignoreCase = true)) {
                apkEntryCount += 1
                fallbackApkHash = hash
            }
        }
        return if (apkEntryCount == 1) fallbackApkHash else null
    }
}
