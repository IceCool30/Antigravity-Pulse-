package com.example.updater

import com.example.data.remote.RetainedWebViewManager
import com.example.data.remote.WebViewOfflineCacheHelper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateCheckerTest {

    @Test
    fun `isNewer returns true when latest version is greater than current`() {
        assertTrue(UpdateChecker.isNewer(latest = "1.2.2", current = "1.2.1"))
    }

    @Test
    fun `isNewer returns false when latest version equals current`() {
        assertFalse(UpdateChecker.isNewer(latest = "1.2.2", current = "1.2.2"))
    }

    @Test
    fun `isNewer returns false when latest version is older than current`() {
        assertFalse(UpdateChecker.isNewer(latest = "1.2.1", current = "1.2.2"))
    }

    @Test
    fun `isNewer compares numeric segments without lexicographic ordering`() {
        assertTrue(UpdateChecker.isNewer(latest = "1.10.0", current = "1.9.9"))
        assertTrue(UpdateChecker.isNewer(latest = "2.0.0", current = "1.9.9"))
        assertFalse(UpdateChecker.isNewer(latest = "1.9.9", current = "1.10.0"))
    }

    @Test
    fun `isNewer strips leading v prefix before comparing`() {
        assertTrue(UpdateChecker.isNewer(latest = "v1.2.2", current = "1.2.1"))
        assertFalse(UpdateChecker.isNewer(latest = "v1.2.1", current = "1.2.2"))
        assertFalse(UpdateChecker.isNewer(latest = "v1.2.2", current = "v1.2.2"))
    }

    @Test
    fun `isNewer enforces SemVer pre-release ordering`() {
        assertTrue(UpdateChecker.isNewer(latest = "1.2.8", current = "1.2.8-rc1"))
        assertTrue(UpdateChecker.isNewer(latest = "v1.2.8", current = "v1.2.8-rc1"))
        assertFalse(UpdateChecker.isNewer(latest = "1.2.8-rc1", current = "1.2.8"))
        assertTrue(UpdateChecker.isNewer(latest = "1.2.8-rc2", current = "1.2.8-rc1"))
        assertFalse(UpdateChecker.isNewer(latest = "1.2.8-rc1", current = "1.2.8-rc2"))
        assertFalse(UpdateChecker.isNewer(latest = "1.2.8-rc1", current = "1.2.8-rc1"))
        assertTrue(UpdateChecker.isNewer(latest = "1.2.8-rc10", current = "1.2.8-rc2"))
        assertTrue(UpdateChecker.isNewer(latest = "1.2.8-beta.1", current = "1.2.8-alpha.2"))
    }

    @Test
    fun `isValidTagName accepts clean SemVer tags and rejects traversal or path separators`() {
        assertTrue(UpdateChecker.isValidTagName("v1.2.8"))
        assertTrue(UpdateChecker.isValidTagName("1.2.8"))
        assertTrue(UpdateChecker.isValidTagName("v1.2.8-rc1"))
        assertTrue(UpdateChecker.isValidTagName("V2.0.0_beta2"))

        assertFalse(UpdateChecker.isValidTagName("../evil"))
        assertFalse(UpdateChecker.isValidTagName("v1.2.8/../../evil"))
        assertFalse(UpdateChecker.isValidTagName("v1.2.8\\evil"))
        assertFalse(UpdateChecker.isValidTagName(""))
        assertFalse(UpdateChecker.isValidTagName("latest"))
    }

    @Test
    fun `extractTagFromReleaseRedirectUrl extracts tag cleanly across redirect formats`() {
        assertEquals(
            "v1.2.5",
            UpdateChecker.extractTagFromReleaseRedirectUrl(
                "https://github.com/IceCool30/Antigravity-Pulse-/releases/tag/v1.2.5"
            )
        )
        assertEquals(
            "v1.2.5",
            UpdateChecker.extractTagFromReleaseRedirectUrl(
                "https://github.com/IceCool30/Antigravity-Pulse-/releases/tag/v1.2.5/?ref=latest#notes"
            )
        )
        assertNull(
            UpdateChecker.extractTagFromReleaseRedirectUrl(
                "https://github.com/IceCool30/Antigravity-Pulse-/releases"
            )
        )
        assertNull(
            UpdateChecker.extractTagFromReleaseRedirectUrl(
                "https://github.com/IceCool30/Antigravity-Pulse-/releases/tag/../evil"
            )
        )
    }

    @Test
    fun `isTrustedUpdateHost pins repository paths per host and gates asset redirect hosts`() {
        // Allowed pinned repository paths
        assertTrue(UpdateChecker.isTrustedUpdateHost("https://api.github.com/repos/IceCool30/Antigravity-Pulse-/releases/latest"))
        assertTrue(UpdateChecker.isTrustedUpdateHost("https://github.com/IceCool30/Antigravity-Pulse-/releases/latest"))
        assertTrue(UpdateChecker.isTrustedUpdateHost("https://github.com/IceCool30/Antigravity-Pulse-/releases/download/v1.2.8/Antigravity-Pulse-v1.2.8.apk"))
        assertTrue(UpdateChecker.isTrustedUpdateHost("https://raw.githubusercontent.com/IceCool30/Antigravity-Pulse-/main/app/update-manifest.json"))
        assertTrue(UpdateChecker.isTrustedUpdateHost("https://cdn.jsdelivr.net/gh/IceCool30/Antigravity-Pulse-@main/app/update-manifest.json"))

        // Asset redirect hosts are blocked unless explicitly allowed after verified GitHub release redirect
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://objects.githubusercontent.com/github-production-release-asset-123"))
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://release-assets.githubusercontent.com/asset.apk"))
        assertTrue(
            UpdateChecker.isTrustedUpdateHost(
                "https://objects.githubusercontent.com/github-production-release-asset-123",
                allowAssetRedirectHosts = true
            )
        )
        assertTrue(
            UpdateChecker.isTrustedUpdateHost(
                "https://release-assets.githubusercontent.com/asset.apk",
                allowAssetRedirectHosts = true
            )
        )

        // Reject attacker GitHub repos, arbitrary jsDelivr paths, wildcard subdomains, traversal & HTTP
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://github.com/attacker/evil/releases/download/v9.9.9/evil.apk"))
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://api.github.com/repos/attacker/evil/releases/latest"))
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://raw.githubusercontent.com/attacker/evil/main/app/update-manifest.json"))
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://cdn.jsdelivr.net/gh/attacker/evil@main/app/update-manifest.json"))
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://cdn.jsdelivr.net/npm/evil-pkg/index.js"))
        assertFalse(
            UpdateChecker.isTrustedUpdateHost(
                "https://user-images.githubusercontent.com/attacker/evil.apk",
                allowAssetRedirectHosts = true
            )
        )
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://github.com/IceCool30/Antigravity-Pulse-/releases/../../attacker/evil/releases/latest"))
        assertFalse(UpdateChecker.isTrustedUpdateHost("http://github.com/IceCool30/Antigravity-Pulse-/releases/latest"))
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://evil-github.com/release.apk"))
        assertFalse(UpdateChecker.isTrustedUpdateHost("https://example.com/Antigravity-Pulse.apk"))
    }

    @Test
    fun `parseReleaseJson prefers exact APK asset, captures apkAssetName, and rejects traversal tags`() {
        val exactPayload = JSONObject().apply {
            put("tag_name", "v1.2.5")
            put("body", "Updater and scroll fixes")
            put("published_at", "2026-11-24T12:00:00Z")
            put(
                "assets",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("name", "Antigravity-Pulse-v1.2.5.apk")
                            put("browser_download_url", "https://github.com/IceCool30/Antigravity-Pulse-/releases/download/v1.2.5/Antigravity-Pulse-v1.2.5.apk")
                            put("size", 42_500_000L)
                        }
                    )
                    put(
                        JSONObject().apply {
                            put("name", "SHA256SUMS.txt")
                            put("browser_download_url", "https://github.com/IceCool30/Antigravity-Pulse-/releases/download/v1.2.5/SHA256SUMS.txt")
                            put("size", 96L)
                        }
                    )
                }
            )
        }
        val parsedExact = UpdateChecker.parseReleaseJson(exactPayload)
        assertNotNull(parsedExact)
        assertEquals("1.2.5", parsedExact?.versionName)
        assertEquals("Antigravity-Pulse-v1.2.5.apk", parsedExact?.apkAssetName)
        assertEquals(42_500_000L, parsedExact?.apkSizeBytes)
        assertTrue(parsedExact?.apkAssetUrl?.endsWith("Antigravity-Pulse-v1.2.5.apk") == true)
        assertTrue(parsedExact?.sha256SumsUrl?.endsWith("SHA256SUMS.txt") == true)

        val fallbackPayload = JSONObject().apply {
            put("tag_name", "v1.2.6")
            put(
                "assets",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("name", "app-release.apk")
                            put("browser_download_url", "https://github.com/IceCool30/Antigravity-Pulse-/releases/download/v1.2.6/app-release.apk")
                            put("size", 41_000_000L)
                        }
                    )
                }
            )
        }
        val parsedFallback = UpdateChecker.parseReleaseJson(fallbackPayload)
        assertNotNull(parsedFallback)
        assertEquals("app-release.apk", parsedFallback?.apkAssetName)
        assertTrue(parsedFallback?.apkAssetUrl?.endsWith("app-release.apk") == true)

        // Reject traversal tag_name
        val evilTagPayload = JSONObject().apply {
            put("tag_name", "../evil")
            put(
                "assets",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("name", "evil.apk")
                            put("browser_download_url", "https://github.com/IceCool30/Antigravity-Pulse-/releases/download/v1.2.6/evil.apk")
                        }
                    )
                }
            )
        }
        assertNull(UpdateChecker.parseReleaseJson(evilTagPayload))
    }

    @Test
    fun `parseManifestJson parses manifest fields accurately and rejects untrusted URLs or evil tags`() {
        val manifest = JSONObject().apply {
            put("tagName", "v1.2.5")
            put("apkUrl", "https://github.com/IceCool30/Antigravity-Pulse-/releases/download/v1.2.5/Antigravity-Pulse-v1.2.5.apk")
            put("apkSizeBytes", 42_123_456L)
            put("sha256", "a".repeat(64))
            put("releaseNotes", "Smooth scrolling across all workspaces")
            put("publishedAt", "2026-11-24T12:00:00Z")
        }
        val parsed = UpdateChecker.parseManifestJson(manifest)
        assertNotNull(parsed)
        assertEquals("1.2.5", parsed?.versionName)
        assertEquals("Antigravity-Pulse-v1.2.5.apk", parsed?.apkAssetName)
        assertEquals(42_123_456L, parsed?.apkSizeBytes)
        assertEquals("a".repeat(64), parsed?.sha256)

        val evilTagManifest = JSONObject(manifest.toString()).apply {
            put("tagName", "../../evil")
        }
        assertNull(UpdateChecker.parseManifestJson(evilTagManifest))

        val evilRepoManifest = JSONObject(manifest.toString()).apply {
            put("apkUrl", "https://github.com/attacker/evil/releases/download/v1.2.5/evil.apk")
        }
        assertNull(UpdateChecker.parseManifestJson(evilRepoManifest))
    }

    @Test
    fun `parseSha256Sums handles standard, binary marker, and single-apk fallback entries`() {
        val hashA = "0123456789abcdef".repeat(4)
        val sumsText = "$hashA  *Antigravity-Pulse-v1.2.5.apk\n"
        assertEquals(hashA, UpdateDownloader.parseSha256Sums(sumsText, "Antigravity-Pulse-v1.2.5.apk"))
        assertEquals(hashA, UpdateDownloader.parseSha256Sums(sumsText, "Antigravity-Pulse-1.2.5.apk"))
        assertNull(UpdateDownloader.parseSha256Sums("not-a-valid-hash  Antigravity-Pulse-v1.2.5.apk", "Antigravity-Pulse-v1.2.5.apk"))
    }

    @Test
    fun `lag booster CSS avoids universal wildcard selector that stalls Blink scroll`() {
        assertFalse(RetainedWebViewManager.LAG_BOOSTER_CSS.contains("*"))
        assertTrue(RetainedWebViewManager.LAG_BOOSTER_CSS.contains("backdrop-filter: none !important"))
        assertTrue(RetainedWebViewManager.LAG_BOOSTER_CSS.contains("background-attachment: scroll !important"))
        assertTrue(RetainedWebViewManager.LAG_BOOSTER_CSS.contains("scroll-behavior: auto !important"))
    }

    @Test
    fun `buildLagBoosterScript safely quotes hyphenated style ids and is cleanly reversible`() {
        val enableScript = WebViewOfflineCacheHelper.buildLagBoosterScript(
            enabled = true,
            styleElementId = "antigravity-pulse-t3-dom-booster",
            cssText = RetainedWebViewManager.LAG_BOOSTER_CSS
        )
        assertTrue(enableScript.contains("var id = \"antigravity-pulse-t3-dom-booster\""))
        assertTrue(enableScript.contains("createElement('style')"))
        assertFalse(enableScript.contains("pushState"))
        assertFalse(enableScript.contains("getComputedStyle"))
        assertFalse(enableScript.contains("__agLagBoosterActive_"))

        val disableScript = WebViewOfflineCacheHelper.buildLagBoosterScript(
            enabled = false,
            styleElementId = "antigravity-pulse-t3-dom-booster",
            cssText = RetainedWebViewManager.LAG_BOOSTER_CSS
        )
        assertTrue(disableScript.contains("document.getElementById(\"antigravity-pulse-t3-dom-booster\")"))
        assertTrue(disableScript.contains("removeChild(el)"))
    }
}
