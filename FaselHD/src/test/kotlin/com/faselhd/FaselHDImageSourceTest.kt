package com.faselhd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FaselHDImageSourceTest {
    @Test
    fun skipsPlaceholderAndDataUriSourcesBeforeChoosingARealPoster() {
        val image = firstUsablePosterUrl(
            candidates = listOf(
                "data:image/gif;base64,AAAA",
                "not a URL",
                "https://cdn.example/poster.webp 640w, https://cdn.example/poster-small.webp 320w",
            ),
        ) { candidate ->
            candidate.takeIf { it.startsWith("https://") }
        }

        assertEquals("https://cdn.example/poster.webp", image)
    }

    @Test
    fun returnsNullWhenNoImageCandidateCanBeResolved() {
        val image = firstUsablePosterUrl(
            candidates = listOf("", "data:image/gif;base64,AAAA", "javascript:void(0)"),
        ) { candidate ->
            candidate.takeIf { it.startsWith("https://") }
        }

        assertNull(image)
    }
}
