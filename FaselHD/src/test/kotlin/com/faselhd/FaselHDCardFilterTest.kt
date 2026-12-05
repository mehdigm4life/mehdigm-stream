package com.faselhd

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FaselHDCardFilterTest {
    @Test
    fun filtersTheArabicFaselPlusSubscriptionCardByTitle() {
        assertTrue(
            isFaselPlusPromotionalCard(
                "فاصل بلس - المميزات والاشتراكات",
                "https://www.fasel-hd.co/plus/",
            ),
        )
    }

    @Test
    fun filtersThePromotionByEnglishTitleOrArabicUrl() {
        assertTrue(isFaselPlusPromotionalCard("Fasel Plus features", "https://example.test/page/"))
        assertTrue(
            isFaselPlusPromotionalCard(
                "الاشتراكات والمميزات",
                "https://example.test/%D9%81%D8%A7%D8%B5%D9%84-%D8%A8%D9%84%D8%B3/",
            ),
        )
    }

    @Test
    fun keepsOrdinaryCatalogCards() {
        assertFalse(
            isFaselPlusPromotionalCard(
                "Romelia Senki الحلقة 10",
                "https://www.fasel-hd.co/series/romelia-senki/",
            ),
        )
    }
}
