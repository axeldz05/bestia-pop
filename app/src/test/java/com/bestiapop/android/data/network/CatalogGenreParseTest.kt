package com.bestiapop.android.data.network

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogGenreParseTest {
    @Test
    fun parseCatalogGenres_skipsAllIdAndBlankNames() {
        val data =
            JSONArray(
                """
                [
                  {"id": 0, "name": "All", "picture_xl": "", "picture_big": ""},
                  {"id": 132, "name": "Pop", "picture_xl": "https://xl", "picture_big": "https://big"},
                  {"id": 152, "name": "  ", "picture_xl": "", "picture_big": ""},
                  {"id": 113, "name": "Dance", "picture_xl": "", "picture_big": "https://big2"}
                ]
                """.trimIndent(),
            )
        val genres = MetadataFetcher.parseCatalogGenres(data)
        assertEquals(2, genres.size)
        assertEquals(132L, genres[0].id)
        assertEquals("Pop", genres[0].name)
        assertEquals("https://xl", genres[0].pictureUrl)
        assertEquals(113L, genres[1].id)
        assertEquals("Dance", genres[1].name)
        assertEquals("https://big2", genres[1].pictureUrl)
    }

    @Test
    fun parseCatalogGenres_nullOrEmpty_returnsEmpty() {
        assertTrue(MetadataFetcher.parseCatalogGenres(null).isEmpty())
        assertTrue(MetadataFetcher.parseCatalogGenres(JSONArray()).isEmpty())
    }

    @Test
    fun parseDeezerSearchTracks_chartShapedPayload() {
        val data =
            JSONArray(
                """
                [{
                  "id": "3135556",
                  "title": "Harder Better Faster Stronger",
                  "duration": 224,
                  "artist": {"name": "Daft Punk"},
                  "album": {"title": "Discovery", "cover_xl": "https://xl", "cover_big": ""}
                }]
                """.trimIndent(),
            )
        val tracks = MetadataFetcher.parseDeezerSearchTracks(data)
        assertEquals(1, tracks.size)
        assertEquals("Harder Better Faster Stronger", tracks[0].title)
        assertEquals("Daft Punk", tracks[0].artist)
        assertEquals("3135556", tracks[0].id)
    }

    @Test
    fun parseDeezerSearchTracks_deduplicatesDuplicateTrackIds() {
        val data =
            JSONArray(
                """
                [
                  {
                    "id": "4392902591",
                    "title": "Moonlight Shadow",
                    "duration": 200,
                    "artist": {"name": "A2O"},
                    "album": {"title": "Single", "cover_xl": "", "cover_big": ""}
                  },
                  {
                    "id": "4392902591",
                    "title": "Moonlight Shadow",
                    "duration": 200,
                    "artist": {"name": "A2O"},
                    "album": {"title": "Single", "cover_xl": "", "cover_big": ""}
                  },
                  {
                    "id": "999",
                    "title": "Other Track",
                    "duration": 180,
                    "artist": {"name": "Artist B"},
                    "album": {"title": "Album B", "cover_xl": "", "cover_big": ""}
                  }
                ]
                """.trimIndent(),
            )
        val tracks = MetadataFetcher.parseDeezerSearchTracks(data)
        assertEquals(listOf("4392902591", "999"), tracks.map { it.id })
    }

    @Test
    fun parseItunesSongResults_deduplicatesDuplicateTrackIds() {
        val results =
            JSONArray(
                """
                [
                  {"trackId": "101", "trackName": "Song A", "artistName": "Artist A", "collectionName": "Alb A"},
                  {"trackId": "101", "trackName": "Song A", "artistName": "Artist A", "collectionName": "Alb A"},
                  {"trackId": "102", "trackName": "Song B", "artistName": "Artist B", "collectionName": "Alb B"}
                ]
                """.trimIndent(),
            )
        val tracks = MetadataFetcher.parseItunesSongResults(results)
        assertEquals(listOf("101", "102"), tracks.map { it.id })
    }

    @Test
    fun parseDeezerAndItunesAlbums_deduplicatesDuplicateAlbumIds() {
        val deezerData =
            JSONArray(
                """
                [
                  {"id": 55, "title": "Alb 1", "artist": {"name": "Art 1"}, "nb_tracks": 10},
                  {"id": 55, "title": "Alb 1", "artist": {"name": "Art 1"}, "nb_tracks": 10},
                  {"id": 56, "title": "Alb 2", "artist": {"name": "Art 2"}, "nb_tracks": 8}
                ]
                """.trimIndent(),
            )
        assertEquals(listOf("55", "56"), MetadataFetcher.parseDeezerAlbums(deezerData).map { it.id })

        val itunesData =
            JSONArray(
                """
                [
                  {"collectionId": 77, "collectionName": "Alb 1", "artistName": "Art 1", "trackCount": 10},
                  {"collectionId": 77, "collectionName": "Alb 1", "artistName": "Art 1", "trackCount": 10},
                  {"collectionId": 78, "collectionName": "Alb 2", "artistName": "Art 2", "trackCount": 8}
                ]
                """.trimIndent(),
            )
        assertEquals(listOf("77", "78"), MetadataFetcher.parseItunesAlbums(itunesData).map { it.id })
    }
}
