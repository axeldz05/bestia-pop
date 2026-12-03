package com.bestiapop.android.domain.util

import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneticMatchHelperTest {
    @Test
    fun matchesPhonetically_gansAnRous_matchesGunsNRoses() {
        val matches =
            PhoneticMatchHelper.matchesPhonetically(
                query = "gans an rous",
                targetText = "Guns N' Roses",
            )
        assertTrue(matches)
    }

    @Test
    fun matchesPhonetically_kueen_matchesQueen() {
        val matches =
            PhoneticMatchHelper.matchesPhonetically(
                query = "kueen",
                targetText = "Queen",
            )
        assertTrue(matches)
    }

    @Test
    fun matchesPhonetically_eisiDisi_matchesAcDc() {
        val matches =
            PhoneticMatchHelper.matchesPhonetically(
                query = "eisi disi",
                targetText = "AC/DC",
            )
        assertTrue(matches)
    }

    @Test
    fun matchesPhonetically_maicolYacson_matchesMichaelJackson() {
        val matches =
            PhoneticMatchHelper.matchesPhonetically(
                query = "maicol yacson",
                targetText = "Michael Jackson",
            )
        assertTrue(matches)
    }

    @Test
    fun similarity_edgeCases() {
        org.junit.Assert.assertEquals(1.0, PhoneticMatchHelper.similarity("", ""), 0.001)
        org.junit.Assert.assertEquals(0.0, PhoneticMatchHelper.similarity("a", ""), 0.001)
        org.junit.Assert.assertEquals(0.0, PhoneticMatchHelper.similarity("", "b"), 0.001)
        org.junit.Assert.assertEquals(1.0, PhoneticMatchHelper.similarity("a", "a"), 0.001)
        org.junit.Assert.assertEquals(0.0, PhoneticMatchHelper.similarity("a", "b"), 0.001)
    }

    @Test
    fun matchesPhonetically_emptyOrNonMatch() {
        org.junit.Assert.assertFalse(PhoneticMatchHelper.matchesPhonetically("", "Guns N' Roses"))
        org.junit.Assert.assertFalse(PhoneticMatchHelper.matchesPhonetically("hello", ""))
        org.junit.Assert.assertFalse(PhoneticMatchHelper.matchesPhonetically("completely unrelated", "Guns N' Roses"))
    }

    @Test
    fun matchesFuzzyToken_prefixAndDistanceRules() {
        // Target starts with query prefix (length >= 3)
        assertTrue(PhoneticMatchHelper.matchesFuzzyToken("beatl", "beatles"))
        assertTrue(PhoneticMatchHelper.matchesFuzzyToken("ther", "therapy"))

        // Query starting with a short word should NOT match that short word
        org.junit.Assert.assertFalse(PhoneticMatchHelper.matchesFuzzyToken("therapy", "the"))
        org.junit.Assert.assertFalse(PhoneticMatchHelper.matchesFuzzyToken("consequence", "con"))

        // Typo tolerance
        assertTrue(PhoneticMatchHelper.matchesFuzzyToken("nirvaa", "nirvana"))
        assertTrue(PhoneticMatchHelper.matchesFuzzyToken("piggy", "peggy"))
        assertTrue(PhoneticMatchHelper.matchesFuzzyToken("dane", "dance"))
    }

    @Test
    fun matchesPhoneticallyFolded_matchesPreFoldedQuery() {
        val query = "gans an rous"
        val queryFolded = PhoneticMatchHelper.fold(query)
        val tokens = queryFolded.split(' ').filter { it.length >= 2 }

        assertTrue(
            PhoneticMatchHelper.matchesPhoneticallyFolded(
                queryFolded = queryFolded,
                targetText = "Guns N' Roses",
                queryTokens = tokens,
            ),
        )
        assertTrue(
            PhoneticMatchHelper.matchesPhoneticallyFolded(
                queryFolded = queryFolded,
                targetText = "guns and roses",
            ),
        )
        org.junit.Assert.assertFalse(
            PhoneticMatchHelper.matchesPhoneticallyFolded(
                queryFolded = queryFolded,
                targetText = "Led Zeppelin",
            ),
        )
    }

    @Test
    fun fold_cachingConsistency() {
        PhoneticMatchHelper.clearCaches()
        val f1 = PhoneticMatchHelper.fold("Michael Jackson")
        val f2 = PhoneticMatchHelper.fold("Michael Jackson")
        org.junit.Assert.assertEquals(f1, f2)
        PhoneticMatchHelper.clearCaches()
    }

    @Test
    fun levenshtein_computesCorrectDistanceBothWays() {
        org.junit.Assert.assertEquals(1, PhoneticMatchHelper.levenshtein("dane", "dance"))
        org.junit.Assert.assertEquals(1, PhoneticMatchHelper.levenshtein("dance", "dane"))
        org.junit.Assert.assertEquals(0, PhoneticMatchHelper.levenshtein("bestia", "bestia"))
        org.junit.Assert.assertEquals(6, PhoneticMatchHelper.levenshtein("", "bestia"))
        org.junit.Assert.assertEquals(6, PhoneticMatchHelper.levenshtein("bestia", ""))
    }

    @Test
    fun fold_shortUReplacements_areWordBounded() {
        PhoneticMatchHelper.clearCaches()
        val fantasy = PhoneticMatchHelper.fold("fantasy")
        val france = PhoneticMatchHelper.fold("france")
        assertTrue(fantasy.contains("fan"))
        assertTrue(france.contains("ran"))
        assertTrue(PhoneticMatchHelper.fold("gans") == "guns")
    }
}
