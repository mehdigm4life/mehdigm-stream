package com.animeblkom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AnimeBlkomMediaHeadersTest {
    private val mobileAndroidUserAgent =
        "Mozilla/5.0 (Linux; Android 15; Pixel Mobile) AppleWebKit/537.36 Chrome/158.0.0.0 Mobile Safari/537.36"

    @Test
    fun matchesObservedSuccessfulBkVideoMp4RequestProfile() {
        val headers = AnimeBlkomMediaHeaders.forDirectMedia(
            url = "https://videos.bkvideo.site/videos/160/synthetic/720p.mp4?expires=123&token=fixture",
            userAgent = mobileAndroidUserAgent,
            referer = "https://bkvideo.site/",
        )

        assertEquals(mobileAndroidUserAgent, headers["User-Agent"])
        assertEquals("https://bkvideo.site/", headers["Referer"])
        assertEquals("*/*", headers["Accept"])
        assertEquals("identity", headers["Accept-Encoding"])
        assertEquals("en-US,en;q=0.8", headers["Accept-Language"])
        assertEquals("video", headers["Sec-Fetch-Dest"])
        assertEquals("no-cors", headers["Sec-Fetch-Mode"])
        assertEquals("same-site", headers["Sec-Fetch-Site"])
        assertEquals("none", headers["Sec-Fetch-Storage-Access"])
        assertEquals("1", headers["Sec-GPC"])
        assertEquals("?1", headers["Sec-CH-UA-Mobile"])
        assertEquals("\"Android\"", headers["Sec-CH-UA-Platform"])
        assertEquals(
            "\"Chromium\";v=\"158\", \"Not.A/Brand\";v=\"24\", \"Brave\";v=\"158\"",
            headers["Sec-CH-UA"],
        )

        // The media player must supply a position-specific Range; cache validators are per-file.
        assertFalse(headers.containsKey("Range"))
        assertFalse(headers.containsKey("If-Match"))
        assertFalse(headers.containsKey("If-Unmodified-Since"))
        assertFalse(headers.containsKey("Cookie"))
        assertFalse(headers.containsKey("Origin"))
    }

    @Test
    fun addsBkVideoProfileOnlyToTheCapturedMediaHostAndFormat() {
        val baseHeaders = mapOf(
            "User-Agent" to mobileAndroidUserAgent,
            "Referer" to "https://example.com/",
        )

        assertEquals(
            baseHeaders,
            AnimeBlkomMediaHeaders.forDirectMedia(
                url = "https://videos.bkvideo.site.evil.example/video/720p.mp4",
                userAgent = mobileAndroidUserAgent,
                referer = "https://example.com/",
            ),
        )
        assertEquals(
            baseHeaders,
            AnimeBlkomMediaHeaders.forDirectMedia(
                url = "https://cdn.example/video/720p.mp4",
                userAgent = mobileAndroidUserAgent,
                referer = "https://example.com/",
            ),
        )
        assertEquals(
            baseHeaders,
            AnimeBlkomMediaHeaders.forDirectMedia(
                url = "https://videos.bkvideo.site/player/manifest.m3u8",
                userAgent = mobileAndroidUserAgent,
                referer = "https://example.com/",
            ),
        )
    }

    @Test
    fun followsRuntimeChromiumVersionAndAndroidDeviceFormFactor() {
        val tvUserAgent = "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/160.0.0.0 Safari/537.36"
        val headers = AnimeBlkomMediaHeaders.forDirectMedia(
            url = "https://videos.bkvideo.site/media/480p.mp4",
            userAgent = tvUserAgent,
            referer = "https://bkvideo.site/",
        )

        assertEquals("?0", headers["Sec-CH-UA-Mobile"])
        assertEquals("\"Android\"", headers["Sec-CH-UA-Platform"])
        assertEquals(
            "\"Chromium\";v=\"160\", \"Not.A/Brand\";v=\"24\", \"Brave\";v=\"160\"",
            headers["Sec-CH-UA"],
        )
    }
}
