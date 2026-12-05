package com.cartoonanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CartoonAnimeDiagnosticsTest {
    @Test
    fun safeRouteKeepsOnlyHostAndRoute() {
        val route = CartoonAnimeDiagnosticSession.safeRoute(
            "https://user:password@api.example.test/session/challenge?iid=private-iid&token=secret-token",
        )

        assertEquals("api.example.test/session/challenge", route)
        assertFalse(route.contains("user"))
        assertFalse(route.contains("private-iid"))
        assertFalse(route.contains("secret-token"))
    }

    @Test
    fun safeRouteRedactsDynamicPathIdentifiers() {
        val route = CartoonAnimeDiagnosticSession.safeRoute(
            "https://api.example.test/anime/123/abcDEF12345/episode/readPaging.php?token=secret",
        )

        assertEquals("api.example.test/anime/<id>/<id>/episode/readPaging.php", route)
        assertFalse(route.contains("123"))
        assertFalse(route.contains("abcDEF12345"))
    }

    @Test
    fun bodyPreviewKeepsBanReasonButRedactsCredentialsAndPersonalData() {
        val preview = CartoonAnimeDiagnosticSession.safePreview(
            """{"code":"DEVICE_BANNED","message":"This device has been blocked","session":"secret-session","Authorization":"Bearer very-secret","phone":"+1 (555) 123-4567","email":"user@example.test","password" : "private-passphrase","source":"https://cdn.example.test/file.mp4?token=secret-query"}""",
        )

        assertTrue(preview.contains("DEVICE_BANNED"))
        assertTrue(preview.contains("device has been blocked"))
        assertFalse(preview.contains("secret-session"))
        assertFalse(preview.contains("very-secret"))
        assertFalse(preview.contains("123-4567"))
        assertFalse(preview.contains("user@example.test"))
        assertFalse(preview.contains("secret-query"))
        assertFalse(preview.contains("private-passphrase"))
    }

    @Test
    fun classifyResponseIdentifiesPotentialDeviceAndIntegrityBlocks() {
        assertEquals(
            "possible_device_or_integrity_block",
            CartoonAnimeDiagnosticSession.classifyResponse(403, "device is banned by integrity policy"),
        )
        assertEquals(
            "possible_device_or_integrity_block",
            CartoonAnimeDiagnosticSession.classifyResponse(200, "{\"error\":\"phone_blocked\"}"),
        )
    }

    @Test
    fun classifyResponseIdentifiesCloudflareChallengeSeparately() {
        assertEquals(
            "cloudflare_edge_block_or_challenge",
            CartoonAnimeDiagnosticSession.classifyResponse(
                403,
                "<title>Attention Required! | Cloudflare</title>",
            ),
        )
    }

    @Test
    fun sessionFailureCooldownSuppressesRetriesUntilItExpires() {
        val cooldown = SessionFailureCooldown(30_000L)

        assertEquals(0L, cooldown.remainingMs(1_000L))
        cooldown.recordFailure(1_000L)
        assertEquals(30_000L, cooldown.remainingMs(1_000L))
        assertEquals(1L, cooldown.remainingMs(30_999L))
        assertEquals(0L, cooldown.remainingMs(31_000L))
        cooldown.recordFailure(40_000L)
        cooldown.clear()
        assertEquals(0L, cooldown.remainingMs(40_000L))
    }

    @Test
    fun classifyResponseIdentifiesNetworkAndHttpFailures() {
        assertEquals("rate_limited", CartoonAnimeDiagnosticSession.classifyResponse(429, "slow down"))
        assertEquals("remote_server_error", CartoonAnimeDiagnosticSession.classifyResponse(503, "unavailable"))
        assertEquals("session_or_auth_rejected", CartoonAnimeDiagnosticSession.classifyResponse(401, "expired"))
    }

    @Test
    fun safePreviewLimitsLargeBodies() {
        val preview = CartoonAnimeDiagnosticSession.safePreview("status response ".repeat(300), maxChars = 400)
        assertEquals(400, preview.length)
    }
}
