package com.animerift

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RiftApiProtocolTest {
    @Test
    fun usesTheGatewayAndFlutterVersionCapturedFromTheUpdatedApp() {
        assertEquals("v5", RiftApiProtocol.API_VERSION)
        assertEquals("3.16.1", RiftApiProtocol.APP_VERSION)
        assertEquals("Dart/3.13 (dart:io)", RiftApiProtocol.CLIENT_USER_AGENT)
        assertEquals("Bearer null", RiftApiProtocol.ANONYMOUS_AUTHORIZATION)
        assertEquals("https://gateway.kindlewick.xyz/api/v5", RiftApiProtocol.gateways.single())
    }

    @Test
    fun oldInstallationsMustRegisterAgainWhenTheGatewayApiChanges() {
        assertFalse(RiftApiProtocol.isRegisteredForCurrentApi(true, "v4"))
        assertFalse(RiftApiProtocol.isRegisteredForCurrentApi(false, "v5"))
        assertTrue(RiftApiProtocol.isRegisteredForCurrentApi(true, "v5"))
    }

    @Test
    fun mapsCapturedApiRoutesToTheirRequiredScopes() {
        val expectedScopes = mapOf(
            "/auth/register/device?restore_session=1" to "USER.AUTH.DEVICE.REGISTER",
            "/library/home_content?with_genres=true" to "ANIME.LIBRARY.HOME_CONTENT",
            "/library/search?page=0" to "ANIME.LIBRARY.SEARCH",
            "/library/details/anime-id?with_reviewed=1" to "ANIME.LIBRARY.DETAILS",
            "/library/episodes/anime-id?sort_by_latest=1" to "ANIME.LIBRARY.EPISODES.ALL",
            "/library/episode/sources" to "ANIME.LIBRARY.EPISODES.SOURCES.ALL",
            "/library/episode/source/can_play" to "ANIME.LIBRARY.EPISODES.SOURCES.CHECK_AVAILABILITY",
            "/library/episode/source/direct_link" to "ANIME.LIBRARY.EPISODES.SOURCES.DIRECT_LINK",
        )

        expectedScopes.forEach { (path, scope) ->
            assertEquals(scope, RiftApiProtocol.scopeFor(path))
        }
        assertEquals(
            "ANIME.LIBRARY.DETAILS",
            RiftApiProtocol.scopeFor("/api/v5/library/details/anime-id?with_reviewed=1"),
        )
    }

    @Test
    fun leavesUnknownRoutesWithoutAnInventedScope() {
        assertNull(RiftApiProtocol.scopeFor("/library/not-in-the-capture"))
    }

    @Test
    fun registrationPayloadContainsTheNewV5DeviceFields() {
        val body = RiftApiProtocol.registrationBody(
            firebaseInstallationId = "generated-installation-id",
            deviceId = "generated-device-id",
            deviceInfoJson = "{}",
        )

        assertEquals(
            setOf(
                "deviceId",
                "current_app_version",
                "device_os",
                "device_environment",
                "device_info",
                "install_source",
                "deviceOsId",
                "firebaseInstallationId",
                "apn_token",
                "install_mode",
            ),
            body.keys,
        )
        assertEquals("3.16.1", body["current_app_version"])
        assertEquals("IS_INSTALLED_FROM_OTHER_SOURCE", body["install_source"])
        assertEquals("UQ1A.240205.004", body["deviceOsId"])
        assertEquals("generated-installation-id", body["firebaseInstallationId"])
        assertEquals("generated-device-id", body["deviceId"])
        assertEquals(2, body["install_mode"])
        assertNull(body["apn_token"])
    }
}
