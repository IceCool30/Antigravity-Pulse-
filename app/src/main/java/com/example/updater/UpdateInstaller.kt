package com.example.updater

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.File

/**
 * Handles the Android package-install hand-off for the verified self-update APK:
 * re-verifies canonical cache containment + APK package/version/signature before exposing
 * a FileProvider URI, and safely deep-links into system unknown-sources settings on API 26+.
 */
object UpdateInstaller {

    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    fun canRequestPackageInstalls(context: Context): Boolean {
        // ACTION_MANAGE_UNKNOWN_APP_SOURCES and this API require Android O (API 26).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    /**
     * Builds the [Intent.ACTION_VIEW] install intent for the verified APK file using
     * [Intent.setDataAndType] (never calling `type = ...` after setting `data`, which clears `data`).
     * Re-verifies canonical containment in `cacheDir/update/` and APK package/signature integrity.
     */
    fun buildInstallIntent(context: Context, apkFile: File): Intent? {
        if (!apkFile.exists() || apkFile.length() <= 0L) return null
        val canonicalUpdateDir = try {
            File(context.cacheDir, "update").canonicalFile
        } catch (_: Exception) {
            return null
        }
        val canonicalApk = try {
            apkFile.canonicalFile
        } catch (_: Exception) {
            return null
        }
        if (canonicalApk.parentFile != canonicalUpdateDir) return null

        // Re-verify packageName, versionCode, and signing certificate before handing to installer
        if (UpdateDownloader.verifyDownloadedApk(context, canonicalApk) != null) {
            return null
        }

        val uri = try {
            FileProvider.getUriForFile(
                context,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                canonicalApk
            )
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: Exception) {
            return null
        }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME_TYPE)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
    }

    /** Deep-links the user into the Android "Install unknown apps" settings screen (API 26+). */
    fun launchUnknownSourcesSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.fromParts("package", context.packageName, null)
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
        } catch (_: Exception) {
        }
    }
}
