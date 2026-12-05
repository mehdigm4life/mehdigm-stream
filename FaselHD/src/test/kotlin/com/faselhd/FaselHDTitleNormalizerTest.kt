package com.faselhd

import org.junit.Assert.assertEquals
import org.junit.Test

class FaselHDTitleNormalizerTest {
    @Test
    fun removesTheRatingShownInTheSupernaturalTitle() {
        assertEquals("Supernatural", stripFaselHDRating("Supernatural 8.4 /10"))
    }

    @Test
    fun removesWrappedAndLabeledRatingSuffixes() {
        assertEquals("The Last of Us", stripFaselHDRating("The Last of Us (IMDb: 8.7/10)"))
        assertEquals("House of the Dragon", stripFaselHDRating("House of the Dragon | تقييم 8,4 / 10"))
    }

    @Test
    fun removesArabicIndicRatingSuffixesAndRepeatedScores() {
        assertEquals("مسلسل جديد", stripFaselHDRating("مسلسل جديد ٨٫٤ / ١٠"))
        assertEquals("Series Name", stripFaselHDRating("Series Name 8.4/10 | 9.1/10"))
    }

    @Test
    fun preservesTitlesThatOnlyContainNumbers() {
        assertEquals("1883", stripFaselHDRating("1883"))
        assertEquals("12 Monkeys", stripFaselHDRating("12 Monkeys"))
        assertEquals("The 100", stripFaselHDRating("The 100"))
    }

    @Test
    fun normalizesWhitespaceWhenThereIsNoRating() {
        assertEquals("Breaking Bad", stripFaselHDRating("  Breaking   Bad  "))
    }
}
