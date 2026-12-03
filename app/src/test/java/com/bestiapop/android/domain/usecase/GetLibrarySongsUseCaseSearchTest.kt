package com.bestiapop.android.domain.usecase

import com.bestiapop.android.data.model.Song
import com.bestiapop.android.ui.SortOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GetLibrarySongsUseCaseSearchTest {
    private val useCase = GetLibrarySongsUseCase()

    private fun song(
        id: Long,
        title: String,
        artist: String,
        album: String = "Album",
        genre: String = "Rock",
        year: Int = 0,
        lyrics: String? = null,
    ) = Song(
        id = id,
        uriString = "file:///$id",
        title = title,
        artist = artist,
        album = album,
        genre = genre,
        year = year,
        lyrics = lyrics,
    )

    @Test
    fun execute_decadeSearch_70s() {
        val songs =
            listOf(
                song(1, "Bohemian Rhapsody", "Queen", year = 1975),
                song(2, "Radio Ga Ga", "Queen", year = 1984),
                song(3, "Innuendo", "Queen", year = 1991),
            )

        val results70 = useCase.execute(songs, "70", SortOption.TITLE)
        assertEquals(listOf(1L), results70.map { it.id })

        val results80 = useCase.execute(songs, "los 80", SortOption.TITLE)
        assertEquals(listOf(2L), results80.map { it.id })
    }

    @Test
    fun execute_multiDecadeSearch_70y80() {
        val songs =
            listOf(
                song(1, "Song 70", "Artist A", year = 1978),
                song(2, "Song 80", "Artist B", year = 1985),
                song(3, "Song 90", "Artist C", year = 1995),
            )

        val results = useCase.execute(songs, "70 y 80", SortOption.TITLE)
        assertEquals(listOf(1L, 2L), results.map { it.id })
    }

    @Test
    fun execute_mixedQuery_artistAndDecade() {
        val songs =
            listOf(
                song(1, "Song 70", "Queen", year = 1975),
                song(2, "Song 80", "Queen", year = 1984),
                song(3, "Song 70 Other", "David Bowie", year = 1975),
            )

        val results = useCase.execute(songs, "queen 70s", SortOption.TITLE)
        assertEquals(listOf(1L), results.map { it.id })
    }

    @Test
    fun execute_bilingualGenreSearch() {
        val songs =
            listOf(
                song(1, "Symphony No. 5", "Beethoven", genre = "Classical"),
                song(2, "Around the World", "Daft Punk", genre = "Electronic"),
                song(3, "Main Theme", "John Williams", genre = "Soundtrack"),
            )

        val classicalResults = useCase.execute(songs, "musica clasica", SortOption.TITLE)
        assertEquals(listOf(1L), classicalResults.map { it.id })

        val electronicResults = useCase.execute(songs, "electronica", SortOption.TITLE)
        assertEquals(listOf(2L), electronicResults.map { it.id })

        val soundtrackResults = useCase.execute(songs, "banda sonora", SortOption.TITLE)
        assertEquals(listOf(3L), soundtrackResults.map { it.id })
    }

    @Test
    fun execute_phoneticTypoSearch() {
        val songs =
            listOf(
                song(1, "Sweet Child O' Mine", "Guns N' Roses"),
                song(2, "Another One Bites The Dust", "Queen"),
                song(3, "Back In Black", "AC/DC"),
            )

        val gunsResults = useCase.execute(songs, "gans an rous", SortOption.TITLE)
        assertEquals(listOf(1L), gunsResults.map { it.id })

        val queenResults = useCase.execute(songs, "kueen", SortOption.TITLE)
        assertEquals(listOf(2L), queenResults.map { it.id })
    }

    @Test
    fun execute_lyricsSearchFallback() {
        val songs =
            listOf(
                song(
                    id = 1,
                    title = "Track A",
                    artist = "Unknown",
                    lyrics = "Mama, just killed a man, put a gun against his head, pulled my trigger, now he's dead",
                ),
                song(
                    id = 2,
                    title = "Track B",
                    artist = "Unknown",
                    lyrics = "She's a killer queen, gunpowder, gelatin, dynamite with a laser beam",
                ),
            )

        val results = useCase.execute(songs, "mama just killed a man", SortOption.TITLE)
        assertEquals(listOf(1L), results.map { it.id })
    }

    @Test
    fun getOrBuildHaystack_reusesCachedHaystack_whenSameListReference() {
        val songs = listOf(song(1, "Track 1", "Artist 1"), song(2, "Track 2", "Artist 2"))
        val first = useCase.getOrBuildHaystack(songs)
        val second = useCase.getOrBuildHaystack(songs)
        org.junit.Assert.assertSame(first, second)
        assertEquals(2, first.size)
    }

    @Test
    fun getOrBuildHaystack_reusesPerSongEntries_whenListReferenceChanges() {
        val song1 = song(1, "Track 1", "Artist 1")
        val song2 = song(2, "Track 2", "Artist 2")
        val song3 = song(3, "Track 3", "Artist 3")

        val listA = listOf(song1, song2)
        val haystackA = useCase.getOrBuildHaystack(listA)

        val listB = listOf(song1, song2, song3)
        val haystackB = useCase.getOrBuildHaystack(listB)

        assertEquals(haystackA[1L], haystackB[1L])
        assertEquals(haystackA[2L], haystackB[2L])
        org.junit.Assert.assertNotNull(haystackB[3L])
        assertEquals(3, haystackB.size)
    }

    @Test
    fun execute_stopWordsAndConnectors_matchesCorrectly() {
        val songs =
            listOf(
                song(1, "Yellow", "Coldplay", album = "Parachutes"),
                song(2, "Help!", "Beatles", album = "Help!"),
                song(3, "Sweet Child O' Mine", "Guns N' Roses", album = "Appetite"),
            )

        val yellowByColdplay = useCase.execute(songs, "Yellow by Coldplay", SortOption.TITLE)
        assertEquals(listOf(1L), yellowByColdplay.map { it.id })

        val yellowDeColdplay = useCase.execute(songs, "Yellow de Coldplay", SortOption.TITLE)
        assertEquals(listOf(1L), yellowDeColdplay.map { it.id })

        val theBeatles = useCase.execute(songs, "The Beatles", SortOption.TITLE)
        assertEquals(listOf(2L), theBeatles.map { it.id })

        val gunsAndRoses = useCase.execute(songs, "Guns and Roses", SortOption.TITLE)
        assertEquals(listOf(3L), gunsAndRoses.map { it.id })
    }

    @Test
    fun execute_exactYearInTitleOrArtistWithNumbers_matches() {
        val songs =
            listOf(
                song(1, "1999", "Prince", year = 1982),
                song(2, "In Da Club", "50 Cent", year = 2003),
                song(3, "Summer of '69", "Bryan Adams", year = 1984),
            )

        val prince1999 = useCase.execute(songs, "Prince 1999", SortOption.TITLE)
        assertEquals(listOf(1L), prince1999.map { it.id })

        val fiftyCent = useCase.execute(songs, "50 Cent", SortOption.TITLE)
        assertEquals(listOf(2L), fiftyCent.map { it.id })
    }

    @Test
    fun clearCache_flushesCache() {
        val songs = listOf(song(1, "Track 1", "Artist 1"))
        val first = useCase.getOrBuildHaystack(songs)
        useCase.clearCache()
        val second = useCase.getOrBuildHaystack(songs)
        org.junit.Assert.assertNotSame(first, second)
        assertEquals(first[1L], second[1L])
    }

    @Test
    fun getOrBuildHaystack_updatesWhenSongMetadataChanges() {
        val initial = listOf(song(1, "Old Title", "Artist 1"))
        val first = useCase.getOrBuildHaystack(initial)
        assertTrue(first[1L]!!.contains("old title"))

        val updated = listOf(song(1, "New Title", "Artist 1"))
        val second = useCase.getOrBuildHaystack(updated)
        assertTrue(second[1L]!!.contains("new title"))
        assertFalse(second[1L]!!.contains("old title"))
    }

    @Test
    fun filterSongsWithRelevance_ranksExactTitleHigherThanSubstring() {
        val songs =
            listOf(
                song(1, "Time Warp", "Various Artists"),
                song(2, "WARP", "Tricot"),
                song(3, "Warping Dimensions", "Another Artist"),
            )
        val results = useCase.filterSongsWithRelevance(songs, "warp")
        assertEquals(2L, results.first().id)
        assertEquals("WARP", results.first().title)
    }

    @Test
    fun filterSongs_fuzzyTokenMatch_kinikotekoku() {
        val songs =
            listOf(
                song(1, "Landscape", "Kinokoteikoku"),
                song(2, "Yellow", "Coldplay"),
            )
        val results = useCase.filterSongsWithRelevance(songs, "kinikotekoku")
        assertEquals(listOf(1L), results.map { it.id })
    }

    @Test
    fun filterSongs_fuzzyTokenMatch_piggy() {
        val songs =
            listOf(
                song(1, "Peggy", "Orchards"),
                song(2, "Yellow", "Coldplay"),
            )
        val results = useCase.filterSongsWithRelevance(songs, "piggy")
        assertEquals(listOf(1L), results.map { it.id })
    }

    @Test
    fun filterSongs_decadeQuery_matchesSongsWithZeroYearWhenTitleContainsDecade() {
        val songs =
            listOf(
                song(1, "Grandes Exitos 80 y 90 En Inglés", "Varios", year = 0),
                song(2, "Random Song", "Other", year = 0),
            )
        val results = useCase.filterSongsWithRelevance(songs, "80 y 90")
        assertEquals(listOf(1L), results.map { it.id })
    }

    @Test
    fun filterSongs_mixedTextAndDecade_excludesZeroYearAndOutOfDecadeSongs() {
        val songs =
            listOf(
                song(1, "Radio Ga Ga", "Queen", genre = "Rock", year = 1984),
                song(2, "Modern Track", "Queen", genre = "Rock", year = 2020),
                song(3, "Untagged Track", "Queen", genre = "Rock", year = 0),
            )
        val results = useCase.filterSongsWithRelevance(songs, "queen rock 80s")
        assertEquals(listOf(1L), results.map { it.id })
    }
}
