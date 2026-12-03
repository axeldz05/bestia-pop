package com.bestiapop.android.data.repository

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.model.DownloadConflictPolicy
import com.bestiapop.android.data.model.DownloadPhase
import com.bestiapop.android.data.model.DuplicateSongException
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.isLocalArtworkUri
import com.bestiapop.android.data.network.YouTubeExtractResult
import com.bestiapop.android.data.network.YouTubeStreamResult
import com.bestiapop.android.data.stream.BestiaPopMediaCache
import com.bestiapop.android.data.stream.StreamResolver
import com.bestiapop.android.testutil.MediumTest
import com.bestiapop.android.testutil.MockWebServerRule
import com.bestiapop.android.testutil.RoomTestDatabaseRule
import com.bestiapop.android.testutil.TemporaryMusicFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@Category(MediumTest::class)
class MusicRepositoryDownloadIntegrationTest {
    @get:Rule
    val database = RoomTestDatabaseRule()

    @Before
    @After
    fun resetYouTubeClientCooldowns() {
        com.bestiapop.android.data.network.YouTubeExtractor
            .resetClientCooldowns()
    }

    @get:Rule
    val server = MockWebServerRule()

    @get:Rule
    val files = TemporaryMusicFiles()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun truncatedBody_exhaustsRetries_withoutPublishingFileOrSong() =
        runTest {
            repeat(5) {
                server.enqueue(truncatedResponse(bytes = byteArrayOf(1, 2), declaredLength = 8))
            }
            val repository = repository(resolver(server.url("/truncated.m4a").toString()))

            expectFailure {
                repository.downloadAndSaveOnlineTrack(track(title = "Truncated"))
            }

            assertTrue(database.musicDao.getAllSongs().isEmpty())
            assertTrue(
                files.root
                    .listFiles()
                    .orEmpty()
                    .isEmpty(),
            )
            repeat(5) { assertNotNull(server.takeRequest()) }
        }

    @Test
    fun partialRetry_with206_appendsExactlyOnce() =
        runTest {
            val prefix = byteArrayOf(1, 2, 3)
            val suffix = byteArrayOf(4, 5, 6, 7, 8)
            server.enqueue(truncatedResponse(prefix, declaredLength = 8))
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 3-7/8")
                    .setBody(Buffer().write(suffix)),
            )
            val repository = repository(resolver(server.url("/resume.m4a").toString()))

            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Resume"))

            assertArrayEquals(prefix + suffix, java.io.File(saved.uriString).readBytes())
            assertEquals(null, server.takeRequest().getHeader("Range"))
            assertEquals("bytes=3-", server.takeRequest().getHeader("Range"))
            assertEquals(
                saved.id,
                database.musicDao
                    .getAllSongs()
                    .single()
                    .id,
            )
        }

    @Test
    fun partialRetry_whenServerReturns200_restartsFromZero() =
        runTest {
            val partial = byteArrayOf(9, 9, 9)
            val complete = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            server.enqueue(truncatedResponse(partial, declaredLength = complete.size.toLong()))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(complete)))
            val repository = repository(resolver(server.url("/restart.m4a").toString()))

            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Restart"))

            assertArrayEquals(complete, java.io.File(saved.uriString).readBytes())
            server.takeRequest()
            assertEquals("bytes=${partial.size}-", server.takeRequest().getHeader("Range"))
        }

    @Test
    fun googlevideoFirstRequest_sendsPartialChunksNotWholeFile() =
        runTest {
            val capturedRanges = mutableListOf<String?>()
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-6/8")
                    .setBody("1234567"),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 7-7/8")
                    .setBody("8"),
            )
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val original = chain.request()
                        capturedRanges += original.header("Range")
                        chain.proceed(
                            original.newBuilder().url(server.url("/gv.m4a")).build(),
                        )
                    }.build()
            val googlevideoUrl =
                "https://rr1---sn-uxaxjxougv-x1xl7.googlevideo.com/videoplayback?clen=8"
            val repository =
                repository(
                    resolver(googlevideoUrl),
                    downloadCallFactory = client,
                )

            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Bounded"))

            assertEquals("12345678", java.io.File(saved.uriString).readText())
            assertEquals(listOf("bytes=0-6", "bytes=7-7"), capturedRanges)
        }

    @Test
    fun forbiddenAndGone_forceFreshResolve_andRestartWithoutRange() =
        runTest {
            for (code in listOf(403, 410)) {
                val calls = AtomicInteger()
                val expired = server.url("/expired-$code.m4a").toString()
                val fresh = server.url("/fresh-$code.m4a").toString()
                server.enqueue(MockResponse().setResponseCode(code))
                server.enqueue(MockResponse().setResponseCode(200).setBody("fresh-$code"))
                val repository = repository(resolver(listOf(expired, fresh), calls))

                val saved = repository.downloadAndSaveOnlineTrack(track(title = "Refresh $code"))

                assertEquals("fresh-$code", java.io.File(saved.uriString).readText())
                assertEquals(2, calls.get())
                val expiredRequest = server.takeRequest()
                val freshRequest = server.takeRequest()
                assertEquals("/expired-$code.m4a", expiredRequest.path)
                assertEquals("/fresh-$code.m4a", freshRequest.path)
                assertEquals(null, freshRequest.getHeader("Range"))
            }
        }

    @Test
    fun cancellationDuringRetry_deletesPartialAndPropagatesCancellation() =
        runTest {
            server.enqueue(truncatedResponse(byteArrayOf(1, 2, 3), declaredLength = 8))
            val repository =
                repository(
                    streamResolver = resolver(server.url("/cancel.m4a").toString()),
                    retryDelay = { throw CancellationException("cancel test") },
                )

            try {
                repository.downloadAndSaveOnlineTrack(track(title = "Cancelled"))
                fail("Expected cancellation")
            } catch (_: CancellationException) {
                // Expected: callers own cancellation state.
            }

            assertTrue(database.musicDao.getAllSongs().isEmpty())
            assertTrue(
                files.root
                    .listFiles()
                    .orEmpty()
                    .isEmpty(),
            )
        }

    @Test
    fun cancellationWhileHttpIsBlocked_cancelsCallWithoutPublishingAnything() =
        runTest {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val repository = repository(resolver(server.url("/blocked.m4a").toString()))
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    repository.downloadAndSaveOnlineTrack(track(title = "Blocked"))
                }
            server.takeRequest(timeoutMs = 5_000L)

            job.cancelAndJoin()

            assertTrue(job.isCancelled)
            assertTrue(database.musicDao.getAllSongs().isEmpty())
            assertTrue(
                files.root
                    .listFiles()
                    .orEmpty()
                    .isEmpty(),
            )
        }

    @Test
    fun duplicateConflict_preservesExisting_thenOverwriteAndSaveAsApplyChosenPolicy() =
        runTest {
            val existingFile = files.create("existing.m4a", "old".toByteArray())
            val existingId =
                database.musicDao.insertSong(
                    Song(
                        uriString = existingFile.absolutePath,
                        title = "Conflict",
                        artist = "Artist",
                        album = "Old Album",
                        lyrics = "existing lyrics",
                        lastPlayedAt = 44L,
                    ),
                )
            val repository = repository(resolver(server.url("/conflict.m4a").toString()))
            val requested = track(title = "Conflict")

            try {
                repository.downloadAndSaveOnlineTrack(requested)
                fail("Expected duplicate conflict")
            } catch (conflict: DuplicateSongException) {
                assertEquals(existingId, conflict.existing.id)
                assertEquals("Conflict", conflict.track.title)
            }
            assertEquals("old", existingFile.readText())
            assertEquals(1, database.musicDao.getAllSongs().size)

            server.enqueue(MockResponse().setResponseCode(200).setBody("overwrite"))
            val overwritten =
                repository.downloadAndSaveOnlineTrack(
                    requested,
                    conflictPolicy = DownloadConflictPolicy.Overwrite(existingId),
                )
            assertEquals(existingId, overwritten.id)
            assertEquals("existing lyrics", overwritten.lyrics)
            assertEquals(44L, overwritten.lastPlayedAt)
            assertEquals("overwrite", java.io.File(overwritten.uriString).readText())
            assertEquals(1, database.musicDao.getAllSongs().size)

            server.enqueue(MockResponse().setResponseCode(200).setBody("save-as"))
            val savedAs =
                repository.downloadAndSaveOnlineTrack(
                    requested,
                    conflictPolicy = DownloadConflictPolicy.SaveAs("Conflict copy"),
                )
            assertEquals("Conflict copy", savedAs.title)
            assertEquals(2, database.musicDao.getAllSongs().size)
            assertEquals("save-as", java.io.File(savedAs.uriString).readText())
        }

    @Test
    fun overwriteFailure_preservesOriginalFileOnDisk() =
        runTest {
            val existingFile = files.create("preserve_me.m4a", "original-content".toByteArray())
            val existingId =
                database.musicDao.insertSong(
                    Song(
                        uriString = existingFile.absolutePath,
                        title = "Preserve",
                        artist = "Artist",
                        album = "Original Album",
                    ),
                )
            val repository = repository(resolver(server.url("/fail.m4a").toString()))
            val requested = track(title = "Preserve")

            server.enqueue(MockResponse().setResponseCode(500))
            try {
                repository.downloadAndSaveOnlineTrack(
                    requested,
                    conflictPolicy = DownloadConflictPolicy.Overwrite(existingId),
                )
                fail("Expected IOException on 500 failure")
            } catch (_: IOException) {
            }

            assertTrue(existingFile.exists())
            assertEquals("original-content", existingFile.readText())
            val dbSong = database.musicDao.getSongById(existingId)
            assertEquals("Preserve", dbSong?.title)
            assertEquals("Original Album", dbSong?.album)
        }

    @Test
    fun successfulDownload_publishesCompleteBytesAndPersistsTrackMetadata() =
        runTest {
            val bytes = "complete audio".toByteArray()
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(bytes)))
            val phases = mutableListOf<DownloadPhase>()
            val repository = repository(resolver(server.url("/success.m4a").toString()))
            val requested = track(title = "Success", trackNumber = 7)

            val saved = repository.downloadAndSaveOnlineTrack(requested, phases::add)

            val persisted = database.musicDao.getSongById(saved.id)
            assertArrayEquals(bytes, java.io.File(saved.uriString).readBytes())
            assertEquals("Success", persisted?.title)
            assertEquals("Artist", persisted?.artist)
            assertEquals("Studio Album", persisted?.album)
            assertEquals(7, persisted?.trackNumber)
            assertEquals(210_000L, persisted?.durationMs)
            assertTrue(phases.first() is DownloadPhase.Searching)
            assertTrue(phases.last() is DownloadPhase.Completed)
        }

    @Test
    fun downloadTrack_remapsPlaylistAndDeletesDuplicateRemoteSong() =
        runTest {
            val remoteId =
                database.musicDao.insertSong(
                    Song(
                        uriString = "remote://catalog/abc/1/xyz",
                        title = "Remote Track",
                        artist = "Artist",
                        album = "Studio Album",
                    ),
                )
            val playlistId =
                database.musicDao.insertPlaylist(
                    com.bestiapop.android.data.db
                        .PlaylistEntity(name = "My Playlist"),
                )
            database.musicDao.addSongToPlaylist(
                com.bestiapop.android.data.db.PlaylistSongCrossRef(
                    playlistId = playlistId,
                    songId = remoteId,
                    position = 0,
                ),
            )

            val repository = repository(resolver(server.url("/stream.m4a").toString()))
            server.enqueue(MockResponse().setResponseCode(200).setBody("downloaded audio"))

            // Use SaveAs to bypass initial in-place overwrite and trigger post-insert remote reconciliation
            val requested = track(title = "Unrelated Download Name")
            val saved =
                repository.downloadAndSaveOnlineTrack(
                    requested,
                    conflictPolicy = DownloadConflictPolicy.SaveAs("Remote Track"),
                )

            assertTrue(saved.id > 0L)
            assertNotEquals(remoteId, saved.id)
            assertNull(database.musicDao.getSongById(remoteId))
            val playlistSongs = database.musicDao.getPlaylistSongsOrdered(playlistId)
            assertEquals(listOf(saved.id), playlistSongs.map { it.id })
        }

    @Test
    fun downloadTrack_cleansTitleBeforeFetchingFullMetadata() =
        runTest {
            var queriedTitle: String? = null
            val mockMetadata =
                object : RepositoryMetadataSource by NoNetworkRepositoryMetadata {
                    override suspend fun fetchFullTrackMetadata(
                        artist: String,
                        title: String,
                    ): TrackIdentity {
                        queriedTitle = title
                        return TrackIdentity(
                            title = title,
                            artist = artist,
                            album = "In Rainbows",
                            artworkUri = "https://catalog.com/in_rainbows.jpg",
                        )
                    }
                }

            val repository =
                repository(
                    streamResolver = resolver(server.url("/stream.m4a").toString()),
                    metadataSource = mockMetadata,
                )
            server.enqueue(MockResponse().setResponseCode(200).setBody("downloaded audio"))

            val requested =
                track(title = "Reckoner (Official Music Video)").copy(
                    identity =
                        TrackIdentity(
                            title = "Reckoner (Official Music Video)",
                            artist = "Radiohead",
                            album = "Unknown Album",
                            artworkUri = "https://i.ytimg.com/vi/abc/hqdefault.jpg",
                        ),
                )

            val saved = repository.downloadAndSaveOnlineTrack(requested)

            assertEquals("Reckoner", queriedTitle)
            assertEquals("In Rainbows", saved.album)
            assertTrue(isLocalArtworkUri(saved.artworkUri))
        }

    @Test
    fun downloadTrack_adoptsLocalAlbumArtwork_whenTrackArtworkIsYouTube() =
        runTest {
            database.musicDao.insertSong(
                Song(
                    uriString = "file:///existing.mp3",
                    title = "Airbag",
                    artist = "Radiohead",
                    album = "OK Computer",
                    artworkUri = "file:///storage/ok_computer_local.jpg",
                ),
            )

            val repository = repository(resolver(server.url("/stream.m4a").toString()))
            server.enqueue(MockResponse().setResponseCode(200).setBody("downloaded audio"))

            val requested =
                track(title = "Paranoid Android").copy(
                    identity =
                        TrackIdentity(
                            title = "Paranoid Android",
                            artist = "Radiohead",
                            album = "OK Computer",
                            artworkUri = "https://i.ytimg.com/vi/yt123/hqdefault.jpg",
                        ),
                )

            val saved = repository.downloadAndSaveOnlineTrack(requested)

            assertEquals("file:///storage/ok_computer_local.jpg", saved.artworkUri)
        }

    @Test
    fun downloadTrack_adoptsRemoteAlbumArtwork_whenTrackArtworkIsYouTubeAndNoLocalArt() =
        runTest {
            val mockMetadata =
                object : RepositoryMetadataSource by NoNetworkRepositoryMetadata {
                    override suspend fun fetchAlbumArtUrl(
                        artist: String,
                        titleOrAlbum: String,
                    ): String = "https://catalog.com/the_bends_cover.jpg"
                }

            val repository =
                repository(
                    streamResolver = resolver(server.url("/stream.m4a").toString()),
                    metadataSource = mockMetadata,
                )
            server.enqueue(MockResponse().setResponseCode(200).setBody("downloaded audio"))

            val requested =
                track(title = "High and Dry").copy(
                    identity =
                        TrackIdentity(
                            title = "High and Dry",
                            artist = "Radiohead",
                            album = "The Bends",
                            artworkUri = "https://i.ytimg.com/vi/yt456/hqdefault.jpg",
                        ),
                )

            val saved = repository.downloadAndSaveOnlineTrack(requested)

            assertEquals("The Bends", saved.album)
            assertTrue(isLocalArtworkUri(saved.artworkUri))
        }

    @Test
    fun downloadTrack_doesNotAdoptArtworkFromDifferentArtistWithSameAlbumName() =
        runTest {
            database.musicDao.insertSong(
                Song(
                    uriString = "file:///blink.mp3",
                    title = "All The Small Things",
                    artist = "Blink-182",
                    album = "Greatest Hits",
                    artworkUri = "file:///storage/blink.jpg",
                ),
            )

            val repository = repository(resolver(server.url("/stream.m4a").toString()))
            server.enqueue(MockResponse().setResponseCode(200).setBody("downloaded audio"))

            val requested =
                track(title = "Bohemian Rhapsody").copy(
                    identity =
                        TrackIdentity(
                            title = "Bohemian Rhapsody",
                            artist = "Queen",
                            album = "Greatest Hits",
                            artworkUri = "https://i.ytimg.com/vi/queen/hqdefault.jpg",
                        ),
                )

            val saved = repository.downloadAndSaveOnlineTrack(requested)

            // Must NOT adopt Blink-182's artwork
            org.junit.Assert.assertNotEquals("file:///storage/blink.jpg", saved.artworkUri)
        }

    @Test
    fun downloadTrack_genericAlbumDoesNotAdoptArtworkFromOtherGenericSongs() =
        runTest {
            database.musicDao.insertSong(
                Song(
                    uriString = "file:///other.mp3",
                    title = "Song A",
                    artist = "Other Artist",
                    album = "Unknown Album",
                    artworkUri = "file:///storage/other.jpg",
                ),
            )

            val repository = repository(resolver(server.url("/stream.m4a").toString()))
            server.enqueue(MockResponse().setResponseCode(200).setBody("downloaded audio"))

            val requested =
                track(title = "Song B").copy(
                    identity =
                        TrackIdentity(
                            title = "Song B",
                            artist = "Indie",
                            album = "Unknown Album",
                            artworkUri = "https://i.ytimg.com/vi/indie/hqdefault.jpg",
                        ),
                )

            val saved = repository.downloadAndSaveOnlineTrack(requested)

            // Must NOT adopt Other Artist's artwork
            org.junit.Assert.assertNotEquals("file:///storage/other.jpg", saved.artworkUri)
        }

    @Test
    fun downloadTrack_albumArtworkUrlLookupUsesCleanedTitleFallback() =
        runTest {
            var queriedTitleOrAlbum: String? = null
            val mockMetadata =
                object : RepositoryMetadataSource by NoNetworkRepositoryMetadata {
                    override suspend fun fetchFullTrackMetadata(
                        artist: String,
                        title: String,
                    ): TrackIdentity? = null

                    override suspend fun fetchAlbumArtUrl(
                        artist: String,
                        titleOrAlbum: String,
                    ): String {
                        queriedTitleOrAlbum = titleOrAlbum
                        return "https://catalog.com/creep_art.jpg"
                    }
                }

            val repository =
                repository(
                    streamResolver = resolver(server.url("/stream.m4a").toString()),
                    metadataSource = mockMetadata,
                )
            server.enqueue(MockResponse().setResponseCode(200).setBody("downloaded audio"))

            val requested =
                track(title = "Creep (Official Music Video)").copy(
                    identity =
                        TrackIdentity(
                            title = "Creep (Official Music Video)",
                            artist = "Radiohead",
                            album = "Unknown Album",
                            artworkUri = "https://i.ytimg.com/vi/creep/hqdefault.jpg",
                        ),
                )

            repository.downloadAndSaveOnlineTrack(requested)

            assertEquals("Creep", queriedTitleOrAlbum)
        }

    @Test
    fun cachedPrefixFromDifferentItag_isNotSplicedIntoDownload() =
        runTest {
            val oldStreamUrl = "https://rr1.googlevideo.com/videoplayback?itag=140&clen=10"
            val newStreamUrl = server.url("/videoplayback?itag=251&clen=12").toString()
            val oldBytes = "OLD_ITAG14".toByteArray()
            val newBytes = "NEW_ITAG_251".toByteArray()
            BestiaPopMediaCache.writeChunkToCache(
                context = context,
                videoId = "shared-vid-cache-test",
                position = 0L,
                bytes = oldBytes,
                offset = 0,
                length = oldBytes.size,
                streamUrl = oldStreamUrl,
            )

            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(newBytes)))
            val customResolver =
                StreamResolver(
                    extract = {
                        YouTubeExtractResult.Success(
                            YouTubeStreamResult(
                                identity = TrackIdentity(title = ""),
                                videoId = "shared-vid-cache-test",
                                audioUrl = newStreamUrl,
                                userAgent = "BestiaPop-Test",
                            ),
                        )
                    },
                )
            val repository = repository(customResolver)

            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Variant Isolation"))

            assertArrayEquals(newBytes, java.io.File(saved.uriString).readBytes())
        }

    @Test
    fun partialRetry_mismatchedContentRangeStart_discardsAndRetriesFromZero() =
        runTest {
            val stalePrefix = byteArrayOf(1, 2, 3)
            val complete = "clean-full-audio".toByteArray()
            server.enqueue(truncatedResponse(stalePrefix, declaredLength = complete.size.toLong()))
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 99-110/200")
                    .setBody("wrong-offset"),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(complete)))
            val repository = repository(resolver(server.url("/mismatch-range.m4a").toString()))

            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Range Mismatch"))

            assertArrayEquals(complete, java.io.File(saved.uriString).readBytes())
            assertEquals(null, server.takeRequest().getHeader("Range"))
            assertEquals("bytes=3-", server.takeRequest().getHeader("Range"))
            assertEquals(null, server.takeRequest().getHeader("Range"))
        }

    @Test
    fun htmlErrorResponse_isRejectedWithoutSavingCorruptAudio() =
        runTest {
            repeat(5) {
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody("<html><body>Error page</body></html>"),
                )
            }
            val repository = repository(resolver(server.url("/html-error.m4a").toString()))

            expectFailure {
                repository.downloadAndSaveOnlineTrack(track(title = "Html Error"))
            }

            assertTrue(database.musicDao.getAllSongs().isEmpty())
            assertTrue(
                files.root
                    .listFiles()
                    .orEmpty()
                    .isEmpty(),
            )
        }

    @Test
    fun shortTrackUnder200Kb_withValidContentRangeTotal_succeedsWithoutFalseIncompleteError() =
        runTest {
            val shortAudio = ByteArray(80 * 1024) { 3 }
            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-${shortAudio.size - 1}/${shortAudio.size}")
                    .setHeader("Content-Length", "-1")
                    .setBody(Buffer().write(shortAudio)),
            )
            val repository = repository(resolver(server.url("/short-interlude.m4a").toString()))

            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Short Interlude"))

            assertTrue(java.io.File(saved.uriString).exists())
            assertEquals(shortAudio.size.toLong(), java.io.File(saved.uriString).length())
        }

    @Test
    fun forbiddenRetry_switchesFormatToWebm_andPublishesWebmExtensionInsteadOfM4a() =
        runTest {
            val webmPayload = ByteArray(256 * 1024) { 9 }
            server.enqueue(MockResponse().setResponseCode(403))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", webmPayload.size)
                    .setBody(Buffer().write(webmPayload)),
            )
            val repository =
                repository(
                    resolver(
                        listOf(
                            server.url("/expired-audio?mime=audio%2Fmp4").toString(),
                            server.url("/fresh-audio?mime=audio%2Fwebm").toString(),
                        ),
                    ),
                )

            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Format Switch"))

            assertTrue("Expected .webm file, got ${saved.uriString}", saved.uriString.endsWith(".webm"))
            assertTrue(java.io.File(saved.uriString).exists())
        }

    @Test
    fun overwrite_whenExistingIsMediaStoreInBestiaPopAndSavedHasSameBasename_preservesPublishedFile() =
        runTest {
            val freshPayload = ByteArray(256 * 1024) { 11 }
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", freshPayload.size)
                    .setBody(Buffer().write(freshPayload)),
            )
            val managedDir = java.io.File(files.root, "Music/BestiaPop").apply { mkdirs() }
            val managedStore = TemporaryRepositoryFileStore(managedDir)
            val existingId =
                database.musicDao.insertSong(
                    com.bestiapop.android.data.model.Song(
                        uriString = "content://media/external/audio/media/42",
                        title = "Same Target",
                        artist = "Artist",
                        album = "Studio Album",
                        durationMs = 210_000L,
                        folderPath = "/storage/emulated/0/Music/BestiaPop/Artist_Same Target.m4a",
                    ),
                )
            val repository =
                MusicRepository(
                    context = context,
                    database = database.database,
                    streamResolver = resolver(server.url("/same-target.m4a").toString()),
                    audioStore = managedStore,
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )

            val updated =
                repository.downloadAndSaveOnlineTrack(
                    track(title = "Same Target"),
                    conflictPolicy =
                        com.bestiapop.android.data.model.DownloadConflictPolicy
                            .Overwrite(existingId),
                )

            val savedFile = java.io.File(updated.uriString)
            assertTrue("Overwritten file must stay intact on disk", savedFile.isFile && savedFile.length() == freshPayload.size.toLong())
        }

    @Test
    fun downloadAfterPlayback_reusesCachedStreamAndCachedPrefixWithoutReExtracting() =
        runTest {
            val extractCalls = AtomicInteger()
            val fullAudio = ByteArray(256 * 1024) { 7 }
            val prefixBytes = fullAudio.copyOfRange(0, 128 * 1024)
            val suffixBytes = fullAudio.copyOfRange(128 * 1024, fullAudio.size)
            val streamUrl = server.url("/videoplayback?itag=140&clen=${fullAudio.size}").toString()

            val sharedResolver =
                StreamResolver(
                    extract = {
                        extractCalls.incrementAndGet()
                        YouTubeExtractResult.Success(
                            YouTubeStreamResult(
                                identity = TrackIdentity(title = "Streamed First", artist = "Artist"),
                                videoId = "reuse-vid-1",
                                audioUrl = streamUrl,
                                userAgent = "BestiaPop-Test",
                            ),
                        )
                    },
                )

            val remoteItem =
                com.bestiapop.android.data.model.PlayableItem.remoteFrom(
                    identity = TrackIdentity(title = "Streamed First", artist = "Artist"),
                    youtubeQueryOrId = "Artist Streamed First",
                )
            sharedResolver.resolveForPlayback(remoteItem, maxCachedAgeMs = StreamResolver.DEFAULT_TTL_MS).getOrThrow()
            BestiaPopMediaCache.writeChunkToCache(
                context = context,
                videoId = "reuse-vid-1",
                position = 0L,
                bytes = prefixBytes,
                offset = 0,
                length = prefixBytes.size,
                streamUrl = streamUrl,
            )

            server.enqueue(
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes ${prefixBytes.size}-${fullAudio.size - 1}/${fullAudio.size}")
                    .setBody(Buffer().write(suffixBytes)),
            )

            val repository = repository(sharedResolver)
            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Streamed First").copy(id = "Artist Streamed First"))

            assertEquals(1, extractCalls.get())
            assertArrayEquals(fullAudio, java.io.File(saved.uriString).readBytes())
            val req = server.takeRequest()
            assertEquals("bytes=${prefixBytes.size}-", req.getHeader("Range"))
        }

    @Test
    fun directAudioTrack_downloadsDirectlyWithoutYouTubeExtraction_andPreservesSlashesAndExtension() =
        runTest {
            val payload = ByteArray(1024) { (it % 127).toByte() }
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", payload.size.toLong())
                    .setBody(Buffer().write(payload)),
            )
            val extractCalls = AtomicInteger(0)
            val repository = repository(resolver("https://yt.invalid/ignored", extractCalls))
            val directTrack =
                OnlineCatalogTrack(
                    identity =
                        TrackIdentity(
                            title = "50/50",
                            artist = "AC/DC",
                            album = "Single",
                        ),
                    id = server.url("/audio/song.mp3?token=abc").toString(),
                    provider = "Direct",
                    audioUrl = server.url("/audio/song.mp3?token=abc").toString(),
                )

            val saved = repository.downloadAndSaveOnlineTrack(directTrack)

            assertEquals(0, extractCalls.get())
            assertTrue(saved.uriString.endsWith("/AC_DC_50_50.mp3"))
            assertArrayEquals(payload, java.io.File(saved.uriString).readBytes())
        }

    @Test
    fun overwriteTarget_syncsNormalizedRelations() =
        runTest {
            val existingFile = files.create("OldArtist_Song.m4a", byteArrayOf(1, 2, 3, 4))
            val existingId =
                database.musicDao.insertSong(
                    Song(
                        uriString = existingFile.absolutePath,
                        title = "Song",
                        artist = "OldArtist",
                        album = "Album",
                        genre = "Rock",
                        durationMs = 120_000L,
                        folderPath = files.root.absolutePath,
                        dateAdded = 1000L,
                    ),
                )
            val payload = ByteArray(512) { 7 }
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Length", payload.size.toLong())
                    .setBody(Buffer().write(payload)),
            )
            val repository = repository(resolver(server.url("/audio.m4a").toString()))
            val updatedTrack =
                OnlineCatalogTrack(
                    identity =
                        TrackIdentity(
                            title = "Song",
                            artist = "NewArtist",
                            album = "Album",
                        ),
                    id = "vid-overwrite",
                    provider = "YouTube",
                )

            val saved =
                repository.downloadAndSaveOnlineTrack(
                    updatedTrack,
                    conflictPolicy = DownloadConflictPolicy.Overwrite(existingId),
                )

            assertEquals(existingId, saved.id)
            assertEquals("NewArtist", saved.artist)
            val artistSongs = database.musicDao.getSongsForArtistNormalized("newartist")
            assertEquals(listOf(existingId), artistSongs.map { it.id })
        }

    @Test
    fun cachedFullBodyWithoutClen_accepts416WhenContentRangeMatchesDownloadedBytes() =
        runTest {
            val fullAudio = ByteArray(205_000) { (it % 251).toByte() }
            val videoId = "vid-416-complete"
            val streamUrl = server.url("/complete.m4a?itag=140").toString()
            BestiaPopMediaCache.writeChunkToCache(
                context = context,
                videoId = videoId,
                position = 0L,
                bytes = fullAudio,
                offset = 0,
                length = fullAudio.size,
                streamUrl = streamUrl,
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(416)
                    .setHeader("Content-Range", "bytes */${fullAudio.size}"),
            )
            val resolver416 =
                StreamResolver(
                    extract = {
                        YouTubeExtractResult.Success(
                            YouTubeStreamResult(
                                identity = TrackIdentity(title = "Complete 416"),
                                videoId = videoId,
                                audioUrl = streamUrl,
                                userAgent = "BestiaPop-Test",
                            ),
                        )
                    },
                )
            val repository = repository(resolver416)

            val saved = repository.downloadAndSaveOnlineTrack(track(title = "Complete 416"))

            assertArrayEquals(fullAudio, java.io.File(saved.uriString).readBytes())
        }

    @Test
    fun forbiddenWithNullRefresh_breaksRetryLoopImmediatelyWithoutRetryingDeadUrl() =
        runTest {
            val resolveCalls = AtomicInteger()
            val expired = server.url("/dead-403.m4a").toString()
            server.enqueue(MockResponse().setResponseCode(403))
            server.enqueue(MockResponse().setResponseCode(200).setBody("should never be requested"))
            val failingRefreshResolver =
                StreamResolver(
                    extract = {
                        val attempt = resolveCalls.incrementAndGet()
                        if (attempt == 1) {
                            YouTubeExtractResult.Success(
                                YouTubeStreamResult(
                                    identity = TrackIdentity(title = "Dead 403"),
                                    videoId = "vid-dead-403",
                                    audioUrl = expired,
                                    userAgent = "BestiaPop-Test",
                                ),
                            )
                        } else {
                            YouTubeExtractResult.Error("refresh unavailable")
                        }
                    },
                )
            val repository = repository(failingRefreshResolver)

            expectFailure {
                repository.downloadAndSaveOnlineTrack(track(title = "Dead 403"))
            }

            assertEquals(2, resolveCalls.get())
            assertEquals(1, server.server.requestCount)
        }

    private fun repository(
        streamResolver: StreamResolver,
        retryDelay: suspend (Long) -> Unit = {},
        downloadCallFactory: OkHttpClient = OkHttpClient(),
        metadataSource: RepositoryMetadataSource = NoNetworkRepositoryMetadata,
    ) = MusicRepository(
        context = context,
        database = database.database,
        streamResolver = streamResolver,
        audioStore = TemporaryRepositoryFileStore(files.root),
        downloadCallFactory = downloadCallFactory,
        metadataSource = metadataSource,
        downloadRetryDelay = retryDelay,
    )

    private fun resolver(
        url: String,
        calls: AtomicInteger = AtomicInteger(),
    ): StreamResolver = resolver(listOf(url), calls)

    private fun resolver(
        urls: List<String>,
        calls: AtomicInteger = AtomicInteger(),
    ): StreamResolver {
        var index = 0
        return StreamResolver(
            extract = {
                calls.incrementAndGet()
                val url = urls[index.coerceAtMost(urls.lastIndex)]
                index++
                YouTubeExtractResult.Success(
                    YouTubeStreamResult(
                        identity = TrackIdentity(title = ""),
                        videoId = "video-$index",
                        audioUrl = url,
                        userAgent = "BestiaPop-Test",
                    ),
                )
            },
        )
    }

    private fun track(
        title: String,
        trackNumber: Int = 0,
    ): OnlineCatalogTrack =
        OnlineCatalogTrack(
            identity =
                TrackIdentity(
                    title = title,
                    artist = "Artist",
                    album = "Studio Album",
                    artworkUri = "https://images.invalid/art.jpg",
                    durationMs = 210_000L,
                    trackNumber = trackNumber,
                ),
            id = "catalog-$title",
            provider = "Test",
        )

    private fun truncatedResponse(
        bytes: ByteArray,
        declaredLength: Long,
    ): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setBody(Buffer().write(bytes))
            .setHeader("Content-Length", declaredLength)
            .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)

    private suspend fun expectFailure(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected download failure")
        } catch (_: java.io.IOException) {
            // Expected.
        }
    }
}
