package com.animerco

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher

class AnimercoMegaServerTest {
    @Test
    fun parsesMegaEmbedAndLegacyLinksAndDerivesTheirKeys() {
        val rawKey = ByteArray(32) { index -> (index + 1).toByte() }
        val keyToken = Base64.getUrlEncoder().withoutPadding().encodeToString(rawKey)

        val modern = AnimercoMegaServer.parseMegaEmbedUrl(
            "https://mega.nz/embed/fixtureA1?autoplay=1#$keyToken",
        ) ?: throw AssertionError("Valid Mega embed fixture was not parsed")
        val filePage = AnimercoMegaServer.parseMegaEmbedUrl(
            "https://mega.nz/file/fixtureC3#$keyToken",
        ) ?: throw AssertionError("Valid Mega file-page fixture was not parsed")
        val legacy = AnimercoMegaServer.parseMegaEmbedUrl(
            "https://mega.co.nz/#!fixtureB2!$keyToken",
        ) ?: throw AssertionError("Valid legacy Mega link fixture was not parsed")

        assertEquals("fixtureA1", modern.fileId)
        assertEquals("fixtureC3", filePage.fileId)
        assertEquals("fixtureB2", legacy.fileId)
        assertArrayEquals(deriveExpectedKey(rawKey), modern.aesKey16)
        assertArrayEquals(deriveExpectedKey(rawKey), filePage.aesKey16)
        assertArrayEquals(deriveExpectedNonce(rawKey), modern.nonce8)
        assertNull(AnimercoMegaServer.parseMegaEmbedUrl("https://notmega.nz/embed/fixtureA1#$keyToken"))
        assertNull(AnimercoMegaServer.parseMegaEmbedUrl("https://mega.nz/embed/fixtureA1#short"))
    }

    @Test
    fun decryptsUnalignedMegaByteRangesWithTheMatchingCtrBlock() {
        val keySpec = AnimercoMegaServer.MegaKeySpec(
            fileId = "fixtureFile",
            aesKey16 = ByteArray(16) { index -> (index * 7 + 3).toByte() },
            nonce8 = ByteArray(8) { index -> (index * 11 + 5).toByte() },
        )
        val clearFile = ByteArray(96) { index -> (index * 13 + 9).toByte() }
        val requestedStart = 29L
        val requestedEnd = 73L
        val alignedStart = requestedStart / 16L * 16L
        val encryptedRange = AnimercoMegaServer.createCtrCipher(
            keySpec,
            alignedStart,
            Cipher.ENCRYPT_MODE,
        ).doFinal(clearFile.copyOfRange(alignedStart.toInt(), requestedEnd.toInt() + 1))

        val decryptedRange = AnimercoMegaServer.decryptRange(
            encryptedBytes = encryptedRange,
            keySpec = keySpec,
            requestedStart = requestedStart,
            requestedEnd = requestedEnd,
        ) ?: throw AssertionError("Valid encrypted Mega range was not decrypted")

        assertArrayEquals(clearFile.copyOfRange(requestedStart.toInt(), requestedEnd.toInt() + 1), decryptedRange)
    }

    @Test
    fun preflightAcceptsKnownVideoHeadersButNotHtml() {
        val mp4Header = ByteArray(32).also { bytes ->
            "ftyp".forEachIndexed { index, character -> bytes[4 + index] = character.code.toByte() }
        }
        val mkvHeader = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 0, 0, 0, 0)
        val htmlHeader = "<!doctype html><html>".toByteArray(Charsets.US_ASCII)

        assertEquals("mp4", AnimercoMegaServer.detectVideoFormat(mp4Header)?.extension)
        assertEquals("mkv", AnimercoMegaServer.detectVideoFormat(mkvHeader)?.extension)
        assertNull(AnimercoMegaServer.detectVideoFormat(htmlHeader))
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
