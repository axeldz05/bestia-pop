package com.bestiapop.android.ui.state

import com.bestiapop.android.data.model.ActiveDownload
import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.service.ActiveDownloadsPersistence
import com.bestiapop.android.service.ProcessDownloadCoordinator
import com.bestiapop.android.service.ProcessDownloadRuntime
import com.bestiapop.android.testutil.FakeMusicRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class CatalogDownloadCoordinatorTest {
    private val localSong =
        Song(
            id = 1L,
            uriString = "file:///music/local.mp3",
            title = "Local Track",
            artist = "Artist A",
            album = "Album A",
            durationMs = 200_000L,
        )

    private fun candidate(
        artist: String,
        title: String,
        album: String = "Playlist",
    ) = CatalogTrackCandidate(
        identity = TrackIdentity(title = title, artist = artist, album = album, durationMs = 190_000L),
        candidates =
            listOf(
                OnlineCatalogTrack(
                    identity = TrackIdentity(title = title, artist = artist, album = album, durationMs = 190_000L),
                    id = "yt:$artist-$title",
                    audioUrl = "$artist $title",
                ),
            ),
    )

    @Test
    fun downloadSelectedCandidatesBatch_onStreamingPlaylist_clonesFirstAndDownloadsOnlyMissing() =
        runBlocking {
            val repo = RecordingRepo(initialSongs = listOf(localSong))
            val downloadedTitles = mutableListOf<String>()
            val attachedPlaylists = mutableListOf<Long>()
            val fixture = createCoordinator(repo, downloadedTitles, attachedPlaylists)
            try {
                fixture.processCoordinator.awaitHydrated()
                val collection =
                    CatalogCollectionUiState(
                        selectionKey = "playlist:dz_99#1",
                        title = "Stream Mix",
                        artist = "Curator",
                        kind = CatalogCollectionKind.PLAYLIST,
                        candidates =
                            listOf(
                                candidate("Artist A", "Local Track"),
                                candidate("Artist B", "Missing Track"),
                            ),
                    )

                fixture.coordinator.downloadSelectedCandidatesBatch(collection)
                withTimeout(5_000L) {
                    while (repo.playlistsFlow.value.isEmpty() || downloadedTitles.isEmpty()) {
                        kotlinx.coroutines.delay(10L)
                    }
                    fixture.runtime.awaitIdle()
                }

                assertEquals(1, repo.playlistsFlow.value.size)
                val clonedPlaylist = repo.playlistsFlow.value.single()
                val clonedId = clonedPlaylist.id
                assertEquals(listOf(1L), repo.linkedSongs[clonedId])
                assertEquals(listOf("Missing Track"), repo.pendingByPlaylist[clonedId]?.map { it.title })
                assertEquals(listOf("Missing Track"), downloadedTitles)
                assertEquals(listOf(clonedId), attachedPlaylists)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun downloadSelectedCandidatesBatch_whenPlaylistAlreadyCloned_reusesExistingWithoutDuplicating() =
        runBlocking {
            val repo = RecordingRepo(initialSongs = listOf(localSong))
            val existingId = repo.createPlaylist("Stream Mix", description = null, coverUri = null)
            repo.addSongToPlaylist(existingId, 1L)
            repo.addPlaylistPendingTracks(
                listOf(
                    PlaylistPendingTrack(
                        identity = TrackIdentity(title = "Missing Track", artist = "Artist B", album = "Playlist"),
                        playlistId = existingId,
                        position = 1,
                    ),
                ),
            )
            val downloadedTitles = mutableListOf<String>()
            val attachedPlaylists = mutableListOf<Long>()
            val fixture = createCoordinator(repo, downloadedTitles, attachedPlaylists)
            try {
                fixture.processCoordinator.awaitHydrated()
                val collection =
                    CatalogCollectionUiState(
                        selectionKey = "playlist:dz_99#2",
                        title = "Stream Mix",
                        kind = CatalogCollectionKind.PLAYLIST,
                        candidates =
                            listOf(
                                candidate("Artist A", "Local Track"),
                                candidate("Artist B", "Missing Track"),
                            ),
                    )

                fixture.coordinator.downloadSelectedCandidatesBatch(collection)
                withTimeout(5_000L) {
                    while (downloadedTitles.isEmpty()) {
                        kotlinx.coroutines.delay(10L)
                    }
                    fixture.runtime.awaitIdle()
                }

                assertEquals(1, repo.playlistsFlow.value.size)
                assertEquals(listOf(existingId), attachedPlaylists)
                assertEquals(listOf("Missing Track"), downloadedTitles)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun downloadMissingAlbumTracks_enqueuesLocalRemotesAndMissingCandidatesTogether() =
        runBlocking {
            val remoteSavedSong =
                Song(
                    id = 2L,
                    uriString = "remote://yt/saved",
                    title = "Saved Remote Song",
                    artist = "Artist C",
                    album = "Album C",
                    durationMs = 180_000L,
                )
            val repo = RecordingRepo(initialSongs = listOf(localSong, remoteSavedSong))
            val downloadedTitles = mutableListOf<String>()
            val fixture = createCoordinator(repo, downloadedTitles, mutableListOf())
            try {
                fixture.processCoordinator.awaitHydrated()
                fixture.coordinator.downloadMissingAlbumTracks(
                    localRemoteSongs = listOf(remoteSavedSong),
                    candidates = listOf(candidate("Artist C", "Missing Catalog Song", album = "Album C")),
                )

                withTimeout(5_000L) {
                    while (downloadedTitles.size < 2) {
                        kotlinx.coroutines.delay(10L)
                    }
                    fixture.runtime.awaitIdle()
                }

                assertTrue(downloadedTitles.contains("Saved Remote Song"))
                assertTrue(downloadedTitles.contains("Missing Catalog Song"))
                assertEquals(0, repo.playlistsFlow.value.size)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun downloadFromUrl_directAudioLink_resolvesIdentityAndDownloads() =
        runBlocking {
            val repo = RecordingRepo(initialSongs = emptyList())
            val downloadedTitles = Collections.synchronizedList(mutableListOf<String>())
            val attachedPlaylists = Collections.synchronizedList(mutableListOf<Long>())
            val fixture = createCoordinator(repo, downloadedTitles, attachedPlaylists)
            try {
                fixture.coordinator.downloadFromUrl("https://example.com/music/Daft%20Punk%20-%20Aerodynamic.mp3")

                withTimeout(5_000L) {
                    while (downloadedTitles.isEmpty()) {
                        kotlinx.coroutines.delay(10L)
                    }
                    fixture.runtime.awaitIdle()
                }

                assertTrue(downloadedTitles.isNotEmpty())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun downloadFromUrl_playlistUrl_delegatesToInspectCallback() =
        runBlocking {
            val repo = RecordingRepo(initialSongs = emptyList())
            val downloadedTitles = Collections.synchronizedList(mutableListOf<String>())
            val attachedPlaylists = Collections.synchronizedList(mutableListOf<Long>())
            val inspectedUrls = Collections.synchronizedList(mutableListOf<String>())
            val fixture = createCoordinator(repo, downloadedTitles, attachedPlaylists, onInspectPlaylistUrl = inspectedUrls::add)
            try {
                val url = "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"
                fixture.coordinator.downloadFromUrl(url)

                withTimeout(5_000L) {
                    while (inspectedUrls.isEmpty()) {
                        kotlinx.coroutines.delay(10L)
                    }
                }

                assertEquals(listOf(url), inspectedUrls.toList())
                assertTrue(downloadedTitles.isEmpty())
            } finally {
                fixture.close()
            }
        }

    private fun createCoordinator(
        repo: RecordingRepo,
        downloadedTitles: MutableList<String>,
        attachedPlaylists: MutableList<Long>,
        onInspectPlaylistUrl: (String) -> Unit = {},
    ): TestFixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val persistence =
            object : ActiveDownloadsPersistence {
                private var rows: List<ActiveDownload> = emptyList()

                override suspend fun load(): List<ActiveDownload> = rows

                override suspend fun save(downloads: List<ActiveDownload>) {
                    rows = downloads
                }
            }
        val nextSongId = AtomicInteger(500)
        val processCoordinator =
            ProcessDownloadCoordinator(
                scope = scope,
                persistence = persistence,
                onPlaylistTargetCompleted = { target, _ ->
                    attachedPlaylists.add(target.playlistId)
                },
            )
        val runtime =
            ProcessDownloadRuntime(
                scope = scope,
                processDownloads = processCoordinator,
                dependencies =
                    ProcessDownloadRuntime.Dependencies(
                        findSong = { _, _ -> null },
                        download = { track, _, _ ->
                            synchronized(downloadedTitles) {
                                downloadedTitles.add(track.title)
                            }
                            Result.success(
                                Song(
                                    id = nextSongId.incrementAndGet().toLong(),
                                    uriString = "file:///music/${track.title}.mp3",
                                    title = track.title,
                                    artist = track.artist,
                                    album = track.album,
                                ),
                            )
                        },
                        isMetered = { false },
                        downloadOnMeteredNetwork = { true },
                        acquireExecutionLease = { AutoCloseable {} },
                    ),
            )
        val coordinator =
            CatalogDownloadCoordinator(
                scope = scope,
                processDownloadRuntime = runtime,
                repository = repo,
                toast = {},
                toastDownloadsQueued = { _, _ -> },
                toastSongAlreadyInLibrary = {},
                playOnlineCatalogTrackAsStream = { _, _ -> },
                playSong = {},
                rematchDiscover = {},
                launchCycleYouTubeMatch = { _, _, _, _ -> },
                onInspectPlaylistUrl = onInspectPlaylistUrl,
            )
        return TestFixture(scope, processCoordinator, runtime, coordinator)
    }

    private data class TestFixture(
        val scope: CoroutineScope,
        val processCoordinator: ProcessDownloadCoordinator,
        val runtime: ProcessDownloadRuntime,
        val coordinator: CatalogDownloadCoordinator,
    ) {
        fun close() {
            scope.cancel()
        }
    }

    private class RecordingRepo(
        initialSongs: List<Song>,
    ) : FakeMusicRepository() {
        private var nextPlaylistId = 10L
        override val allSongsFlow = MutableStateFlow(initialSongs)
        override val playlistsFlow = MutableStateFlow<List<Playlist>>(emptyList())
        val linkedSongs = mutableMapOf<Long, MutableList<Long>>()
        val pendingByPlaylist = mutableMapOf<Long, MutableList<PlaylistPendingTrack>>()

        override suspend fun createPlaylist(
            name: String,
            description: String?,
            coverUri: String?,
        ): Long {
            val id = nextPlaylistId++
            playlistsFlow.value =
                playlistsFlow.value + Playlist(id = id, name = name, description = description, coverUri = coverUri)
            return id
        }

        override suspend fun addSongToPlaylist(
            playlistId: Long,
            songId: Long,
        ) {
            linkedSongs.getOrPut(playlistId) { mutableListOf() }.add(songId)
        }

        override suspend fun getPlaylistSongsOrdered(playlistId: Long): List<Song> {
            val ids = linkedSongs[playlistId].orEmpty()
            return ids.mapNotNull { id -> allSongsFlow.value.firstOrNull { it.id == id } }
        }

        override suspend fun addPlaylistPendingTracks(tracks: List<PlaylistPendingTrack>) {
            for (t in tracks) {
                pendingByPlaylist.getOrPut(t.playlistId) { mutableListOf() }.add(t)
            }
        }

        override suspend fun getPlaylistPendingTracks(playlistId: Long): List<PlaylistPendingTrack> =
            pendingByPlaylist[playlistId].orEmpty()
    }
}
