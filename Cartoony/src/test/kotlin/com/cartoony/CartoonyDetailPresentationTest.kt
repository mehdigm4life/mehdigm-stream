package com.cartoony

import org.junit.Assert.assertEquals
import org.junit.Test

class CartoonyDetailPresentationTest {
    @Test
    fun movieWithMultipleAvailableVersionsShowsEpisodeList() {
        assertEquals(DetailPresentation.EPISODE_LIST, detailPresentation(isMovie = true, episodeCount = 2))
    }

    @Test
    fun movieWithoutEpisodesShowsComingSoonInsteadOfFailingToLoad() {
        assertEquals(DetailPresentation.COMING_SOON, detailPresentation(isMovie = true, episodeCount = 0))
        assertEquals(DetailPresentation.COMING_SOON, detailPresentation(isMovie = false, episodeCount = 0))
    }

    @Test
    fun aSingleMovieEpisodeKeepsTheNormalMovieFlow() {
        assertEquals(DetailPresentation.MOVIE, detailPresentation(isMovie = true, episodeCount = 1))
    }

    @Test
    fun regularSeriesKeepsItsEpisodeListEvenWithOneEpisode() {
        assertEquals(DetailPresentation.EPISODE_LIST, detailPresentation(isMovie = false, episodeCount = 1))
    }
}
