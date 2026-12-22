package com.example.data.remote

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.example.notifications.ParsedWebNotification
import com.example.notifications.PulseNotificationManager
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Unified zero-trust URL, origin, SSRF, cookie-download, and WebView notification bridge
 * security policy shared across every RAM-pinned WebView manager and QR pairing entry point.
 */
object WebViewSecurityPolicy {
    private const val MAX_URL_LENGTH = 2048

    private val NUMERIC_LABEL_REGEX = Regex("^(0x[0-9a-f]+|[0-9]+)$")
    private val STRICT_DECIMAL_OCTET_REGEX = Regex("^(0|[1-9][0-9]{0,2})$")
    private val HEX_HEXTET_REGEX = Regex("^[0-9a-f]{1,4}$")

    private val HTTPS_ONLY_WORKSPACE_DOMAINS = listOf(
        "aistudio.google.com",
        "gemini.google.com",
        "accounts.google.com",
        "github.com",
        "vercel.com",
        "supabase.com",
        "t3.codes"
    )

    private val TRUSTED_COOKIE_DOWNLOAD_DOMAINS = listOf(
        "google.com",
        "gstatic.com",
        "github.com",
        "vercel.com",
        "supabase.com",
        "t3.codes"
    )

    private val SENSITIVE_QUERY_KEYS = setOf(
        "token",
        "auth",
        "code",
        "secret",
        "key",
        "apikey",
        "api_key",
        "session",
        "sig",
        "signature",
        "password",
        "pwd",
        "access_token",
        "id_token",
        "refresh_token"
    )

    // AWS EC2 IPv6 IMDS address: fd00:ec2::254
    private val AWS_IPV6_METADATA_BYTES = byteArrayOf(
        0xfd.toByte(), 0x00, 0x0e, 0xc2.toByte(),
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x02, 0x54
    )

    private val secureRandom = SecureRandom()

    /**
     * Generates a cryptographically random 128-bit hex bridge nonce scoped to a single WebView
     * instance so compromise of one WebView or origin can never spoof notifications in another.
     */
    fun createScopedBridgeNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            sb.append("%02x".format(b))
        }
        return sb.toString()
    }

    fun buildScopedConsolePrefix(nonce: String): String =
        "${PulseNotificationManager.WEB_NOTIFY_CONSOLE_PREFIX}$nonce:"

    /**
     * Validates a console-bridged notification payload against the WebView's own per-instance
     * cryptographic nonce using constant-time comparison before parsing JSON.
     */
    fun parseScopedWebNotificationPayload(
        rawMessage: String?,
        expectedNonce: String
    ): ParsedWebNotification? {
        if (rawMessage.isNullOrBlank() || expectedNonce.isBlank()) return null
        if (!rawMessage.startsWith(PulseNotificationManager.WEB_NOTIFY_CONSOLE_PREFIX)) return null
        val remainder = rawMessage.removePrefix(PulseNotificationManager.WEB_NOTIFY_CONSOLE_PREFIX)
        val colonIdx = remainder.indexOf(':')
        if (colonIdx <= 0) return null
        val suppliedNonce = remainder.substring(0, colonIdx)
        val expectedBytes = expectedNonce.toByteArray(Charsets.UTF_8)
        val suppliedBytes = suppliedNonce.toByteArray(Charsets.UTF_8)
        if (!MessageDigest.isEqual(expectedBytes, suppliedBytes)) return null
        val jsonPart = remainder.substring(colonIdx + 1).trim()
        if (jsonPart.isEmpty()) return null
        return PulseNotificationManager.parseWebNotificationConsolePayload(
            PulseNotificationManager.WEB_NOTIFY_CONSOLE_PREFIX + jsonPart
        )
    }

    /**
     * Verifies that a WebChromeClient `consoleMessage.sourceId()` belongs to the exact same origin
     * as the top-level `webViewUrl`, preventing cross-origin iframes from spoofing OS notifications.
     */
    fun isSameOriginSource(consoleSourceId: String?, webViewUrl: String?): Boolean {
        val src = consoleSourceId?.trim().orEmpty()
        val top = webViewUrl?.trim().orEmpty()
        if (src.isEmpty() || top.isEmpty()) return false
        return isSameOrigin(src, top)
    }

    /**
     * Strict zero-trust HTTP(S) URL validator. Rejects non-HTTP(S) schemes, embedded `user:pass@`
     * credentials, control characters, whitespace, backslash authority-confusion bypasses,
     * oversized URLs, obfuscated numeric IPv4 encodings, cloud metadata / link-local / unspecified
     * IPv4 & IPv6 targets, and cleartext HTTP downgrade attempts on HTTPS-only workspaces.
     */
    fun isSafeHttpUrl(url: String): Boolean {
        val clean = url.trim()
        if (clean.isEmpty() || clean.length > MAX_URL_LENGTH) return false
        if (clean.any { it.isISOControl() || it.isWhitespace() }) return false
        val authorityAndPath = clean.substringBefore('?').substringBefore('#')
        if (authorityAndPath.contains('\\')) return false
        return try {
            val uri = Uri.parse(clean)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "https" && scheme != "http") return false
            if (!uri.userInfo.isNullOrBlank() || !uri.encodedUserInfo.isNullOrBlank()) return false
            val rawHost = uri.host.orEmpty()
            val normalizedHost = normalizeHost(rawHost)
            if (normalizedHost.isBlank()) return false
            if (isBlockedMetadataOrUnspecifiedHost(rawHost)) return false
            if (scheme == "http" && isHttpsOnlyWorkspaceHost(normalizedHost)) return false
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun normalizeHost(rawHost: String): String {
        val trimmed = rawHost.lowercase().trim()
        val unbracketed = if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed.trim('[', ']')
        }
        return unbracketed.substringBefore('%').trimEnd('.')
    }

    private fun formatHostForUrl(rawHost: String): String {
        val normalized = normalizeHost(rawHost)
        return if (normalized.contains(':')) "[$normalized]" else normalized
    }

    /**
     * Parses a strict 4-part decimal IPv4 literal (no hex, no octal leading zeros, each 0..255).
     */
    internal fun parseStrictIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val seg = parts[i]
            if (!STRICT_DECIMAL_OCTET_REGEX.matches(seg)) return null
            val v = seg.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v
        }
        return out
    }

    /**
     * Canonicalizes any valid IPv6 literal (compressed `::`, full 8-hextet, or embedded IPv4 tail
     * like `::ffff:169.254.169.254` / `0:0:0:0:0:ffff:169.254.169.254` / `::169.254.169.254`)
     * into 16 big-endian bytes. Returns null if malformed.
     */
    internal fun parseIpv6To16Bytes(rawLiteral: String): ByteArray? {
        val literal = normalizeHost(rawLiteral)
        if (!literal.contains(':')) return null

        // If an IPv4 dotted suffix is present, expand it into two hex hextets first
        val expanded = if (literal.contains('.')) {
            val lastColon = literal.lastIndexOf(':')
            if (lastColon < 0) return null
            val ipv4Part = literal.substring(lastColon + 1)
            val octets = parseStrictIpv4Octets(ipv4Part) ?: return null
            val hi = (octets[0] shl 8) or octets[1]
            val lo = (octets[2] shl 8) or octets[3]
            val prefix = literal.substring(0, lastColon + 1)
            "$prefix${hi.toString(16)}:${lo.toString(16)}"
        } else {
            literal
        }

        val doubleColonIdx = expanded.indexOf("::")
        val hextets: List<Int> = if (doubleColonIdx >= 0) {
            // Only one "::" compression marker is valid in IPv6
            if (expanded.indexOf("::", doubleColonIdx + 2) >= 0) return null
            val leftRaw = expanded.substring(0, doubleColonIdx)
            val rightRaw = expanded.substring(doubleColonIdx + 2)
            val leftParts = if (leftRaw.isEmpty()) emptyList() else leftRaw.split(':')
            val rightParts = if (rightRaw.isEmpty()) emptyList() else rightRaw.split(':')
            val totalPresent = leftParts.size + rightParts.size
            if (totalPresent >= 8) return null
            val leftNums = parseHextetList(leftParts) ?: return null
            val rightNums = parseHextetList(rightParts) ?: return null
            val missingZeros = 8 - totalPresent
            buildList(8) {
                addAll(leftNums)
                repeat(missingZeros) { add(0) }
                addAll(rightNums)
            }
        } else {
            val parts = expanded.split(':')
            if (parts.size != 8) return null
            parseHextetList(parts) ?: return null
        }

        if (hextets.size != 8) return null
        val bytes = ByteArray(16)
        for (i in 0 until 8) {
            bytes[i * 2] = ((hextets[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (hextets[i] and 0xFF).toByte()
        }
        return bytes
    }

    private fun parseHextetList(parts: List<String>): List<Int>? {
        val result = ArrayList<Int>(parts.size)
        for (part in parts) {
            if (!HEX_HEXTET_REGEX.matches(part)) return null
            val value = part.toIntOrNull(16) ?: return null
            if (value !in 0..0xFFFF) return null
            result.add(value)
        }
        return result
    }

    private fun isBlockedIpv4Octets(a: Int, b: Int): Boolean {
        // 0.0.0.0/8 (unspecified / "this host") and 169.254.0.0/16 (link-local / cloud metadata)
        return a == 0 || (a == 169 && b == 254)
    }

    fun isBlockedMetadataOrUnspecifiedHost(rawHost: String): Boolean {
        val host = normalizeHost(rawHost)
        if (host.isEmpty()) return true

        // Named cloud metadata hostnames
        if (host == "metadata.google.internal" ||
            host.endsWith(".metadata.google.internal") ||
            host == "metadata.goog" ||
            host == "metadata" ||
            host == "instance-data"
        ) {
            return true
        }

        if (host.contains(':')) {
            val bytes = parseIpv6To16Bytes(host) ?: return true
            // ::/128 (unspecified)
            if (bytes.all { it.toInt() == 0 }) return true
            // fe80::/10 (IPv6 link-local: fe80:: through febf::)
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            // AWS EC2 IPv6 IMDS fd00:ec2::254
            if (bytes.contentEquals(AWS_IPV6_METADATA_BYTES)) return true

            val v4a = bytes[12].toInt() and 0xFF
            val v4b = bytes[13].toInt() and 0xFF
            val v4c = bytes[14].toInt() and 0xFF
            val v4d = bytes[15].toInt() and 0xFF

            // IPv4-mapped IPv6 ::ffff:0:0/96 (00..00 ff ff a.b.c.d)
            val isIpv4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isIpv4Mapped && isBlockedIpv4Octets(v4a, v4b)) return true

            // IPv4-compatible IPv6 ::/96 (00..00 a.b.c.d, excluding loopback ::1)
            val isIpv4Compatible = (0 until 12).all { bytes[it].toInt() == 0 } &&
                !(v4a == 0 && v4b == 0 && v4c == 0 && v4d == 1)
            if (isIpv4Compatible && isBlockedIpv4Octets(v4a, v4b)) return true

            // NAT64 well-known prefix 64:ff9b::/96 embedding blocked IPv4
            val isNat64WellKnown = (bytes[0].toInt() and 0xFF) == 0x00 &&
                (bytes[1].toInt() and 0xFF) == 0x64 &&
                (bytes[2].toInt() and 0xFF) == 0xFF &&
                (bytes[3].toInt() and 0xFF) == 0x9B &&
                (4 until 12).all { bytes[it].toInt() == 0 }
            if (isNat64WellKnown && isBlockedIpv4Octets(v4a, v4b)) return true

            return false
        }

        // Reject ALL obfuscated numeric IPv4 forms (single-integer, 2-part, 3-part, hex, octal)
        // If every dot-separated label is numeric, ONLY standard 4-part decimal 0..255 without
        // leading zeros is allowed.
        val labels = host.split('.')
        if (labels.all { seg -> NUMERIC_LABEL_REGEX.matches(seg) }) {
            val octets = parseStrictIpv4Octets(host) ?: return true
            return isBlockedIpv4Octets(octets[0], octets[1])
        }

        return false
    }

    fun isHttpsOnlyWorkspaceHost(rawHost: String): Boolean {
        val host = normalizeHost(rawHost)
        return HTTPS_ONLY_WORKSPACE_DOMAINS.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    /**
     * Recognizes loopback, RFC1918 LAN, Tailscale CGNAT (`100.64.0.0/10`), and local private DNS
     * hosts (`*.local`, `*.lan`, `*.internal` excluding cloud metadata) where cleartext `http://`
     * development/workstation servers are legitimately hosted.
     */
    fun isPrivateOrLoopbackHost(rawHost: String): Boolean {
        val host = normalizeHost(rawHost)
        if (host.isEmpty() || isBlockedMetadataOrUnspecifiedHost(host)) return false
        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (host.endsWith(".local") ||
            host.endsWith(".lan") ||
            host.endsWith(".internal") ||
            host.endsWith(".home.arpa")
        ) {
            return true
        }

        if (host.contains(':')) {
            val bytes = parseIpv6To16Bytes(host) ?: return false
            // ::1 loopback
            val isLoopback = (0 until 15).all { bytes[it].toInt() == 0 } && (bytes[15].toInt() and 0xFF) == 1
            if (isLoopback) return true
            // fc00::/7 Unique Local Address (fd00:ec2::254 already excluded above)
            val b0 = bytes[0].toInt() and 0xFF
            if ((b0 and 0xFE) == 0xFC) return true
            // IPv4-mapped private/loopback
            val isIpv4Mapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isIpv4Mapped) {
                return isPrivateOrLoopbackIpv4(
                    bytes[12].toInt() and 0xFF,
                    bytes[13].toInt() and 0xFF
                )
            }
            return false
        }

        val octets = parseStrictIpv4Octets(host) ?: return false
        return isPrivateOrLoopbackIpv4(octets[0], octets[1])
    }

    private fun isPrivateOrLoopbackIpv4(a: Int, b: Int): Boolean {
        return a == 127 || // 127.0.0.0/8 loopback
            a == 10 || // 10.0.0.0/8 RFC1918
            (a == 172 && b in 16..31) || // 172.16.0.0/12 RFC1918
            (a == 192 && b == 168) || // 192.168.0.0/16 RFC1918
            (a == 100 && b in 64..127) // 100.64.0.0/10 Tailscale CGNAT
    }

    /**
     * Exact parsed-host domain matcher (never substring `.contains()`) to prevent lookalike
     * or query-string spoofing.
     */
    fun isHostMatchingDomain(url: String, domain: String, requireHttps: Boolean = true): Boolean {
        if (!isSafeHttpUrl(url)) return false
        val normalizedDomain = domain.lowercase().trim().trimStart('.').trimEnd('.')
        if (normalizedDomain.isEmpty()) return false
        return try {
            val uri = Uri.parse(url.trim())
            val scheme = uri.scheme?.lowercase()
            if (requireHttps && scheme != "https") return false
            val host = normalizeHost(uri.host.orEmpty())
            host == normalizedDomain || host.endsWith(".$normalizedDomain")
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Strict scheme + canonical-host + effective-port origin comparison for gating privileged
     * JS bridges and prompt injection.
     */
    fun isSameOrigin(urlA: String, urlB: String): Boolean {
        if (!isSafeHttpUrl(urlA) || !isSafeHttpUrl(urlB)) return false
        return try {
            val a = Uri.parse(urlA.trim())
            val b = Uri.parse(urlB.trim())
            val schemeA = a.scheme?.lowercase() ?: return false
            val schemeB = b.scheme?.lowercase() ?: return false
            val hostA = normalizeHost(a.host.orEmpty())
            val hostB = normalizeHost(b.host.orEmpty())
            if (hostA.isEmpty() || hostB.isEmpty()) return false
            val portA = if (a.port != -1) a.port else if (schemeA == "https") 443 else 80
            val portB = if (b.port != -1) b.port else if (schemeB == "https") 443 else 80
            schemeA == schemeB && hostA == hostB && portA == portB
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Restricts WebView microphone/camera `getUserMedia` grants to HTTPS origins or local loopback
     * development servers (`localhost`, `127.0.0.0/8`, `[::1]`), properly handling IPv6 brackets.
     */
    fun isSecureMediaOrigin(originUrl: String): Boolean {
        if (!isSafeHttpUrl(originUrl)) return false
        return try {
            val uri = Uri.parse(originUrl.trim())
            val scheme = uri.scheme?.lowercase()
            if (scheme == "https") return true
            if (scheme != "http") return false
            val host = normalizeHost(uri.host.orEmpty())
            if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true
            if (host.contains(':')) {
                val bytes = parseIpv6To16Bytes(host) ?: return false
                return (0 until 15).all { bytes[it].toInt() == 0 } && (bytes[15].toInt() and 0xFF) == 1
            }
            val octets = parseStrictIpv4Octets(host)
            octets != null && octets[0] == 127
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns true only when a media (`getUserMedia`) request originates from a secure first-party
     * workspace or the user's own active remote host.
     */
    fun isFirstPartyTrustedMediaOrigin(originUrl: String, activeRemoteEndpoint: String): Boolean {
        if (!isSecureMediaOrigin(originUrl)) return false
        if (isHostMatchingDomain(originUrl, "aistudio.google.com", requireHttps = true)) return true
        if (isHostMatchingDomain(originUrl, "gemini.google.com", requireHttps = true)) return true
        if (isHostMatchingDomain(originUrl, "t3.codes", requireHttps = true)) return true
        if (T3CodePinnedWebViewManager.isTrustedActiveOrigin(originUrl)) return true
        return activeRemoteEndpoint.isNotBlank() && isSameOrigin(originUrl, activeRemoteEndpoint)
    }

    /**
     * Only attaches WebView session cookies to `DownloadManager` requests when the download is
     * strictly HTTPS AND targets an allowlisted first-party workspace domain (excluding multi-tenant
     * user-content hosts) or the user's own active remote workstation host.
     */
    fun isTrustedCookieDownloadUrl(downloadUrl: String, activeRemoteEndpoint: String): Boolean {
        if (!isSafeHttpUrl(downloadUrl)) return false
        return try {
            val uri = Uri.parse(downloadUrl.trim())
            if (uri.scheme?.lowercase() != "https") return false
            val host = normalizeHost(uri.host.orEmpty())
            if (host.isBlank()) return false
            if (TRUSTED_COOKIE_DOWNLOAD_DOMAINS.any { domain -> host == domain || host.endsWith(".$domain") }) {
                return true
            }
            if (T3CodePinnedWebViewManager.isTrustedHttpsDownloadHost(host)) {
                return true
            }
            val remoteHost = if (isSafeHttpUrl(activeRemoteEndpoint)) {
                normalizeHost(Uri.parse(activeRemoteEndpoint.trim()).host.orEmpty())
            } else {
                ""
            }
            remoteHost.isNotBlank() && host == remoteHost
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Blocks page-initiated `file://`, `content://`, userinfo-bearing, cloud metadata, and
     * HTTPS-only downgrade subresource requests across all WebViews.
     */
    fun interceptUnsafeSubresource(request: WebResourceRequest?): WebResourceResponse? {
        val uri = request?.url ?: return null
        val scheme = uri.scheme ?: return null
        val isBlocked = when {
            scheme.equals("https", ignoreCase = true) -> {
                val host = uri.host
                !uri.userInfo.isNullOrBlank() ||
                    !uri.encodedUserInfo.isNullOrBlank() ||
                    (host != null && isBlockedMetadataOrUnspecifiedHost(host))
            }
            scheme.equals("http", ignoreCase = true) -> {
                val host = uri.host.orEmpty()
                !uri.userInfo.isNullOrBlank() ||
                    !uri.encodedUserInfo.isNullOrBlank() ||
                    isBlockedMetadataOrUnspecifiedHost(host) ||
                    isHttpsOnlyWorkspaceHost(host)
            }
            else -> scheme.equals("file", ignoreCase = true) || scheme.equals("content", ignoreCase = true)
        }
        return if (isBlocked) {
            WebResourceResponse(
                "text/plain",
                "UTF-8",
                403,
                "Forbidden",
                mapOf("X-Content-Type-Options" to "nosniff"),
                ByteArrayInputStream(ByteArray(0))
            )
        } else {
            null
        }
    }

    /**
     * Strips embedded userinfo (`user:pass@`), ALL query strings (`?token=...`), and fragments (`#...`)
     * so secret pairing tokens embedded in URLs are never synced to cloud backups or bookmarks.
     */
    fun stripSensitiveUrlCredentials(url: String): String {
        val clean = url.trim()
        if (clean.isEmpty() || clean.length > MAX_URL_LENGTH) return ""
        if (clean.any { it.isISOControl() || it.isWhitespace() }) return ""
        val authorityAndPath = clean.substringBefore('?').substringBefore('#')
        if (authorityAndPath.contains('\\')) return ""
        return try {
            val uri = Uri.parse(clean)
            val scheme = uri.scheme?.lowercase() ?: return ""
            val rawHost = uri.host?.takeIf { it.isNotBlank() } ?: return ""
            val formattedHost = formatHostForUrl(rawHost)
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            val pathPart = uri.encodedPath.orEmpty()
            val sanitized = "$scheme://$formattedHost$portPart$pathPart"
            if (isSafeHttpUrl(sanitized)) sanitized else ""
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Preserves non-sensitive query parameters while stripping embedded userinfo, `#` fragments,
     * and sensitive query parameters (`token`, `auth`, `code`, `secret`, `key`, `apikey`, `api_key`,
     * `session`, `sig`, `signature`, `password`, `pwd`, `access_token`, `id_token`, `refresh_token`).
     *
     * When [redactForDisplay] is true, sensitive query parameter keys remain visible with their
     * values replaced by `[redacted]` for transparent QR confirmation previews.
     */
    fun stripSensitiveQueryParams(url: String, redactForDisplay: Boolean = false): String {
        val clean = url.trim()
        if (clean.isEmpty() || clean.length > MAX_URL_LENGTH) return ""
        if (clean.any { it.isISOControl() || it.isWhitespace() }) return ""
        val authorityAndPath = clean.substringBefore('?').substringBefore('#')
        if (authorityAndPath.contains('\\')) return ""
        return try {
            val uri = Uri.parse(clean)
            val scheme = uri.scheme?.lowercase() ?: return ""
            val rawHost = uri.host?.takeIf { it.isNotBlank() } ?: return ""
            val formattedHost = formatHostForUrl(rawHost)
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            val pathPart = uri.encodedPath.orEmpty()
            val base = "$scheme://$formattedHost$portPart$pathPart"
            if (!isSafeHttpUrl(base)) return ""

            val encodedQuery = uri.encodedQuery.orEmpty()
            if (encodedQuery.isBlank()) return base

            val keptPairs = mutableListOf<String>()
            encodedQuery.split('&').forEach { rawPair ->
                if (rawPair.isBlank()) return@forEach
                val eqIdx = rawPair.indexOf('=')
                val rawKey = if (eqIdx >= 0) rawPair.substring(0, eqIdx) else rawPair
                val decodedKey = try {
                    Uri.decode(rawKey).lowercase().trim()
                } catch (_: Exception) {
                    rawKey.lowercase().trim()
                }
                if (decodedKey in SENSITIVE_QUERY_KEYS) {
                    if (redactForDisplay) {
                        keptPairs += "$rawKey=[redacted]"
                    }
                } else {
                    keptPairs += rawPair
                }
            }
            if (keptPairs.isEmpty()) base else "$base?${keptPairs.joinToString("&")}"
        } catch (_: Exception) {
            ""
        }
    }
}
