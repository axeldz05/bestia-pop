package com.bestiapop.android.data.network

import com.bestiapop.android.testutil.MediumTest
import com.bestiapop.android.testutil.MockWebServerRule
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Category(MediumTest::class)
class MetadataFetcherIntegrationTest {
    @get:Rule
    val server = MockWebServerRule()

    @Before
    fun setUp() {
        val localBaseUrl = server.url("/").toString()
        MetadataFetcher.configureForTest(
            http =
                OkHttpClient
                    .Builder()
                    .callTimeout(1, TimeUnit.SECONDS)
                    .build(),
            endpoints =
                MetadataFetcherEndpoints(
                    deezerBaseUrl = localBaseUrl,
                    itunesBaseUrl = localBaseUrl,
                    lyricsBaseUrl = localBaseUrl,
                ),
        )
    }

    @After
    fun tearDown() {
        MetadataFetcher.resetTestOverrides()
    }

    @Test
    fun searchTrack_returnsCatalogIdentityAndEncodedTrackNumber() =
        runBlocking {
            enqueueJson(
                """
            {
              "data": [{
                "id": 101,
                "title": "Track A",
                "duration": 215,
                "track_position": 7,
                "disk_number": 2,
                "artist": {"name": "Artist A"},
                "album": {
                  "title": "Album A",
                  "cover_xl": "https://fixtures.invalid/cover-a.jpg",
                  "release_date": "2025-04-03"
                }
              }]
            }
            """,
            )

            val tracks = MetadataFetcher.searchOnlineCatalog("  anonymous song  ", limit = 8)

            assertEquals(1, tracks.size)
            with(tracks.single()) {
                assertEquals("101", id)
                assertEquals("Track A", title)
                assertEquals("Artist A", artist)
                assertEquals("Album A", album)
                assertEquals(2007, trackNumber)
                assertEquals(2025, year)
                assertEquals("Artist A Track A", audioUrl)
            }
            with(server.takeRequest()) {
                assertEquals("/search", requestUrl?.encodedPath)
                assertEquals("anonymous song", requestUrl?.queryParameter("q"))
                assertEquals("8", requestUrl?.queryParameter("limit"))
                assertEquals("0", requestUrl?.queryParameter("index"))
                assertEquals("Mozilla/5.0", getHeader("User-Agent"))
            }
        }

    @Test
    fun searchTrack_emptyOrHttpErrorOnLaterPage_returnsEmpty() =
        runBlocking {
            enqueueJson("""{"data":[]}""")
            assertTrue(MetadataFetcher.searchOnlineCatalog("missing", index = 25).isEmpty())

            server.enqueue(MockResponse().setResponseCode(500))
            assertTrue(MetadataFetcher.searchOnlineCatalog("broken", index = 25).isEmpty())

            assertEquals("missing", server.takeRequest().requestUrl?.queryParameter("q"))
            assertEquals("broken", server.takeRequest().requestUrl?.queryParameter("q"))
        }

    @Test
    fun searchAlbum_returnsDisplayableAlbum() =
        runBlocking {
            enqueueJson(
                """
            {
              "data": [{
                "id": 202,
                "title": "Album B",
                "artist": {"name": "Artist B"},
                "cover_big": "https://fixtures.invalid/album-b.jpg",
                "nb_tracks": 9
              }]
            }
            """,
            )

            val albums = MetadataFetcher.searchAlbums("album query")

            assertEquals(1, albums.size)
            with(albums.single()) {
                assertEquals("202", id)
                assertEquals("Album B", title)
                assertEquals("Artist B", artist)
                assertEquals(9, trackCount)
            }
            assertEquals("/search/album", server.takeRequest().requestUrl?.encodedPath)
        }

    @Test
    fun searchPlaylist_returnsDisplayablePlaylist() =
        runBlocking {
            enqueueJson(
                """
            {
              "data": [{
                "id": 303,
                "title": "Playlist C",
                "user": {"name": "Curator C"},
                "picture_xl": "https://fixtures.invalid/playlist-c.jpg",
                "nb_tracks": 12
              }]
            }
            """,
            )

            val playlists = MetadataFetcher.searchPlaylists("playlist query")

            assertEquals(1, playlists.size)
            with(playlists.single()) {
                assertEquals("303", id)
                assertEquals("Playlist C", title)
                assertEquals("Curator C", creator)
                assertEquals(12, trackCount)
            }
            assertEquals("/search/playlist", server.takeRequest().requestUrl?.encodedPath)
        }

    @Test
    fun searchIdentifyFallbacks_queriesItunesJpAndMusicBrainz() =
        runBlocking {
            val local = server.url("/").toString().trimEnd('/')
            val http =
                OkHttpClient
                    .Builder()
                    .callTimeout(1, TimeUnit.SECONDS)
                    .build()
            MusicBrainzClient.configureForTest(
                http = http,
                endpoints =
                    MusicBrainzEndpoints(
                        apiBaseUrl = "$local/ws/2",
                        coverArtBaseUrl = local,
                    ),
                minIntervalMs = 0L,
            )
            YouTubeExtractor.configureForTest(
                http,
                YouTubeEndpoints(webBaseUrl = "$local/", googleApiBaseUrl = "$local/"),
            )
            try {
                enqueueJson("""{"results":[]}""")
                enqueueJson(
                    """
                {"results":[{
                  "trackName":"Yodaka",
                  "artistName":"Kinoko Teikoku",
                  "collectionName":"eureka",
                  "trackTimeMillis":313827,
                  "trackId":"99"
                }]}
                """,
                )
                enqueueJson("""{"recordings":[]}""")
                enqueueJson("""{}""")
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html")
                        .setBody("<html></html>"),
                )

                val tracks = MetadataFetcher.searchIdentifyFallbacks("Yodaka", durationMs = 313_861L)
                assertTrue(tracks.any { it.title.contains("Yodaka") && it.artist.contains("Kinoko") })

                val requests = List(5) { server.takeRequest() }
                assertTrue(
                    requests.any { it.requestUrl?.queryParameter("country") == "JP" },
                )
                val mb = requests.first { it.requestUrl?.encodedPath?.contains("recording") == true }
                assertTrue(mb.getHeader("User-Agent").orEmpty().contains("BestiaPop"))
                assertTrue(
                    mb.requestUrl
                        ?.queryParameter("query")
                        .orEmpty()
                        .contains("Yodaka"),
                )
            } finally {
                MusicBrainzClient.resetTestOverrides()
                YouTubeExtractor.resetTestOverrides()
            }
        }

    @Test
    fun albumAndPlaylistHttpErrors_returnEmpty() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setResponseCode(500))

            assertTrue(MetadataFetcher.searchAlbums("unavailable album").isEmpty())
            assertTrue(MetadataFetcher.searchPlaylists("unavailable playlist").isEmpty())

            assertEquals("/search/album", server.takeRequest().requestUrl?.encodedPath)
            assertEquals("/search", server.takeRequest().requestUrl?.encodedPath)
            assertEquals("/search/playlist", server.takeRequest().requestUrl?.encodedPath)
        }

    @Test
    fun genresAndGlobalChart_useBrowseEndpoints() =
        runBlocking {
            enqueueJson(
                """
            {
              "data": [{
                "id": 404,
                "name": "Genre D",
                "picture_big": "https://fixtures.invalid/genre-d.jpg"
              }]
            }
            """,
            )
            enqueueJson(
                """
            {
              "data": [{
                "id": 405,
                "title": "Chart Track",
                "duration": 180,
                "artist": {"name": "Chart Artist"},
                "album": {"title": "Chart Album"}
              }]
            }
            """,
            )

            val genres = MetadataFetcher.listGenres()
            val chart = MetadataFetcher.fetchChartTracks(limit = 6)

            assertEquals("Genre D", genres.single().name)
            assertEquals("Chart Track", chart.single().title)
            assertEquals("/genre", server.takeRequest().requestUrl?.encodedPath)
            with(server.takeRequest()) {
                assertEquals("/chart/0/tracks", requestUrl?.encodedPath)
                assertEquals("6", requestUrl?.queryParameter("limit"))
            }
        }

    @Test
    fun genresAndGlobalChart_httpErrorsReturnEmpty() =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(500))
            server.enqueue(MockResponse().setResponseCode(500))

            assertTrue(MetadataFetcher.listGenres().isEmpty())
            assertTrue(MetadataFetcher.fetchChartTracks().isEmpty())

            assertEquals("/genre", server.takeRequest().requestUrl?.encodedPath)
            assertEquals("/chart/0/tracks", server.takeRequest().requestUrl?.encodedPath)
        }

    @Test
    fun genreChartEmpty_fallsBackToGenreSearch() =
        runBlocking {
            enqueueJson("""{"data":[]}""")
            enqueueJson(
                """
            {
              "data": [{
                "id": 505,
                "title": "Genre Track",
                "artist": {"name": "Genre Artist"},
                "album": {"title": "Genre Album"}
              }]
            }
            """,
            )

            val tracks =
                MetadataFetcher.searchTracksByGenre(
                    genreId = 88,
                    genreName = "Genre E",
                    limit = 4,
                )

            assertEquals("Genre Track", tracks.single().title)
            assertEquals("/chart/88/tracks", server.takeRequest().requestUrl?.encodedPath)
            with(server.takeRequest()) {
                assertEquals("/search", requestUrl?.encodedPath)
                assertEquals("genre:\"Genre E\"", requestUrl?.queryParameter("q"))
                assertEquals("4", requestUrl?.queryParameter("limit"))
            }
        }

    @Test
    fun fetchAlbumTrackCandidates_cachesInMemoryAndReusesOnSecondCall() =
        runBlocking {
            enqueueJson("""{"data":[{"id":555,"name":"Cached Artist"}]}""")
            enqueueJson(
                """
            {
              "id": 999,
              "title": "Cached Album",
              "tracks": {
                "data": [{
                  "id": 1001,
                  "title": "Track 1",
                  "artist": {"name": "Cached Artist"},
                  "duration": 200,
                  "track_position": 1
                }]
              }
            }
            """,
            )

            val firstCall =
                MetadataFetcher.fetchAlbumTrackCandidates(
                    albumId = "999",
                    albumTitle = "Cached Album",
                    artistName = "Cached Artist",
                    albumCoverUrl = "https://fixtures.invalid/cached.jpg",
                )
            assertEquals(1, firstCall.size)
            assertEquals("Track 1", firstCall.first().title)
            val requestsAfterFirst = server.server.requestCount
            assertTrue(requestsAfterFirst > 0)

            // Direct cache check
            val directCacheById = MetadataFetcher.getCachedAlbumTrackCandidates(albumId = "999")
            assertEquals(1, directCacheById?.size)
            assertEquals("Track 1", directCacheById?.first()?.title)

            val directCacheByName =
                MetadataFetcher.getCachedAlbumTrackCandidates(
                    albumTitle = "Cached Album",
                    artistName = "Cached Artist",
                )
            assertEquals(1, directCacheByName?.size)
            assertEquals("Track 1", directCacheByName?.first()?.title)

            // Second call with same albumId or title/artist should return cached without network request
            val secondCall =
                MetadataFetcher.fetchAlbumTrackCandidates(
                    albumId = "999",
                    albumTitle = "Cached Album",
                    artistName = "Cached Artist",
                    albumCoverUrl = "https://fixtures.invalid/cached.jpg",
                )
            assertEquals(1, secondCall.size)
            assertEquals("Track 1", secondCall.first().title)
            assertEquals(requestsAfterFirst, server.server.requestCount)

            // Querying by name should also hit the same cache without making requests
            val nameCall =
                MetadataFetcher.fetchAlbumTrackCandidates(
                    albumId = "",
                    albumTitle = "Cached Album",
                    artistName = "Cached Artist",
                    albumCoverUrl = null,
                )
            assertEquals(1, nameCall.size)
            assertEquals("Track 1", nameCall.first().title)
            assertEquals(requestsAfterFirst, server.server.requestCount)

            // clearCaches should flush the cache
            MetadataFetcher.clearCaches()
            val afterClear = MetadataFetcher.getCachedAlbumTrackCandidates(albumId = "999")
            assertEquals(null, afterClear)
        }

    @Test
    fun fetchPlaylistTrackCandidates_paginatesDeezerPlaylistBeyond50() =
        runBlocking {
            fun trackArrayJson(
                startIndex: Int,
                count: Int,
            ): String =
                (startIndex until startIndex + count).joinToString(",") { i ->
                    """
                    {
                      "id": $i,
                      "title": "Song $i",
                      "duration": 180,
                      "artist": {"name": "Artist $i"},
                      "album": {"title": "Album $i"}
                    }
                    """.trimIndent()
                }

            enqueueJson("""{"data":[${trackArrayJson(1, 60)}],"next":"/playlist/777/tracks?limit=100&index=60"}""")
            enqueueJson("""{"data":[${trackArrayJson(61, 15)}]}""")

            val candidates = MetadataFetcher.fetchPlaylistTrackCandidates("777", "Big Playlist")

            assertEquals(75, candidates.size)
            assertEquals("Song 1", candidates.first().title)
            assertEquals("Song 75", candidates.last().title)
            val firstReq = server.takeRequest()
            assertEquals("/playlist/777/tracks", firstReq.requestUrl?.encodedPath)
            assertEquals("100", firstReq.requestUrl?.queryParameter("limit"))
            val secondReq = server.takeRequest()
            assertEquals("60", secondReq.requestUrl?.queryParameter("index"))
        }

    @Test
    fun fetchArtistDiscography_singleFlightDeduplicatesConcurrentCalls_andCachesSingles() =
        runBlocking {
            val local = server.url("/").toString().trimEnd('/')
            YouTubeExtractor.configureForTest(
                OkHttpClient
                    .Builder()
                    .callTimeout(1, TimeUnit.SECONDS)
                    .build(),
                YouTubeEndpoints(webBaseUrl = "$local/", googleApiBaseUrl = "$local/"),
            )
            val artistSearchCount = AtomicInteger(0)
            val albumsCount = AtomicInteger(0)
            val topCount = AtomicInteger(0)
            server.server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.requestUrl?.encodedPath.orEmpty()
                        val body =
                            when {
                                path.startsWith("/search/artist") -> {
                                    artistSearchCount.incrementAndGet()
                                    """{"data":[{"id":888,"name":"Solo Artist"}]}"""
                                }

                                path == "/artist/888/albums" -> {
                                    albumsCount.incrementAndGet()
                                    Thread.sleep(80L)
                                    """{"data":[{"id":10,"title":"Lonely Single","record_type":"single","nb_tracks":1}]}"""
                                }

                                path == "/artist/888/top" -> {
                                    topCount.incrementAndGet()
                                    """{"data":[]}"""
                                }

                                path == "/search" -> {
                                    """{"data":[]}"""
                                }

                                else -> {
                                    """{"data":[]}"""
                                }
                            }
                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody(body)
                    }
                }

            try {
                val results =
                    listOf(
                        async { MetadataFetcher.fetchArtistDiscography("Solo Artist") },
                        async { MetadataFetcher.fetchArtistDiscography("solo artist") },
                    ).awaitAll()

                assertEquals(1, artistSearchCount.get())
                assertEquals(1, albumsCount.get())
                assertEquals(1, topCount.get())
                assertEquals(1, results[0].singlesAndEps.size)
                assertEquals(1, results[1].singlesAndEps.size)
                assertNotNull(MetadataFetcher.getCachedArtistDiscography("Solo Artist"))
            } finally {
                YouTubeExtractor.resetTestOverrides()
            }
        }

    @Test
    fun getJson_retriesHttp429WithoutFailing() =
        runBlocking {
            server.enqueue(
                MockResponse()
                    .setResponseCode(429)
                    .setHeader("Retry-After", "0"),
            )
            enqueueJson("""{"ok":true}""")

            val url = server.url("/rate-limited").toString()
            val json = MetadataFetcher.getJson(url)

            assertNotNull(json)
            assertTrue(json!!.optBoolean("ok"))
            assertEquals(2, server.server.requestCount)
        }

    @Test
    fun fetchFullTrackMetadata_skipsItunesAndCachesWhenDeezerComplete() =
        runBlocking {
            enqueueJson(
                """
                {
                  "data": [{
                    "id": 202,
                    "title": "Complete Song",
                    "duration": 210,
                    "track_position": 3,
                    "artist": {"name": "Artist X"},
                    "album": {"title": "Real Album", "cover_big": "https://cdn.invalid/cover.jpg"}
                  }]
                }
                """,
            )

            val first = MetadataFetcher.fetchFullTrackMetadata("Artist X", "Complete Song")
            val second = MetadataFetcher.fetchFullTrackMetadata("Artist X", "Complete Song")

            assertNotNull(first)
            assertEquals("Real Album", first?.album)
            assertEquals(3, first?.trackNumber)
            assertEquals(first, second)
            // Only 1 Deezer request — iTunes skipped and repeat call hits cache
            assertEquals(1, server.server.requestCount)
        }

    @Test
    fun fetchAlbumTrackCandidates_skipsItunesWhenDeezerMatchesExpectedTrackCount() =
        runBlocking {
            enqueueJson("""{"data":[{"id":777,"name":"Band Y"}]}""")
            enqueueJson(
                """
                {
                  "id": 888,
                  "title": "Full Album",
                  "nb_tracks": 1,
                  "tracks": {
                    "data": [{
                      "id": 3001,
                      "title": "Only Track",
                      "artist": {"name": "Band Y"},
                      "duration": 240,
                      "track_position": 1
                    }]
                  }
                }
                """,
            )

            val tracks =
                MetadataFetcher.fetchAlbumTrackCandidates(
                    albumId = "888",
                    albumTitle = "Full Album",
                    artistName = "Band Y",
                    albumCoverUrl = "https://cdn.invalid/album.jpg",
                )

            assertEquals(1, tracks.size)
            assertEquals(2, server.server.requestCount)
        }

    @Test
    fun coverHelpers_prefer500pxDeezerTracksAnd400pxItunes() {
        assertEquals(
            "https://cdn.invalid/500.jpg",
            MetadataFetcher.pickTrackCoverUrl(null, "https://cdn.invalid/500.jpg", "https://cdn.invalid/1000.jpg"),
        )
        assertEquals(
            "https://cdn.invalid/1000.jpg",
            MetadataFetcher.pickCoverUrl("https://cdn.invalid/1000.jpg", "https://cdn.invalid/500.jpg"),
        )
        assertEquals(
            "https://cdn.invalid/400x400bb.jpg",
            MetadataFetcher.normalizeItunesArtwork("https://cdn.invalid/100x100bb.jpg"),
        )
    }

    private fun enqueueJson(body: String) {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body.trimIndent()),
        )
    }
}
