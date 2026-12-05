package com.cimanow

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CimaNowForafileTest {

    @Test
    fun buildsResolverRequestFromPlayerDataParameter() {
        val pageUrl = "https://player.forafile.com/?data=eyJpZCI6ImFiYw%3D%3D"
        val fromPage = CimaNowExtractors.forafileRequestInfo(pageUrl)
        assertNotNull(fromPage)
        assertEquals(
            "https://player.forafile.com/api/resolve?data=eyJpZCI6ImFiYw%3D%3D",
            fromPage!!.resolverUrl,
        )
        assertEquals(pageUrl, fromPage.playerPageUrl)

        val resolverUrl = "https://player.forafile.com/api/resolve?data=eyJpZCI6ImFiYw%3D%3D"
        val fromResolver = CimaNowExtractors.forafileRequestInfo(resolverUrl)
        assertNotNull(fromResolver)
        assertEquals(resolverUrl, fromResolver!!.resolverUrl)
        assertEquals(pageUrl, fromResolver.playerPageUrl)
        assertNull(CimaNowExtractors.forafileRequestInfo("https://forafile.com/?data=eyJpZCI6ImFiYw%3D%3D"))
    }

    @Test
    fun extractsForafileQualityArrayAndDirectUrl() {
        val response = JSONObject(
            """
            {
              "qualities": [
                { "name": "1080p", "url": "https://media.example/1080.mp4", "filename": "feature-1080.mp4" },
                { "name": "720p", "url": "https://media.example/720.mp4", "filename": "feature-720.mp4" },
                { "name": "480p", "url": "https://media.example/480.mp4", "filename": "feature-480.mp4" },
                { "name": "360p", "url": "https://media.example/360.mp4", "filename": "feature-360.mp4" }
              ]
            }
            """.trimIndent(),
        )

        val sources = CimaNowExtractors.parseForafileSources(response)
        assertEquals(4, sources.size)
        assertEquals(
            setOf(
                "https://media.example/1080.mp4",
                "https://media.example/720.mp4",
                "https://media.example/480.mp4",
                "https://media.example/360.mp4",
            ),
            sources.map { it.url }.toSet(),
        )
        assertTrue(sources.first { it.url.contains("1080") }.qualityLabel.contains("1080p"))
    }
}
