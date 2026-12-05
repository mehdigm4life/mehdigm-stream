package com.faselhd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FaselHDTitleNormalizerTest {
    @Test
    fun removesTheRatingShownInTheSupernaturalTitleAndKeepsItsValue() {
        val parsed = parseFaselHDTitle("Supernatural 8.4 /10")

        assertEquals("Supernatural", parsed.title)
        assertEquals(8.4, parsed.rating ?: -1.0, 0.0001)
    }

    @Test
    fun removesWrappedAndLabeledRatingSuffixes() {
        assertEquals("The Last of Us", stripFaselHDRating("The Last of Us (IMDb: 8.7/10)"))
        assertEquals("House of the Dragon", stripFaselHDRating("House of the Dragon | تقييم 8,4 / 10"))
        assertEquals(8.7, parseFaselHDTitle("The Last of Us (IMDb: 8.7/10)").rating ?: -1.0, 0.0001)
    }

    @Test
    fun parsesArabicIndicRatingSuffixesAndRemovesRepeatedScores() {
        val arabic = parseFaselHDTitle("مسلسل جديد ٨٫٤ / ١٠")
        assertEquals("مسلسل جديد", arabic.title)
        assertEquals(8.4, arabic.rating ?: -1.0, 0.0001)

        val repeated = parseFaselHDTitle("Series Name 8.4/10 | 9.1/10")
        assertEquals("Series Name", repeated.title)
        assertEquals(9.1, repeated.rating ?: -1.0, 0.0001)
    }

    @Test
    fun preservesTitlesThatOnlyContainNumbers() {
        assertEquals("1883", stripFaselHDRating("1883"))
        assertEquals("12 Monkeys", stripFaselHDRating("12 Monkeys"))
        assertEquals("The 100", stripFaselHDRating("The 100"))
        assertNull(parseFaselHDTitle("The 100").rating)
    }

    @Test
    fun normalizesWhitespaceWhenThereIsNoRating() {
        assertEquals("Breaking Bad", stripFaselHDRating("  Breaking   Bad  "))
    }
}
