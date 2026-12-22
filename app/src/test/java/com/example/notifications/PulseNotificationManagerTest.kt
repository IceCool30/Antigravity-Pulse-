package com.example.notifications

import com.example.buildBridgeNavigationUrl
import com.example.security.TokenCryptoHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PulseNotificationManagerTest {

    @Before
    fun setUp() {
        PulseNotificationManager.resetDedupForTests()
    }

    @Test
    fun `createScopedBridgeNonce generates unique 32-char hex nonces`() {
        val n1 = PulseNotificationManager.createScopedBridgeNonce()
        val n2 = PulseNotificationManager.createScopedBridgeNonce()
        assertEquals(32, n1.length)
        assertEquals(32, n2.length)
        assertTrue(n1.matches(Regex("^[0-9a-f]{32}$")))
        assertTrue(n2.matches(Regex("^[0-9a-f]{32}$")))
        assertNotEquals(n1, n2)
    }

    @Test
    fun `parseAuthenticatedWebNotificationPayload enforces per-WebView scoped nonce`() {
        val nonceA = PulseNotificationManager.createScopedBridgeNonce()
        val nonceB = PulseNotificationManager.createScopedBridgeNonce()

        val validMsgA = PulseNotificationManager.buildAuthenticatedConsolePrefix(nonceA) +
            """{"title":"Build Ready\nNow","body":"All checks passed.\tDone.","tag":"build_1"}"""

        val parsed = PulseNotificationManager.parseAuthenticatedWebNotificationPayload(validMsgA, nonceA)
        assertNotNull(parsed)
        assertEquals("Build Ready Now", parsed!!.title)
        assertEquals("All checks passed. Done.", parsed.body)
        assertEquals("build_1", parsed.tag)

        // Wrong scoped nonce, blank nonce, or unauthenticated payload must all be rejected
        assertNull(PulseNotificationManager.parseAuthenticatedWebNotificationPayload(validMsgA, nonceB))
        assertNull(PulseNotificationManager.parseAuthenticatedWebNotificationPayload(validMsgA, ""))
        assertNull(
            PulseNotificationManager.parseAuthenticatedWebNotificationPayload(
                PulseNotificationManager.WEB_NOTIFY_CONSOLE_PREFIX + """{"title":"Spoof","body":"Evil"}""",
                nonceA
            )
        )
        assertNull(
            PulseNotificationManager.parseAuthenticatedWebNotificationPayload(
                PulseNotificationManager.buildAuthenticatedConsolePrefix() + """{"title":"ProcessNonce","body":"Test"}""",
                nonceA
            )
        )
    }

    @Test
    fun `parseAuthenticatedWebNotificationPayload accepts process-level nonce overload`() {
        val raw = PulseNotificationManager.buildAuthenticatedConsolePrefix() +
            """{"title":"Agent Reply","body":"Ready to review","tag":"reply_1"}"""
        val parsed = PulseNotificationManager.parseAuthenticatedWebNotificationPayload(raw)
        assertNotNull(parsed)
        assertEquals("Agent Reply", parsed!!.title)
        assertEquals("Ready to review", parsed.body)
        assertEquals("reply_1", parsed.tag)
    }

    @Test
    fun `isDuplicateBurst uses monotonic clock and bounded LRU map for interleaved duplicates`() {
        // First dispatch of A and B succeed
        assertFalse(PulseNotificationManager.isDuplicateBurst("sig_A", nowElapsedMs = 10_000L))
        assertFalse(PulseNotificationManager.isDuplicateBurst("sig_B", nowElapsedMs = 10_200L))

        // Interleaved repeat of A within 1500ms is STILL deduplicated (LRU tracks multiple keys)
        assertTrue(PulseNotificationManager.isDuplicateBurst("sig_A", nowElapsedMs = 10_500L))
        assertTrue(PulseNotificationManager.isDuplicateBurst("sig_B", nowElapsedMs = 11_000L))

        // After 1500ms window elapses, same signature is allowed again
        assertFalse(PulseNotificationManager.isDuplicateBurst("sig_A", nowElapsedMs = 11_600L))

        // Bounded LRU evicts oldest signatures beyond 64 entries without unbounded growth
        for (i in 0 until 70) {
            assertFalse(PulseNotificationManager.isDuplicateBurst("lru_$i", nowElapsedMs = 20_000L + i))
        }
        // lru_0 was evicted (>64 newer entries), so repeating it at 20_500L is no longer in cache
        assertFalse(PulseNotificationManager.isDuplicateBurst("lru_0", nowElapsedMs = 20_500L))
        // Most recent entry lru_69 is still in cache within 1500ms
        assertTrue(PulseNotificationManager.isDuplicateBurst("lru_69", nowElapsedMs = 20_500L))
    }

    @Test
    fun `buildBridgeNavigationUrl appends encoded token fragment without leaking into base URL`() {
        assertEquals(
            "https://192.168.1.50:8443/app#token=tok_abc%2B123",
            buildBridgeNavigationUrl("https://192.168.1.50:8443/app", "tok_abc+123")
        )
        assertEquals(
            "https://192.168.1.50:8443/app#token=fresh_tok",
            buildBridgeNavigationUrl("https://192.168.1.50:8443/app#old_frag", "fresh_tok")
        )
        assertEquals(
            "https://192.168.1.50:8443/app",
            buildBridgeNavigationUrl("https://192.168.1.50:8443/app", "")
        )
    }

    @Test
    fun `TokenCryptoHelper handles blank and legacy plaintext tokens transparently`() {
        assertEquals("", TokenCryptoHelper.encrypt(""))
        assertEquals("", TokenCryptoHelper.decrypt(""))
        assertEquals("legacy_plaintext_tok", TokenCryptoHelper.decrypt("legacy_plaintext_tok"))
        assertFalse(TokenCryptoHelper.isEncrypted("legacy_plaintext_tok"))
        assertTrue(TokenCryptoHelper.isEncrypted("enc:v1:abc"))
    }
}
