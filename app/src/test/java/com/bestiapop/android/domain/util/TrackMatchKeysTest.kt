package com.bestiapop.android.domain.util

import com.bestiapop.android.data.listenbrainz.MatchedRemoteTrack
import com.bestiapop.android.data.listenbrainz.rematchLocals
import com.bestiapop.android.data.model.Album
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackMatchKeysTest {
    private fun song(
        id: Long,
        title: String,
        artist: String,
        isRemote: Boolean = false,
    ) = Song(
        id = id,
        uriString = if (isRemote) "remote://stream/$id" else "file:///$id",
        title = title,
        artist = artist,
        album = "A",
        durationMs = 1L,
    )

    @Test
    fun lookupLocalSong_findsByNormalizedArtistTitle() {
        val library = listOf(song(1, "Creep!", "Radiohead"))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val found =
            TrackMatchKeys.lookupLocalSong(
                index,
                TrackIdentity(title = "creep", artist = "radiohead"),
            )
        assertEquals(1L, found?.id)
    }

    @Test
    fun normalize_foldsDiacritics() {
        assertEquals("cancion", TrackMatchKeys.normalize("Canción"))
        assertEquals("senor", TrackMatchKeys.normalize("Señor"))
        assertEquals("radiohead|creep", TrackMatchKeys.matchKey("Radiohead", "Creep!"))
        assertEquals("radiohead|creep", TrackMatchKeys.composeKey("radiohead", "creep"))
        assertEquals("radiohead|creep", TrackMatchKeys.matchKeyPreNormalized("radiohead", "creep"))
        assertEquals("", TrackMatchKeys.composeKey("", "creep"))
        assertEquals("", TrackMatchKeys.composeKey("radiohead", ""))
    }

    @Test
    fun normalize_handlesAsciiAndDiacriticsCorrectly() {
        assertEquals("bjork", TrackMatchKeys.normalize("Björk"))
        assertEquals("radiohead", TrackMatchKeys.normalize("Radiohead"))
        // Second call should hit the LRU cache
        assertEquals("radiohead", TrackMatchKeys.normalize("Radiohead"))
        assertEquals("post 1995", TrackMatchKeys.normalize("Post (1995)"))
        assertEquals("", TrackMatchKeys.normalize(""))
    }

    @Test
    fun ensureCapacity_scalesCacheForLargeLibrariesAndClamps() {
        TrackMatchKeys.clearCaches()
        assertEquals(TrackMatchKeys.DEFAULT_CACHE_CAPACITY, TrackMatchKeys.currentNormalizeCacheCapacity)
        assertEquals(TrackMatchKeys.DEFAULT_CACHE_CAPACITY, TrackMatchKeys.currentCandidateKeysCacheCapacity)

        TrackMatchKeys.ensureCapacity(3_000)
        assertEquals(9_000, TrackMatchKeys.currentNormalizeCacheCapacity)
        assertEquals(9_000, TrackMatchKeys.currentCandidateKeysCacheCapacity)

        // Beyond ceiling: clamped to MAX_CACHE_CEILING
        TrackMatchKeys.ensureCapacity(60_000)
        assertEquals(TrackMatchKeys.MAX_CACHE_CEILING, TrackMatchKeys.currentNormalizeCacheCapacity)
        assertEquals(TrackMatchKeys.MAX_CACHE_CEILING, TrackMatchKeys.currentCandidateKeysCacheCapacity)

        // clearCaches resets to default capacity
        TrackMatchKeys.clearCaches()
        assertEquals(TrackMatchKeys.DEFAULT_CACHE_CAPACITY, TrackMatchKeys.currentNormalizeCacheCapacity)
        assertEquals(TrackMatchKeys.DEFAULT_CACHE_CAPACITY, TrackMatchKeys.currentCandidateKeysCacheCapacity)
    }

    @Test
    fun buildLibraryIndex_automaticallyScalesCacheForLargeLibraries() {
        TrackMatchKeys.clearCaches()
        val songs = (1..1500).map { i -> song(i.toLong(), "Song $i", "Artist $i") }
        TrackMatchKeys.buildLibraryIndex(songs)

        assertTrue(TrackMatchKeys.currentNormalizeCacheCapacity >= 4500)
        assertTrue(TrackMatchKeys.currentCandidateKeysCacheCapacity >= 4500)
        assertTrue(TrackMatchKeys.candidateKeysCacheSize >= 1500)
        TrackMatchKeys.clearCaches()
    }

    @Test
    fun lookupLocalSong_matchesWithoutTildes() {
        val library = listOf(song(2, "La Canción", "José"))
        val found =
            TrackMatchKeys.lookupLocalSong(
                TrackMatchKeys.buildLibraryIndex(library),
                TrackIdentity(title = "la cancion", artist = "jose"),
            )
        assertEquals(2L, found?.id)
    }

    @Test
    fun containsNormalized_substringIgnoresDiacritics() {
        assertTrue(TrackMatchKeys.containsNormalized("La Canción del Verano", "cancion"))
        assertTrue(TrackMatchKeys.containsNormalized("José José", "jose"))
        assertFalse(TrackMatchKeys.containsNormalized("Creep", "cancion"))
    }

    @Test
    fun containsNormalized_punctuationOnlyNeedleDoesNotMatch() {
        assertFalse(TrackMatchKeys.containsNormalized("Creep", "!!!"))
        assertTrue(TrackMatchKeys.containsNormalized("Creep", ""))
        assertTrue(TrackMatchKeys.containsNormalized("Creep", "   "))
    }

    @Test
    fun lookupLocalSong_returnsNullWhenMissing() {
        val index = TrackMatchKeys.buildLibraryIndex(listOf(song(1, "A", "B")))
        assertNull(
            TrackMatchKeys.lookupLocalSong(index, TrackIdentity(title = "X", artist = "Y")),
        )
    }

    @Test
    fun rematchLocals_fillsOnlyUnmatchedAndKeepsExisting() {
        val local = song(9, "Hit", "Band")
        val already =
            MatchedRemoteTrack(
                identity = TrackIdentity(title = "Hit", artist = "Band"),
                recordingMbid = "r1",
                localSong = local,
            )
        val pending =
            MatchedRemoteTrack(
                identity = TrackIdentity(title = "New", artist = "Band"),
                recordingMbid = "r2",
                localSong = null,
            )
        val library = listOf(local, song(10, "New", "Band"))
        val rematched = listOf(already, pending).rematchLocals(library)
        assertSame(local, rematched[0].localSong)
        assertEquals(10L, rematched[1].localSong?.id)
    }

    @Test
    fun matchMetasAgainstLibrary_mapsWithSharedIndex() {
        val library = listOf(song(1, "A", "B"), song(2, "C", "D"))
        val metas =
            listOf(
                TrackIdentity(title = "A", artist = "B"),
                TrackIdentity(title = "Missing", artist = "Z"),
                TrackIdentity(title = "", artist = "B"),
            )
        val matched =
            TrackMatchKeys.matchMetasAgainstLibrary(
                items = metas,
                library = library,
                skipBlank = true,
            ) { meta, local -> meta.title to local?.id }
        assertEquals(listOf("A" to 1L, "Missing" to null), matched)
    }

    @Test
    fun matchAgainstLibrary_passesWholeItem() {
        val library = listOf(song(5, "Hit", "Band"))

        data class Scored(
            val meta: TrackIdentity,
            val score: Double,
        )
        val items = listOf(Scored(TrackIdentity(title = "Hit", artist = "Band"), 0.9))
        val out =
            TrackMatchKeys.matchAgainstLibrary(
                items = items,
                library = library,
                metaOf = { it.meta },
            ) { item, local -> item.score to local?.id }
        assertEquals(listOf(0.9 to 5L), out)
    }

    @Test
    fun lookupLocalSong_matchesTransliteratedOriginalTitle_soranin() {
        val library = listOf(song(1549, "Soranin", "ASIAN KUNG-FU GENERATION"))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val query = TrackIdentity(title = "ソラニン", artist = "ASIAN KUNG-FU GENERATION")
        val found = TrackMatchKeys.lookupLocalSong(index, query)
        assertEquals(1549L, found?.id)
    }

    @Test
    fun lookupLocalSong_matchesOriginalLocalTitle_withRomanizedQuery() {
        val library = listOf(song(1745, "ソラニン", "ASIAN KUNG-FU GENERATION"))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val query = TrackIdentity(title = "Soranin", artist = "ASIAN KUNG-FU GENERATION")
        val found = TrackMatchKeys.lookupLocalSong(index, query)
        assertEquals(1745L, found?.id)
    }

    @Test
    fun lookupLocalSong_matchesJapaneseRLVariation() {
        val library = listOf(song(10, "Solanin", "ASIAN KUNG-FU GENERATION"))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val query = TrackIdentity(title = "Soranin", artist = "ASIAN KUNG-FU GENERATION")
        val found = TrackMatchKeys.lookupLocalSong(index, query)
        assertEquals(10L, found?.id)
    }

    @Test
    fun lookupLocalSong_matchesParenthesizedBilingualTitle() {
        val library = listOf(song(20, "夜鷹 (Yodaka)", "Artist"))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val queryInside = TrackIdentity(title = "Yodaka", artist = "Artist")
        val queryOutside = TrackIdentity(title = "夜鷹", artist = "Artist")
        assertEquals(20L, TrackMatchKeys.lookupLocalSong(index, queryInside)?.id)
        assertEquals(20L, TrackMatchKeys.lookupLocalSong(index, queryOutside)?.id)
    }

    @Test
    fun lookupLocalSong_matchesCosmeticNoiseTitle() {
        val library = listOf(song(30, "Rewrite (2016 Rerecorded)", "ASIAN KUNG-FU GENERATION"))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val query = TrackIdentity(title = "Rewrite", artist = "ASIAN KUNG-FU GENERATION")
        val found = TrackMatchKeys.lookupLocalSong(index, query)
        assertEquals(30L, found?.id)
    }

    @Test
    fun buildLibraryIndex_localSongWinsOverRemoteSong() {
        val local = song(1549, "Soranin", "ASIAN KUNG-FU GENERATION", isRemote = false)
        val remote = song(1745, "ソラニン", "ASIAN KUNG-FU GENERATION", isRemote = true)
        val index = TrackMatchKeys.buildLibraryIndex(listOf(remote, local))
        val query = TrackIdentity(title = "ソラニン", artist = "ASIAN KUNG-FU GENERATION")
        val found = TrackMatchKeys.lookupLocalSong(index, query)
        assertEquals(1549L, found?.id)
    }

    @Test
    fun filterNotMatchingSongs_excludesExactMatchesInLocalSongs() {
        val localSongs =
            listOf(
                song(1, "Bohemian Rhapsody", "Queen"),
                song(2, "Canción Animal", "Soda Stereo"),
            )
        val catalogTracks =
            listOf(
                OnlineCatalogTrack(id = "cat-1", title = "Bohemian Rhapsody", artist = "Queen"),
                OnlineCatalogTrack(id = "cat-2", title = "Don't Stop Me Now", artist = "Queen"),
                OnlineCatalogTrack(id = "cat-3", title = "cancion animal", artist = "soda stereo"),
                OnlineCatalogTrack(id = "cat-4", title = "De Música Ligera", artist = "Soda Stereo"),
            )

        val filtered = catalogTracks.filterNotMatchingSongs(localSongs)

        assertEquals(2, filtered.size)
        assertEquals("cat-2", filtered[0].id)
        assertEquals("cat-4", filtered[1].id)
    }

    @Test
    fun filterNotMatchingAlbums_excludesExactMatchesInLocalAlbums() {
        val localAlbums =
            listOf(
                Album(name = "Abbey Road", artist = "The Beatles", songCount = 17),
                Album(name = "Dynamo", artist = "Soda Stereo", songCount = 12),
            )
        val catalogAlbums =
            listOf(
                CatalogAlbum(id = "cat-alb-1", title = "Abbey Road (Super Deluxe Edition)", artist = "The Beatles", coverUrl = null),
                CatalogAlbum(id = "cat-alb-2", title = "Let It Be", artist = "The Beatles", coverUrl = null),
                CatalogAlbum(id = "cat-alb-3", title = "dynamo", artist = "soda stereo", coverUrl = null),
                CatalogAlbum(id = "cat-alb-4", title = "Signos", artist = "Soda Stereo", coverUrl = null),
            )

        val filtered = catalogAlbums.filterNotMatchingAlbums(localAlbums)

        assertEquals(2, filtered.size)
        assertEquals("cat-alb-2", filtered[0].id)
        assertEquals("cat-alb-4", filtered[1].id)
    }

    @Test
    fun lookupLocalSong_matchesKatakanaLoanwordEnding_neoteny() {
        val library = listOf(song(77, "ネオテニー", "ASIAN KUNG-FU GENERATION"))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val query = TrackIdentity(title = "Neoteny", artist = "ASIAN KUNG-FU GENERATION")
        val found = TrackMatchKeys.lookupLocalSong(index, query)
        assertEquals(77L, found?.id)
    }

    @Test
    fun lookupLocalSong_matchesArtistWithTrailingPeriod_chilliBeans() {
        val library = listOf(song(88, "rose", "Chilli Beans."))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val query = TrackIdentity(title = "rose", artist = "Chilli Beans")
        val found = TrackMatchKeys.lookupLocalSong(index, query)
        assertEquals(88L, found?.id)
    }

    @Test
    fun lookupLocalSong_matchesRomajiLongVowelsAndConsonants_jyocho() {
        val library = listOf(song(99, "The Beautiful Cycle of Terminal", "Jyocho"))
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val query = TrackIdentity(title = "The Beautiful Cycle of Terminal", artist = "Jocho")
        val found = TrackMatchKeys.lookupLocalSong(index, query)
        assertEquals(99L, found?.id)
    }

    @Test
    fun filterMissingAlbumCandidates_matchesByTrackNumberAndDurationAcrossLanguages() {
        val local =
            listOf(
                Song(
                    id = 101,
                    uriString = "file:///101",
                    title = "あなたは煙草 私はシャボン",
                    artist = "Lovely Summer Chan",
                    album = "LSC",
                    trackNumber = 1,
                    durationMs = 240_000L,
                ),
                Song(
                    id = 102,
                    uriString = "file:///102",
                    title = "青い車",
                    artist = "Lovely Summer Chan",
                    album = "LSC",
                    trackNumber = 2,
                    durationMs = 180_000L,
                ),
            )
        val candidates =
            listOf(
                OnlineCatalogTrack(
                    id = "c1",
                    title = "You smoke, I bubble",
                    artist = "Lovely Summer Chan",
                    album = "LSC",
                    trackNumber = 1,
                    durationMs = 241_000L,
                ),
                OnlineCatalogTrack(
                    id = "c2",
                    title = "Blue Car",
                    artist = "Lovely Summer Chan",
                    album = "LSC",
                    trackNumber = 2,
                    durationMs = 179_000L,
                ),
            )

        val missing = filterMissingAlbumCandidates(candidates, local)
        assertTrue(missing.isEmpty())
    }

    @Test
    fun filterMissingAlbumCandidates_preservesTrulyMissingTrack() {
        val local =
            listOf(
                Song(
                    id = 201,
                    uriString = "file:///201",
                    title = "走れ",
                    artist = "tricot",
                    album = "AND",
                    trackNumber = 1,
                    durationMs = 200_000L,
                ),
            )
        val candidates =
            listOf(
                OnlineCatalogTrack(
                    id = "cand-1",
                    title = "Hashire",
                    artist = "tricot",
                    album = "AND",
                    trackNumber = 1,
                    durationMs = 201_000L,
                ),
                OnlineCatalogTrack(
                    id = "cand-2",
                    title = "E",
                    artist = "tricot",
                    album = "AND",
                    trackNumber = 2,
                    durationMs = 210_000L,
                ),
            )

        val missing = filterMissingAlbumCandidates(candidates, local)
        assertEquals(1, missing.size)
        assertEquals("cand-2", missing[0].id)
    }

    @Test
    fun matchesQuery_foldsDiacriticsAndPunctuation() {
        assertTrue(TrackMatchKeys.matchesQuery("Canción Para Mi Muerte", "cancion"))
        assertTrue(TrackMatchKeys.matchesQuery("Señor Cobranza", "senor cobranza"))
        assertTrue(TrackMatchKeys.matchesQuery("Björk - Hunter", "bjork"))
    }

    @Test
    fun matchesQuery_multiTokenMatchingAndOrderIndependence() {
        val songHaystack = "Bohemian Rhapsody Queen A Night at the Opera"
        assertTrue(TrackMatchKeys.matchesQuery(songHaystack, "queen bohemian"))
        assertTrue(TrackMatchKeys.matchesQuery(songHaystack, "bohemian queen opera"))
        assertFalse(TrackMatchKeys.matchesQuery(songHaystack, "queen beatles"))
    }

    @Test
    fun matchesQuery_emptyOrBlankMatchesEverything() {
        assertTrue(TrackMatchKeys.matchesQuery("Any Song", ""))
        assertTrue(TrackMatchKeys.matchesQuery("Any Song", "   "))
    }

    @Test
    fun foldRomajiVowels_foldsLongVowels() {
        assertEquals("tekoku", TrackMatchKeys.foldRomajiVowels("teikoku"))
        assertEquals("tokyo", TrackMatchKeys.foldRomajiVowels("toukyou"))
        assertEquals("kore", TrackMatchKeys.foldRomajiVowels("koree"))
        assertEquals("osaka", TrackMatchKeys.foldRomajiVowels("oosaka"))
        assertEquals("tono", TrackMatchKeys.foldRomajiVowels("tohno"))
    }

    @Test
    fun matchesQuery_supportsRomajiVowelFolding() {
        // "kinokotekoku" query matches "Kinokoteikoku"
        assertTrue(TrackMatchKeys.matchesQuery("Kinokoteikoku", "kinokotekoku"))
        // "kinokoteikoku" query matches "Kinokotekoku"
        assertTrue(TrackMatchKeys.matchesQuery("Kinokotekoku", "kinokoteikoku"))
        // Song haystack with folded vowels
        assertTrue(TrackMatchKeys.matchesQuery("Chronostasis Kinokoteikoku eureka", "kinokotekoku"))
    }

    @Test
    fun matchesQuery_supportsKnownCrossScriptAliases() {
        MetadataSplitter.registerArtistAlias("Kinokoteikoku", "きのこ帝国")
        // "kinokotekoku" query matches Kanji artist "きのこ帝国"
        assertTrue(TrackMatchKeys.matchesQuery("きのこ帝国", "kinokotekoku"))
        assertTrue(TrackMatchKeys.matchesQuery("きのこ帝国", "kinokoteikoku"))
        // Combined song haystack matches
        assertTrue(TrackMatchKeys.matchesQuery("Whirlpool きのこ帝国 eureka", "kinokotekoku"))
    }

    @Test
    fun matchesQuery_supportsNonLatinQueriesAgainstLatinHaystack() {
        MetadataSplitter.extractAndRegisterAliases("RADWIMPS (ラッドウィンプス)")
        MetadataSplitter.extractAndRegisterAliases("t.A.T.u. (Тату)")
        // Cyrillic query matches Latin song
        assertTrue(TrackMatchKeys.matchesQuery("Kino Gruppa Krovi Blood Type", "Группа крови"))
        assertTrue(TrackMatchKeys.matchesQuery("Kino Gruppa Krovi", "Кино"))
        // Katakana query matches Latin artist with known alias
        assertTrue(TrackMatchKeys.matchesQuery("RADWIMPS Sparkle Your Name", "ラッドウィンプス"))
        // Cyrillic query matches Tatu
        assertTrue(TrackMatchKeys.matchesQuery("Tatu All The Things She Said", "Тату"))
    }

    @Test
    fun lookupLocalSong_matchesCrossScriptTransliteratedTitlesWithDuration() {
        val library =
            listOf(
                Song(
                    id = 42L,
                    uriString = "file:///kino.mp3",
                    title = "Gruppa Krovi",
                    artist = "Kino",
                    album = "Gruppa Krovi",
                    durationMs = 238_000L,
                    trackNumber = 1,
                ),
            )
        val index = TrackMatchKeys.buildLibraryIndex(library)

        // Querying with Cyrillic title and alias artist:
        val match =
            TrackMatchKeys.lookupLocalSong(
                index,
                TrackIdentity(
                    title = "Группа крови",
                    artist = "Кино",
                    album = "Группа крови",
                    durationMs = 238_500L,
                    trackNumber = 1,
                ),
            )
        assertEquals(42L, match?.id)
    }

    @Test
    fun lookupLocalSong_matchesTranslatedTitleOnSameAlbumByTrackNumber() {
        val library =
            listOf(
                Song(
                    id = 100L,
                    uriString = "file:///sparkle.mp3",
                    title = "Sparkle",
                    artist = "RADWIMPS",
                    album = "Your Name",
                    durationMs = 410_000L,
                    trackNumber = 3,
                ),
            )
        val index = TrackMatchKeys.buildLibraryIndex(library)

        // Querying with Japanese title on the same album and track number:
        val match =
            TrackMatchKeys.lookupLocalSong(
                index,
                TrackIdentity(
                    title = "スパークル",
                    artist = "RADWIMPS",
                    album = "Your Name",
                    durationMs = 410_200L,
                    trackNumber = 3,
                ),
            )
        assertEquals(100L, match?.id)
    }

    @Test
    fun lookupLocalSong_matchesTranslatedTitleWithCrossLingualAlbumName() {
        val library =
            listOf(
                Song(
                    id = 101L,
                    uriString = "file:///zenzenzense.mp3",
                    title = "Zenzenzense",
                    artist = "RADWIMPS",
                    album = "Your Name",
                    durationMs = 285_000L,
                    trackNumber = 1,
                ),
            )
        val index = TrackMatchKeys.buildLibraryIndex(library)

        val match =
            TrackMatchKeys.lookupLocalSong(
                index,
                TrackIdentity(
                    title = "前前前世",
                    artist = "RADWIMPS",
                    album = "Your Name (君の名は。)",
                    durationMs = 285_500L,
                    trackNumber = 1,
                ),
            )
        assertEquals(101L, match?.id)
    }

    @Test
    fun lookupLocalSong_doesNotMatchWhenTrackNumbersConflict() {
        val library =
            listOf(
                Song(
                    id = 102L,
                    uriString = "file:///track1.mp3",
                    title = "Song One",
                    artist = "Artist",
                    album = "Album",
                    durationMs = 200_000L,
                    trackNumber = 1,
                ),
            )
        val index = TrackMatchKeys.buildLibraryIndex(library)

        val match =
            TrackMatchKeys.lookupLocalSong(
                index,
                TrackIdentity(
                    title = "Song Two",
                    artist = "Artist",
                    album = "Album",
                    durationMs = 200_000L,
                    trackNumber = 2,
                ),
            )
        assertNull(match)
    }

    @Test
    fun filterNotMatchingAlbums_deduplicatesCrossLingualAlbum() {
        val localAlbums =
            listOf(
                Album(
                    name = "Your Name",
                    artist = "RADWIMPS",
                    songCount = 10,
                ),
            )
        val catalogAlbums =
            listOf(
                CatalogAlbum(
                    id = "c1",
                    title = "君の名は。 (Your Name)",
                    artist = "RADWIMPS",
                    coverUrl = null,
                ),
                CatalogAlbum(
                    id = "c2",
                    title = "Different Album",
                    artist = "RADWIMPS",
                    coverUrl = null,
                ),
            )
        val filtered = catalogAlbums.filterNotMatchingAlbums(localAlbums)
        assertEquals(1, filtered.size)
        assertEquals("Different Album", filtered.first().title)
    }

    @Test
    fun deduplicateLocalOverRemote_suppressesRemoteWhenLocalExists() {
        val list =
            listOf(
                song(id = 1L, title = "Polaris", artist = "Parannoul", isRemote = false),
                song(id = 2L, title = "Polaris", artist = "Parannoul", isRemote = true),
                song(id = 3L, title = "Insomnia", artist = "Parannoul", isRemote = false),
            )
        val deduplicated = list.deduplicateLocalOverRemote()
        assertEquals(listOf(1L, 3L), deduplicated.map { it.id })
    }

    @Test
    fun deduplicateLocalOverRemote_keepsRemoteWhenNoLocalExists() {
        val list =
            listOf(
                song(id = 1L, title = "Polaris", artist = "Parannoul", isRemote = false),
                song(id = 2L, title = "Insomnia", artist = "Parannoul", isRemote = true),
            )
        val deduplicated = list.deduplicateLocalOverRemote()
        assertEquals(listOf(1L, 2L), deduplicated.map { it.id })
    }

    @Test
    fun deduplicateLocalOverRemote_suppressesRemoteAcrossBilingualOrTrackNumber() {
        val list =
            listOf(
                song(id = 10L, title = "북극성 (Polaris)", artist = "Parannoul", isRemote = false),
                song(id = 20L, title = "Polaris", artist = "Parannoul", isRemote = true),
            )
        val deduplicated = list.deduplicateLocalOverRemote()
        assertEquals(listOf(10L), deduplicated.map { it.id })
    }

    @Test
    fun deduplicateLocalOverRemote_deduplicatesRepeatedRemoteSongs() {
        val list =
            listOf(
                song(id = 1L, title = "Polaris", artist = "Parannoul", isRemote = true),
                song(id = 2L, title = "Polaris", artist = "Parannoul", isRemote = true),
            )
        val deduplicated = list.deduplicateLocalOverRemote()
        assertEquals(listOf(1L), deduplicated.map { it.id })
    }

    @Test
    fun lookupLocalSong_withArtistBucketsMatchesCrossScriptAndShortCircuitsMissingArtist() {
        val localTrack =
            Song(
                id = 10L,
                uriString = "file:///10",
                title = "夜に駆ける",
                artist = "YOASOBI",
                album = "THE BOOK",
                durationMs = 259_000L,
                trackNumber = 1,
            )
        val unrelatedTrack = song(id = 11L, title = "Creep", artist = "Radiohead")
        val library = listOf(localTrack, unrelatedTrack)
        val index = TrackMatchKeys.buildLibraryIndex(library)
        val songsByArtistKey = library.groupBy { MetadataSplitter.artistIdentityKey(it.artist) }

        val crossScriptMatch =
            TrackMatchKeys.lookupLocalSong(
                index = index,
                meta =
                    TrackIdentity(
                        title = "Into The Night",
                        artist = "YOASOBI",
                        album = "THE BOOK",
                        durationMs = 259_000L,
                        trackNumber = 1,
                    ),
                songsByArtistKey = songsByArtistKey,
            )
        assertEquals(10L, crossScriptMatch?.id)

        // When songsByArtistKey has no entries for the artist, lookup short-circuits without scanning index.values
        val missingArtistMatch =
            TrackMatchKeys.lookupLocalSong(
                index = index,
                meta =
                    TrackIdentity(
                        title = "Into The Night",
                        artist = "YOASOBI",
                        album = "THE BOOK",
                        durationMs = 259_000L,
                        trackNumber = 1,
                    ),
                songsByArtistKey = mapOf(MetadataSplitter.artistIdentityKey("Radiohead") to listOf(unrelatedTrack)),
            )
        assertNull(missingArtistMatch)
    }
}
