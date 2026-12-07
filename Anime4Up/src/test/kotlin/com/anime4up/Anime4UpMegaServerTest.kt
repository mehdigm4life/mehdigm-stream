package com.anime4up

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher

class Anime4UpMegaServerTest {
    @Test
    fun parsesMegaEmbedFileAndLegacyLinksAndDerivesTheirKeys() {
        val rawKey = ByteArray(32) { index -> (index + 1).toByte() }
        val keyToken = Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey)

        val embed = Anime4UpMegaServer.parseMegaEmbedUrl(
            "https://mega.nz/embed/fixtureA1?autoplay=1#$keyToken",
        ) ?: throw AssertionError("Valid Mega embed fixture was not parsed")
        val filePage = Anime4UpMegaServer.parseMegaEmbedUrl(
            "https://mega.nz/file/fixtureC3#$keyToken",
        ) ?: throw AssertionError("Valid Mega file-page fixture was not parsed")
        val legacy = Anime4UpMegaServer.parseMegaEmbedUrl(
            "https://mega.co.nz/#!fixtureB2!$keyToken",
        ) ?: throw AssertionError("Valid legacy Mega link fixture was not parsed")

        assertEquals("fixtureA1", embed.fileId)
        assertEquals("fixtureC3", filePage.fileId)
        assertEquals("fixtureB2", legacy.fileId)
        assertArrayEquals(deriveExpectedKey(rawKey), embed.aesKey16)
        assertArrayEquals(deriveExpectedKey(rawKey), filePage.aesKey16)
        assertArrayEquals(deriveExpectedKey(rawKey), legacy.aesKey16)
        assertArrayEquals(deriveExpectedNonce(rawKey), embed.nonce8)
        assertTrue(Anime4UpMegaServer.isMegaEmbedUrl("https://www.mega.nz/file/fixtureC3#$keyToken"))

        assertNull(Anime4UpMegaServer.parseMegaEmbedUrl("https://notmega.nz/embed/fixtureA1#$keyToken"))
        assertNull(Anime4UpMegaServer.parseMegaEmbedUrl("https://mega.nz/folder/fixtureA1#$keyToken"))
        assertNull(Anime4UpMegaServer.parseMegaEmbedUrl("https://mega.nz/embed/fixtureA1#short"))
    }

    @Test
    fun decryptsUnalignedMegaByteRangesWithTheMatchingCtrBlock() {
        val keySpec = Anime4UpMegaServer.MegaKeySpec(
            fileId = "fixtureFile",
            aesKey16 = ByteArray(16) { index -> (index * 7 + 3).toByte() },
            nonce8 = ByteArray(8) { index -> (index * 11 + 5).toByte() },
        )
        val clearFile = ByteArray(96) { index -> (index * 13 + 9).toByte() }
        val requestedStart = 29L
        val requestedEnd = 73L
        val alignedStart = requestedStart / 16L * 16L
        val encryptedRange = Anime4UpMegaServer.createCtrCipher(
            keySpec,
            alignedStart,
            Cipher.ENCRYPT_MODE,
        ).doFinal(clearFile.copyOfRange(alignedStart.toInt(), requestedEnd.toInt() + 1))

        val decryptedRange = Anime4UpMegaServer.decryptRange(
            encryptedBytes = encryptedRange,
            keySpec = keySpec,
            requestedStart = requestedStart,
            requestedEnd = requestedEnd,
        ) ?: throw AssertionError("Valid encrypted Mega range was not decrypted")

        assertArrayEquals(
            clearFile.copyOfRange(requestedStart.toInt(), requestedEnd.toInt() + 1),
            decryptedRange,
        )
    }

    @Test
    fun videoPreflightAcceptsKnownHeadersAndRejectsHtml() {
        val mp4Header = ByteArray(32).also { bytes ->
            "ftyp".forEachIndexed { index, character -> bytes[4 + index] = character.code.toByte() }
        }
        val mkvHeader = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 0, 0, 0, 0)
        val htmlHeader = "<!doctype html><html>".toByteArray(Charsets.US_ASCII)

        assertEquals("mp4", Anime4UpMegaServer.detectVideoFormat(mp4Header)?.extension)
        assertEquals("mkv", Anime4UpMegaServer.detectVideoFormat(mkvHeader)?.extension)
        assertNull(Anime4UpMegaServer.detectVideoFormat(htmlHeader))
    }

    @Test
    fun megaIsRoutedInsteadOfBeingDroppedByTheUnsupportedHostFilter() {
        assertTrue(Anime4UpExtractorSuite.isMegaHost("mega.nz"))
        assertTrue(Anime4UpExtractorSuite.isMegaHost("www.mega.co.nz"))
        assertFalse(Anime4UpExtractorSuite.isMegaHost("mega.nz.attacker.example"))
        assertFalse(Anime4UpExtractorSuite.SKIP_HOSTS.any { "mega.nz".contains(it) })
        assertFalse(Anime4UpExtractorSuite.SKIP_HOSTS.any { "mega.co.nz".contains(it) })
        assertTrue(Anime4UpExtractorSuite.SKIP_HOSTS.any { "vikingfile.com".contains(it) })
    }

    @Test
    fun megaMaxProviderHintsReachTheirDedicatedExtractors() {
        assertTrue(Anime4UpExtractorSuite.isEarnVidsProvider("mirror.example", "EarnVids"))
        assertTrue(Anime4UpExtractorSuite.isEarnVidsProvider("morencius.com", null))
        assertTrue(Anime4UpExtractorSuite.isLuluStreamProvider("mirror.example", "LuluStream"))
        assertTrue(Anime4UpExtractorSuite.isLuluStreamProvider("luluvdo.com", null))
        assertTrue(Anime4UpExtractorSuite.isLuluStreamProvider("luluvido.com", null))
        assertTrue(Anime4UpExtractorSuite.isLuluStreamProvider("lulust.com", null))
        assertTrue(Anime4UpExtractorSuite.isMixdropProvider("mirror.example", "Mixdrop"))
        assertTrue(Anime4UpExtractorSuite.isMixdropProvider("mxdrop.click", null))
        assertFalse(Anime4UpExtractorSuite.SKIP_HOSTS.any { "morencius.com".contains(it) })
        assertFalse(Anime4UpExtractorSuite.SKIP_HOSTS.any { "luluvdo.com".contains(it) })
        assertFalse(Anime4UpExtractorSuite.SKIP_HOSTS.any { "mixdrop.ag".contains(it) })
    }

    private fun deriveExpectedKey(rawKey: ByteArray): ByteArray {
        val words = ByteBuffer.wrap(rawKey).order(ByteOrder.BIG_ENDIAN)
        val keyWords = IntArray(8) { words.int }
        return ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putInt(keyWords[0] xor keyWords[4])
            .putInt(keyWords[1] xor keyWords[5])
            .putInt(keyWords[2] xor keyWords[6])
            .putInt(keyWords[3] xor keyWords[7])
            .array()
    }

    private fun deriveExpectedNonce(rawKey: ByteArray): ByteArray {
        val words = ByteBuffer.wrap(rawKey, 16, 8).order(ByteOrder.BIG_ENDIAN)
        return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
            .putInt(words.int)
            .putInt(words.int)
            .array()
    }
}
