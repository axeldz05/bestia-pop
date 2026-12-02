package com.bestiapop.android.domain.usecase

import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.testutil.FakeMusicRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClonePlaylistUseCaseTest {
    private val localSong =
        Song(
            id = 5L,
            uriString = "file:///music/local.mp3",
            title = "Around The World",
            artist = "Daft Punk",
            album = "Homework",
            durationMs = 240_000L,
        )

    private fun candidate(
        artist: String,
        title: String,
        album: String = "Playlist",
    ) = CatalogTrackCandidate(
        identity = TrackIdentity(title = title, artist = artist, album = album, durationMs = 200_000L),
        candidates =
            listOf(
                OnlineCatalogTrack(
                    identity = TrackIdentity(title = title, artist = artist, album = album, durationMs = 200_000L),
                    id = "$artist-$title",
                    audioUrl = "$artist $title",
                ),
            ),
    )

    @Test
    fun cloneOrReuseCandidates_createsClonedPlaylistWithLocalAndPendingTracks() =
        runBlocking {
            val repo = CloneTrackingFakeRepo(initialSongs = listOf(localSong))
            val useCase = ClonePlaylistUseCase(repo)

            val outcome =
                useCase.cloneOrReuseCandidates(
                    name = "French House Classics",
                    candidates =
                        listOf(
                            candidate("Daft Punk", "Around The World"),
                            candidate("Justice", "Genesis"),
                        ),
                    coverUri = "https://example.com/playlist.jpg",
                )

            assertNotNull(outcome)
            assertFalse(outcome!!.alreadyExisted)
            assertEquals(1, outcome.matchedLocalCount)
            assertEquals(1, outcome.pendingCount)
            assertEquals(1, repo.playlistsFlow.value.size)
            assertEquals(listOf(5L), repo.linkedSongs[outcome.playlistId])
            assertEquals(listOf("Genesis"), repo.pendingByPlaylist[outcome.playlistId]?.map { it.title })
        }

    @Test
    fun cloneOrReuseCandidates_whenAlreadyCloned_reusesExistingPlaylistWithoutDuplicating() =
        runBlocking {
            val repo = CloneTrackingFakeRepo(initialSongs = listOf(localSong))
            val useCase = ClonePlaylistUseCase(repo)
            val candidates =
                listOf(
                    candidate("Daft Punk", "Around The World"),
                    candidate("Justice", "Genesis"),
                )

            val first = useCase.cloneOrReuseCandidates(name = "French House", candidates = candidates)!!
            val second = useCase.cloneOrReuseCandidates(name = "  french house ", candidates = candidates)!!

            assertFalse(first.alreadyExisted)
            assertTrue(second.alreadyExisted)
            assertEquals(first.playlistId, second.playlistId)
            assertEquals(1, repo.playlistsFlow.value.size)
            assertEquals(1, second.matchedLocalCount)
            assertEquals(1, second.pendingCount)
        }

    @Test
    fun cloneOrReuseCandidates_whenExistingPlaylistWasEmpty_hydratesMissingTracks() =
        runBlocking {
            val repo = CloneTrackingFakeRepo(initialSongs = listOf(localSong))
            val existingId = repo.createPlaylist("Empty Legacy Clone", description = null, coverUri = null)
            val useCase = ClonePlaylistUseCase(repo)

            val outcome =
                useCase.cloneOrReuseCandidates(
                    name = "Empty Legacy Clone",
                    candidates =
                        listOf(
                            candidate("Daft Punk", "Around The World"),
                            candidate("Modjo", "Lady"),
                        ),
                )

            assertNotNull(outcome)
            assertTrue(outcome!!.alreadyExisted)
            assertEquals(existingId, outcome.playlistId)
            assertEquals(1, outcome.matchedLocalCount)
            assertEquals(1, outcome.pendingCount)
            assertEquals(listOf(5L), repo.linkedSongs[existingId])
            assertEquals(listOf("Lady"), repo.pendingByPlaylist[existingId]?.map { it.title })
        }

    @Test
    fun cloneOrReusePlayables_withMergeMissingItems_appendsNewItemsWithoutDuplicatingExisting() =
        runBlocking {
            val repo = CloneTrackingFakeRepo(initialSongs = listOf(localSong))
            val useCase = ClonePlaylistUseCase(repo)
            val secondLocal =
                Song(
                    id = 6L,
                    uriString = "file:///music/second.mp3",
                    title = "Digital Love",
                    artist = "Daft Punk",
                    album = "Discovery",
                    durationMs = 298_000L,
                )
            repo.allSongsFlow.value = listOf(localSong, secondLocal)

            val first =
                useCase.cloneOrReusePlayables(
                    name = "Recomendaciones para ti",
                    items =
                        listOf(
                            PlayableItem.Local(localSong),
                            PlayableItem.Remote(identity = TrackIdentity(title = "Genesis", artist = "Justice")),
                        ),
                    mergeMissingItems = true,
                )!!

            val refreshed =
                useCase.cloneOrReusePlayables(
                    name = "Recomendaciones para ti",
                    items =
                        listOf(
                            PlayableItem.Local(localSong),
                            PlayableItem.Local(secondLocal),
                            PlayableItem.Remote(identity = TrackIdentity(title = "Genesis", artist = "Justice")),
                            PlayableItem.Remote(identity = TrackIdentity(title = "Phantom", artist = "Justice")),
                        ),
                    mergeMissingItems = true,
                )!!

            assertTrue(refreshed.alreadyExisted)
            assertEquals(first.playlistId, refreshed.playlistId)
            assertEquals(listOf(5L, 6L), repo.linkedSongs[refreshed.playlistId])
            assertEquals(listOf("Genesis", "Phantom"), repo.pendingByPlaylist[refreshed.playlistId]?.map { it.title })
        }

    @Test
    fun cloneOrReusePlayables_mergeMissingItems_avoidsPendingPositionCollisionAfterDeletion() =
        runBlocking {
            val repo = CloneTrackingFakeRepo(initialSongs = listOf(localSong))
            val useCase = ClonePlaylistUseCase(repo)
            val created =
                useCase.cloneOrReusePlayables(
                    name = "Mix",
                    items =
                        listOf(
                            PlayableItem.Local(localSong),
                            PlayableItem.Remote(identity = TrackIdentity(title = "Pending 1", artist = "Artist")),
                        ),
                    mergeMissingItems = true,
                )!!
            // Simulate pending track sitting at position 3 while localSongs only has 1 item
            repo.pendingByPlaylist[created.playlistId] =
                mutableListOf(
                    PlaylistPendingTrack(
                        id = 1L,
                        playlistId = created.playlistId,
                        identity = TrackIdentity(title = "Pending 1", artist = "Artist"),
                        position = 3,
                    ),
                )

            useCase.cloneOrReusePlayables(
                name = "Mix",
                items =
                    listOf(
                        PlayableItem.Local(localSong),
                        PlayableItem.Remote(identity = TrackIdentity(title = "Pending 1", artist = "Artist")),
                        PlayableItem.Remote(identity = TrackIdentity(title = "Pending 2", artist = "Artist")),
                    ),
                mergeMissingItems = true,
            )!!

            val positions = repo.pendingByPlaylist[created.playlistId]?.map { it.position }.orEmpty()
            assertEquals(listOf(3, 4), positions)
        }

    private class CloneTrackingFakeRepo(
        initialSongs: List<Song> = emptyList(),
    ) : FakeMusicRepository() {
        private var nextId = 100L
        override val allSongsFlow = MutableStateFlow(initialSongs)
        override val playlistsFlow = MutableStateFlow<List<Playlist>>(emptyList())
        val linkedSongs = mutableMapOf<Long, MutableList<Long>>()
        val pendingByPlaylist = mutableMapOf<Long, MutableList<PlaylistPendingTrack>>()

        override suspend fun createPlaylist(
            name: String,
            description: String?,
            coverUri: String?,
        ): Long {
            val id = nextId++
            playlistsFlow.value =
                playlistsFlow.value +
                Playlist(
                    id = id,
                    name = name,
                    description = description,
                    coverUri = coverUri,
                )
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
            for (track in tracks) {
                pendingByPlaylist.getOrPut(track.playlistId) { mutableListOf() }.add(track)
            }
        }

        override suspend fun getPlaylistPendingTracks(playlistId: Long): List<PlaylistPendingTrack> =
            pendingByPlaylist[playlistId].orEmpty()
    }
}
