package com.anime4up

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Anime4UpHarProviderSupportTest {
    @Test
    fun everyProviderRevealedByTheHarHasADedicatedRoute() {
        // The HAR's direct A4SL playback targets.
        assertTrue(Anime4UpExtractorSuite.isUqloadProvider("strm9.uqload.vc", null))
        assertTrue(Anime4UpExtractorSuite.isMegaMaxProvider("megamax.me"))

        // MegaMax's JSON mirror list exposes these driver names and domains.
        assertTrue(Anime4UpExtractorSuite.isEarnVidsProvider("morencius.com", "earnvids"))
        assertTrue(Anime4UpExtractorSuite.isLuluStreamProvider("lulustream.com", "lulustream"))
        assertTrue(Anime4UpExtractorSuite.isMixdropProvider("mxdrop.click", "mixdrop"))
        assertTrue(Anime4UpExtractorSuite.isSaveFilesProvider("savefiles.com", "savefiles"))
        assertTrue(Anime4UpExtractorSuite.isByseProvider("byseraguci.com", "byse"))
        assertTrue(Anime4UpExtractorSuite.isFileServeProvider("fileserve.com", "Fileserve"))
    }

    @Test
    fun fileServeIsRoutedInsteadOfBeingDroppedAsUnsupported() {
        assertFalse(Anime4UpExtractorSuite.SKIP_HOSTS.any { "fileserve.com".contains(it) })
        assertFalse(Anime4UpExtractorSuite.isFileServeProvider("fileserve.com.attacker.example", null))
    }

    @Test
    fun hostMatchingDoesNotAcceptLookalikeUqloadOrMegaMaxDomains() {
        assertFalse(Anime4UpExtractorSuite.isUqloadProvider("uqload.vc.attacker.example", null))
        assertFalse(Anime4UpExtractorSuite.isMegaMaxProvider("megamax.me.attacker.example"))
    }
}
