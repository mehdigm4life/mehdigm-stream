package com.cimacloud

import org.junit.Assert.assertEquals
import org.junit.Test

class CimaCloudCryptoTest {
    @Test
    fun cloudflareIdAndResponseKeyUseTheAttestedAppAndroidId() {
        val prefix = "ABCDEFGHIJKLMNO"
        val appAndroidId = "0123456789abcdef"
        val sessionFallback = "fedcba9876543210"

        val (cloudflareId, responseKey) = CimaCloudCrypto.buildCloudflarePair(
            prefix = prefix,
            androidId = appAndroidId,
            fallbackDeviceKey = sessionFallback,
        )

        assertEquals(31, cloudflareId.length)
        assertEquals(prefix + appAndroidId, cloudflareId)
        assertEquals(appAndroidId, responseKey)
    }

    @Test
    fun cloudflarePairUsesSessionKeyWhenAttestedAndroidIdIsMissing() {
        val prefix = "ABCDEFGHIJKLMNO"
        val sessionFallback = "fedcba9876543210"

        val (cloudflareId, responseKey) = CimaCloudCrypto.buildCloudflarePair(
            prefix = prefix,
            androidId = null,
            fallbackDeviceKey = sessionFallback,
        )

        assertEquals(prefix + sessionFallback, cloudflareId)
        assertEquals(sessionFallback, responseKey)
    }

    @Test
    fun blankAttestedAndroidIdUsesSessionKey() {
        val prefix = "ABCDEFGHIJKLMNO"
        val sessionFallback = "fedcba9876543210"

        val (cloudflareId, responseKey) = CimaCloudCrypto.buildCloudflarePair(
            prefix = prefix,
            androidId = "  ",
            fallbackDeviceKey = sessionFallback,
        )

        assertEquals(prefix + sessionFallback, cloudflareId)
        assertEquals(sessionFallback, responseKey)
    }
}
