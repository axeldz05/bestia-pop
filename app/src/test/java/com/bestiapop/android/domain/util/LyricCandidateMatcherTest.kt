package com.bestiapop.android.domain.util

import com.bestiapop.android.domain.util.LyricCandidateMatcher.Candidate
import com.bestiapop.android.domain.util.LyricCandidateMatcher.ScriptGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricCandidateMatcherTest {
    @Test
    fun detectScriptGroups_identifiesWritingSystemsCorrectly() {
        val korean = LyricCandidateMatcher.detectScriptGroups("똑바로 봐 What's the situation")
        assertTrue(ScriptGroup.HANGUL in korean)
        assertTrue(ScriptGroup.LATIN in korean)
        assertFalse(ScriptGroup.JAPANESE_KANA in korean)

        val japanese = LyricCandidateMatcher.detectScriptGroups("沈むように溶けてゆくように")
        assertTrue(ScriptGroup.JAPANESE_KANA in japanese)
        assertFalse(ScriptGroup.HANGUL in japanese)

        val chinese = LyricCandidateMatcher.detectScriptGroups("素胚勾勒出青花笔锋浓转淡")
        assertTrue(ScriptGroup.HAN in chinese)
        assertFalse(ScriptGroup.JAPANESE_KANA in chinese)
        assertFalse(ScriptGroup.HANGUL in chinese)

        val cyrillic = LyricCandidateMatcher.detectScriptGroups("Группа крови на рукаве")
        assertTrue(ScriptGroup.CYRILLIC in cyrillic)

        val latin = LyricCandidateMatcher.detectScriptGroups("Hello world, this is English lyrics!")
        assertEquals(setOf(ScriptGroup.LATIN), latin)
    }

    @Test
    fun extractLanguageTags_extractsCanonicalTags() {
        assertEquals(setOf("japanese"), LyricCandidateMatcher.extractLanguageTags("TT (Japanese Ver.)"))
        assertEquals(setOf("japanese"), LyricCandidateMatcher.extractLanguageTags("TT [Japanese Version]"))
        assertEquals(setOf("japanese"), LyricCandidateMatcher.extractLanguageTags("Love Scenario - JP Ver"))
        assertEquals(setOf("chinese"), LyricCandidateMatcher.extractLanguageTags("Overdose (Chinese Ver.)"))
        assertEquals(setOf("english"), LyricCandidateMatcher.extractLanguageTags("Bad Boy (English Version)"))
        assertEquals(setOf("spanish"), LyricCandidateMatcher.extractLanguageTags("Bailando (Spanish Version)"))
        assertTrue(LyricCandidateMatcher.extractLanguageTags("Boy With Luv (feat. Halsey)").isEmpty())
    }

    @Test
    fun extractModifierTags_extractsPerformanceDecorators() {
        assertEquals(setOf("instrumental"), LyricCandidateMatcher.extractModifierTags("Title (Instrumental)"))
        assertEquals(setOf("instrumental"), LyricCandidateMatcher.extractModifierTags("Title [Karaoke]"))
        assertEquals(setOf("live"), LyricCandidateMatcher.extractModifierTags("Title (Live in London)"))
        assertEquals(setOf("acoustic"), LyricCandidateMatcher.extractModifierTags("Title (Acoustic)"))
        assertEquals(setOf("remix"), LyricCandidateMatcher.extractModifierTags("Title (Club Remix)"))
    }

    @Test
    fun selectBest_prefersKoreanOriginalOverJapaneseVersion_forLatinTitle() {
        val candidates =
            listOf(
                Candidate(
                    lyrics = "どうしようもない この感情 (Japanese lyrics...)",
                    isSynced = true,
                    trackName = "The Eve (Japanese Ver.)",
                    albumName = "Japanese Release",
                ),
                Candidate(
                    lyrics = "똑바로 봐 What's the situation 당황한 너의 표정 너머...",
                    isSynced = true,
                    trackName = "The Eve",
                    albumName = "The War",
                ),
                Candidate(
                    lyrics = "Ddokbaro bwa What's the situation (Romanized lyrics)...",
                    isSynced = true,
                    trackName = "The Eve",
                    albumName = "The War",
                ),
            )

        val winner = LyricCandidateMatcher.selectBest(candidates, targetTitle = "The Eve", targetArtist = "EXO")
        assertNotNull(winner)
        assertEquals("The Eve", winner?.trackName)
        assertTrue(winner?.lyrics?.contains("똑바로 봐") == true)
    }

    @Test
    fun selectBest_respectsExplicitJapaneseRequest() {
        val candidates =
            listOf(
                Candidate(
                    lyrics = "どうしようもない この感情 (Japanese lyrics...)",
                    isSynced = true,
                    trackName = "TT (Japanese Ver.)",
                    albumName = "#TWICE",
                ),
                Candidate(
                    lyrics = "이러지도 못하는데 저러지도 못하네 (Korean lyrics...)",
                    isSynced = true,
                    trackName = "TT",
                    albumName = "TWICEcoaster : LANE 1",
                ),
            )

        val winner = LyricCandidateMatcher.selectBest(candidates, targetTitle = "TT (Japanese Ver.)", targetArtist = "TWICE")
        assertNotNull(winner)
        assertEquals("TT (Japanese Ver.)", winner?.trackName)
        assertTrue(winner?.lyrics?.contains("どうしようもない") == true)
    }

    @Test
    fun selectBest_prefersJapaneseKanaOverEnglishOrKorean() {
        val candidates =
            listOf(
                Candidate(
                    lyrics = "沈むように溶けてゆくように 二人だけの空が広がる夜に...",
                    isSynced = true,
                    trackName = "夜に駆ける",
                    albumName = "THE BOOK",
                ),
                Candidate(
                    lyrics = "Racing into the night (English lyrics...)",
                    isSynced = true,
                    trackName = "Into the night (English Ver.)",
                    albumName = "English Album",
                ),
            )

        val winner = LyricCandidateMatcher.selectBest(candidates, targetTitle = "夜に駆ける", targetArtist = "YOASOBI")
        assertNotNull(winner)
        assertTrue(winner?.lyrics?.contains("沈むように") == true)
    }

    @Test
    fun selectBest_prefersCyrillicOriginalOverRomanized() {
        val candidates =
            listOf(
                Candidate(
                    lyrics = "Теплое место, но улицы ждут отпечатков наших ног...",
                    isSynced = true,
                    trackName = "Группа крови",
                    albumName = "Группа крови",
                ),
                Candidate(
                    lyrics = "Teploe mesto, no ulitsy zhdut otpechatkov nashikh nog...",
                    isSynced = true,
                    trackName = "Gruppa Krovi",
                    albumName = "Gruppa Krovi",
                ),
            )

        val winner = LyricCandidateMatcher.selectBest(candidates, targetTitle = "Gruppa Krovi", targetArtist = "Kino")
        assertNotNull(winner)
        assertTrue(winner?.lyrics?.contains("Теплое место") == true)
    }

    @Test
    fun selectBest_prefersStudioOriginalOverInstrumentalOrLive() {
        val candidates =
            listOf(
                Candidate(
                    lyrics = "[Instrumental]",
                    isSynced = false,
                    trackName = "Bohemian Rhapsody (Instrumental)",
                    albumName = "A Night at the Opera",
                ),
                Candidate(
                    lyrics = "Is this the real life? Is this just fantasy?...",
                    isSynced = true,
                    trackName = "Bohemian Rhapsody",
                    albumName = "A Night at the Opera",
                ),
                Candidate(
                    lyrics = "Is this the real life? (Live cheering...)",
                    isSynced = true,
                    trackName = "Bohemian Rhapsody (Live at Wembley)",
                    albumName = "Live at Wembley",
                ),
            )

        val winner = LyricCandidateMatcher.selectBest(candidates, targetTitle = "Bohemian Rhapsody", targetArtist = "Queen")
        assertNotNull(winner)
        assertEquals("Bohemian Rhapsody", winner?.trackName)
        assertEquals("A Night at the Opera", winner?.albumName)
    }

    @Test
    fun isValidExactMatch_rejectsKanaForKoreanTarget() {
        assertFalse(
            LyricCandidateMatcher.isValidExactMatch(
                lyrics = "どうしようもない この感情",
                targetTitle = "TT",
                targetArtist = "트와이스", // Hangul artist
            ),
        )

        assertTrue(
            LyricCandidateMatcher.isValidExactMatch(
                lyrics = "이러지도 못하는데 저러지도 못하네",
                targetTitle = "TT",
                targetArtist = "TWICE",
            ),
        )
    }
}
