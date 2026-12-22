package com.example.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ParsedWebNotification(
    val title: String,
    val body: String,
    val tag: String
)

typealias WebNotificationPayload = ParsedWebNotification

/**
 * Centralized native Android notification manager for Antigravity Pulse.
 *
 * Bridges web notifications emitted by the connected Antigravity Remote PWA
 * (`window.Notification`, `ServiceWorkerRegistration.showNotification`, and custom
 * `antigravity:notify` events) as well as app-level events (host connections, Cloud Sync,
 * app updates, security warnings) into Android's native notification channels.
 */
object PulseNotificationManager {
    const val WEB_NOTIFY_CONSOLE_PREFIX = "__AG_PULSE_NOTIFY__:"

    const val CHANNEL_AGENT_EVENTS = "antigravity_agent_events"
    const val CHANNEL_CONNECTION_STATUS = "antigravity_connection_status"
    const val CHANNEL_APP_ACTIVITY = "antigravity_app_activity"
    const val CHANNEL_WORKSPACE_KEEP_ALIVE = "antigravity_workspace_keep_alive"
    const val KEEP_ALIVE_NOTIFICATION_ID = 1050

    private const val NOTIFICATION_ID_CONNECTION = 1001
    private const val NOTIFICATION_ID_CLOUD_SYNC = 1002
    private const val NOTIFICATION_ID_APP_UPDATE = 1003
    private const val NOTIFICATION_ID_TEST = 1099

    private const val MAX_TITLE_CHARS = 120
    private const val MAX_BODY_CHARS = 360
    private const val MAX_TAG_CHARS = 64
    private const val DEDUP_WINDOW_MS = 1_500L
    private const val MAX_DEDUP_ENTRIES = 64

    private val secureRandom = SecureRandom()
    private val channelsCreated = AtomicBoolean(false)
    private val notificationIdCounter = AtomicInteger(2000)
    private val dedupLock = Any()

    // Bounded LRU map keyed by notification signature -> monotonic elapsedRealtime timestamp
    private val recentBurstMap = object : LinkedHashMap<String, Long>(MAX_DEDUP_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > MAX_DEDUP_ENTRIES
        }
    }

    /**
     * Per-process cryptographically random 128-bit bridge nonce kept inside closed JS IIFEs so
     * arbitrary page scripts or third-party trackers cannot forge console-bridged OS notifications.
     */
    private val sessionBridgeNonce: String = createScopedBridgeNonce()

    /**
     * Generates a fresh cryptographically random 128-bit hex nonce for per-WebView bridge scoping.
     */
    fun createScopedBridgeNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun buildAuthenticatedConsolePrefix(): String = "$WEB_NOTIFY_CONSOLE_PREFIX$sessionBridgeNonce:"

    fun buildAuthenticatedConsolePrefix(nonce: String): String = "$WEB_NOTIFY_CONSOLE_PREFIX$nonce:"

    @Volatile
    var isAppInForeground: Boolean = true

    fun shouldSuppressForForeground(onlyWhenBackground: Boolean): Boolean {
        return onlyWhenBackground && isAppInForeground
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun ensureChannelsCreated(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (!channelsCreated.compareAndSet(false, true)) return

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (manager == null) {
            channelsCreated.set(false)
            return
        }

        val agentChannel = NotificationChannel(
            CHANNEL_AGENT_EVENTS,
            "Agent & Remote Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Native alerts when your Antigravity agent finishes a task, replies, or requests approval."
            enableVibration(true)
            setShowBadge(true)
        }

        val connectionChannel = NotificationChannel(
            CHANNEL_CONNECTION_STATUS,
            "Connection & Security Status",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Remote host switches, reconnect status, and TLS security warnings."
            setShowBadge(false)
        }

        val activityChannel = NotificationChannel(
            CHANNEL_APP_ACTIVITY,
            "Cloud Sync & App Activity",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Cloud Sync backups, restores, app update alerts, and saved prompt confirmations."
            setShowBadge(false)
        }

        val keepAliveChannel = NotificationChannel(
            CHANNEL_WORKSPACE_KEEP_ALIVE,
            "Workspace RAM Keep-Alive",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Silent ongoing indicator that keeps your open developer workspaces pinned in memory without reloading."
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }

        try {
            manager.createNotificationChannels(
                listOf(agentChannel, connectionChannel, activityChannel, keepAliveChannel)
            )
        } catch (_: Exception) {
            channelsCreated.set(false)
        }
    }

    /**
     * Strictly verifies our per-process cryptographic bridge nonce (constant-time) before
     * accepting any WebView console-bridged notification payload.
     */
    fun parseAuthenticatedWebNotificationPayload(rawMessage: String?): ParsedWebNotification? {
        return parseAuthenticatedWebNotificationPayload(rawMessage, sessionBridgeNonce)
    }

    /**
     * Strictly verifies a caller-supplied per-WebView cryptographic [expectedNonce] (constant-time)
     * before accepting any WebView console-bridged notification payload.
     */
    fun parseAuthenticatedWebNotificationPayload(
        rawMessage: String?,
        expectedNonce: String
    ): WebNotificationPayload? {
        if (expectedNonce.isBlank() ||
            rawMessage.isNullOrBlank() ||
            !rawMessage.startsWith(WEB_NOTIFY_CONSOLE_PREFIX)
        ) {
            return null
        }
        val remainder = rawMessage.removePrefix(WEB_NOTIFY_CONSOLE_PREFIX)
        val colonIdx = remainder.indexOf(':')
        if (colonIdx <= 0) return null
        val suppliedNonce = remainder.substring(0, colonIdx)
        val expectedBytes = expectedNonce.toByteArray(Charsets.UTF_8)
        val suppliedBytes = suppliedNonce.toByteArray(Charsets.UTF_8)
        if (!MessageDigest.isEqual(expectedBytes, suppliedBytes)) {
            return null
        }
        val jsonPart = remainder.substring(colonIdx + 1).trim()
        return parseNotificationJson(jsonPart)
    }

    /**
     * Unauthenticated parser kept internal for protocol/sanitization unit testing only.
     * Production WebView bridges MUST use [parseAuthenticatedWebNotificationPayload].
     */
    internal fun parseWebNotificationConsolePayload(rawMessage: String?): ParsedWebNotification? {
        if (rawMessage.isNullOrBlank() || !rawMessage.startsWith(WEB_NOTIFY_CONSOLE_PREFIX)) {
            return null
        }
        val jsonPart = rawMessage.removePrefix(WEB_NOTIFY_CONSOLE_PREFIX).trim()
        return parseNotificationJson(jsonPart)
    }

    private fun parseNotificationJson(jsonPart: String): ParsedWebNotification? {
        if (jsonPart.isEmpty()) return null
        return try {
            val obj = JSONObject(jsonPart)
            val cleanTitle = sanitizeText(obj.optString("title"), MAX_TITLE_CHARS)
                .ifBlank { "Antigravity Agent" }
            val cleanBody = sanitizeText(obj.optString("body"), MAX_BODY_CHARS)
            val cleanTag = sanitizeText(obj.optString("tag"), MAX_TAG_CHARS)
            ParsedWebNotification(
                title = cleanTitle,
                body = cleanBody,
                tag = cleanTag
            )
        } catch (_: Exception) {
            null
        }
    }

    fun showAgentNotification(
        context: Context,
        title: String,
        body: String,
        tag: String = "",
        onlyWhenBackground: Boolean = false
    ): Boolean {
        if (shouldSuppressForForeground(onlyWhenBackground)) {
            return false
        }

        val cleanTitle = sanitizeText(title, MAX_TITLE_CHARS).ifBlank { "Antigravity Agent" }
        val cleanBody = sanitizeText(body, MAX_BODY_CHARS).ifBlank { "Your remote agent task has an update." }
        val cleanTag = sanitizeText(tag, MAX_TAG_CHARS)

        if (isDuplicateBurst("$cleanTitle|$cleanBody|$cleanTag")) {
            return false
        }

        return postNotification(
            context = context,
            channelId = CHANNEL_AGENT_EVENTS,
            title = cleanTitle,
            body = cleanBody,
            priority = NotificationCompat.PRIORITY_HIGH,
            category = NotificationCompat.CATEGORY_MESSAGE,
            tag = cleanTag.ifBlank { null },
            stableId = if (cleanTag.isNotBlank()) cleanTag.hashCode() else notificationIdCounter.incrementAndGet()
        )
    }

    fun showConnectionNotification(
        context: Context,
        title: String,
        body: String
    ): Boolean {
        val cleanTitle = sanitizeText(title, MAX_TITLE_CHARS).ifBlank { "Antigravity Remote" }
        val cleanBody = sanitizeText(body, MAX_BODY_CHARS)
        if (cleanBody.isBlank() || isDuplicateBurst("conn|$cleanTitle|$cleanBody")) {
            return false
        }

        return postNotification(
            context = context,
            channelId = CHANNEL_CONNECTION_STATUS,
            title = cleanTitle,
            body = cleanBody,
            priority = NotificationCompat.PRIORITY_DEFAULT,
            category = NotificationCompat.CATEGORY_STATUS,
            tag = "connection_status",
            stableId = NOTIFICATION_ID_CONNECTION
        )
    }

    fun showAppActivityNotification(
        context: Context,
        title: String,
        body: String
    ): Boolean {
        val cleanTitle = sanitizeText(title, MAX_TITLE_CHARS).ifBlank { "Antigravity Pulse" }
        val cleanBody = sanitizeText(body, MAX_BODY_CHARS)
        if (cleanBody.isBlank() || isDuplicateBurst("cloud_sync|$cleanTitle|$cleanBody")) {
            return false
        }

        return postNotification(
            context = context,
            channelId = CHANNEL_APP_ACTIVITY,
            title = cleanTitle,
            body = cleanBody,
            priority = NotificationCompat.PRIORITY_LOW,
            category = NotificationCompat.CATEGORY_STATUS,
            tag = "cloud_sync",
            stableId = NOTIFICATION_ID_CLOUD_SYNC
        )
    }

    /**
     * Posts an App Update notification with its own dedicated tag & ID so it never overwrites
     * or collides with Cloud Sync activity notifications.
     */
    fun showUpdateNotification(
        context: Context,
        title: String,
        body: String
    ): Boolean {
        val cleanTitle = sanitizeText(title, MAX_TITLE_CHARS).ifBlank { "Update Available" }
        val cleanBody = sanitizeText(body, MAX_BODY_CHARS)
        if (cleanBody.isBlank() || isDuplicateBurst("app_update|$cleanTitle|$cleanBody")) {
            return false
        }

        return postNotification(
            context = context,
            channelId = CHANNEL_APP_ACTIVITY,
            title = cleanTitle,
            body = cleanBody,
            priority = NotificationCompat.PRIORITY_DEFAULT,
            category = NotificationCompat.CATEGORY_RECOMMENDATION,
            tag = "app_update",
            stableId = NOTIFICATION_ID_APP_UPDATE
        )
    }

    fun showTestNotification(context: Context): Boolean {
        return postNotification(
            context = context,
            channelId = CHANNEL_AGENT_EVENTS,
            title = "Antigravity Agent Ready",
            body = "Native remote notifications are active. Tap to jump straight back to your session.",
            priority = NotificationCompat.PRIORITY_HIGH,
            category = NotificationCompat.CATEGORY_MESSAGE,
            tag = "pulse_test_notification",
            stableId = NOTIFICATION_ID_TEST
        )
    }

    /**
     * Builds the silent ongoing notification for [com.example.service.WorkspaceKeepAliveService]
     * so Android keeps the process and all open Chromium WebView renderers pinned in RAM for 1+ hour.
     */
    fun buildKeepAliveNotification(
        context: Context,
        pinnedCount: Int,
        workspaceSummary: String,
        stopPendingIntent: PendingIntent
    ): android.app.Notification {
        val appContext = context.applicationContext
        ensureChannelsCreated(appContext)

        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            appContext,
            KEEP_ALIVE_NOTIFICATION_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val safeCount = pinnedCount.coerceAtLeast(1)
        val title = if (safeCount == 1) {
            "1 Workspace Pinned in RAM"
        } else {
            "$safeCount Workspaces Pinned in RAM"
        }
        val body = if (workspaceSummary.isNotBlank()) {
            "$workspaceSummary • Active without reloading"
        } else {
            "Keeping open developer tabs live in memory"
        }

        val publicVersion = NotificationCompat.Builder(appContext, CHANNEL_WORKSPACE_KEEP_ALIVE)
            .setSmallIcon(R.drawable.ic_pulse_notification)
            .setContentTitle("Antigravity Pulse")
            .setContentText("Workspaces pinned in memory")
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        return NotificationCompat.Builder(appContext, CHANNEL_WORKSPACE_KEEP_ALIVE)
            .setSmallIcon(R.drawable.ic_pulse_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentIntent)
            .addAction(0, "Pause Keep-Alive", stopPendingIntent)
            .build()
    }

    private fun postNotification(
        context: Context,
        channelId: String,
        title: String,
        body: String,
        priority: Int,
        category: String,
        tag: String?,
        stableId: Int
    ): Boolean {
        val appContext = context.applicationContext
        if (!hasNotificationPermission(appContext)) return false

        ensureChannelsCreated(appContext)

        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            stableId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Redacted lock-screen version prevents leaking agent outputs, hostnames, or sync activity
        val publicRedactedNotification = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(R.drawable.ic_pulse_notification)
            .setContentTitle("Antigravity Pulse")
            .setContentText("Unlock device to view notification")
            .setCategory(category)
            .build()

        val notification = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(R.drawable.ic_pulse_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(priority)
            .setCategory(category)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicRedactedNotification)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        return try {
            val manager = NotificationManagerCompat.from(appContext)
            if (tag != null) {
                manager.notify(tag, stableId, notification)
            } else {
                manager.notify(stableId, notification)
            }
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    internal fun isDuplicateBurst(
        signature: String,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): Boolean {
        synchronized(dedupLock) {
            val previousAt = recentBurstMap[signature]
            if (previousAt != null && (nowElapsedMs - previousAt) < DEDUP_WINDOW_MS) {
                return true
            }
            recentBurstMap[signature] = nowElapsedMs
            return false
        }
    }

    internal fun resetDedupForTests() {
        synchronized(dedupLock) {
            recentBurstMap.clear()
        }
        channelsCreated.set(false)
    }

    private fun sanitizeText(raw: String?, maxLen: Int): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
            .trim()
            .take(maxLen)
    }
}
