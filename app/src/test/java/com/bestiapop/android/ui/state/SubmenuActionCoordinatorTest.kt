package com.bestiapop.android.ui.state

import com.bestiapop.android.data.model.Album
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.preferences.SubmenuSwipeAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubmenuActionCoordinatorTest {
    private fun createCoordinator(
        scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
        addPlayableBatch: (List<PlayableItem>) -> Unit = {},
        playNextPlayableBatch: (List<PlayableItem>) -> Unit = {},
        startRadioForSong: (Song) -> Unit = {},
        startRadioForStream: () -> Unit = {},
        playPlayableCollection: (List<PlayableItem>, Int) -> Unit = { _, _ -> },
        searchCatalog: (String) -> Unit = {},
        navigateToDiscover: () -> Unit = {},
        toast: (String) -> Unit = {},
        getLibrarySongs: () -> List<Song> = { emptyList() },
        resolveAlbumArtwork: (Song) -> String? = { null },
        getLocalSongsByMatchKey: () -> Map<String, Song> = { emptyMap() },
        getAllSongsByMatchKey: () -> Map<String, Song> = { emptyMap() },
        getCatalogCollection: () -> CatalogCollectionUiState = { CatalogCollectionUiState() },
        findLocalSongFor: (TrackMeta) -> Song? = { null },
        fetchArtistTopTracks: suspend (String) -> List<com.bestiapop.android.data.model.OnlineCatalogTrack> = { emptyList() },
    ) = SubmenuActionCoordinator(
        scope = scope,
        addPlayableBatch = addPlayableBatch,
        playNextPlayableBatch = playNextPlayableBatch,
        startRadioForSong = startRadioForSong,
        startRadioForStream = startRadioForStream,
        playPlayableCollection = playPlayableCollection,
        searchCatalog = searchCatalog,
        navigateToDiscover = navigateToDiscover,
        toast = toast,
        getLibrarySongs = getLibrarySongs,
        resolveAlbumArtwork = resolveAlbumArtwork,
        getLocalSongsByMatchKey = getLocalSongsByMatchKey,
        getAllSongsByMatchKey = getAllSongsByMatchKey,
        getCatalogCollection = getCatalogCollection,
        findLocalSongFor = findLocalSongFor,
        fetchArtistTopTracks = fetchArtistTopTracks,
    )

    @Test
    fun executeForTrack_playNext_invokesCallbackAndToasts() {
        var playedNextItems: List<PlayableItem>? = null
        var toastMessage: String? = null

        val coordinator =
            createCoordinator(
                playNextPlayableBatch = { playedNextItems = it },
                toast = { toastMessage = it },
            )

        val meta =
            TrackIdentity(
                title = "Get Lucky",
                artist = "Daft Punk",
                album = "RAM",
                durationMs = 240000L,
            )

        coordinator.executeForTrack(SubmenuSwipeAction.PLAY_NEXT, meta)

        assertEquals(1, playedNextItems?.size)
        assertEquals("Se reproducirá a continuación", toastMessage)
    }

    @Test
    fun executeForTrack_enqueueAll_invokesCallbackAndToasts() {
        var enqueuedItems: List<PlayableItem>? = null
        var toastMessage: String? = null

        val coordinator =
            createCoordinator(
                addPlayableBatch = { enqueuedItems = it },
                toast = { toastMessage = it },
            )

        val meta =
            TrackIdentity(
                title = "One More Time",
                artist = "Daft Punk",
                album = "Discovery",
            )

        coordinator.executeForTrack(SubmenuSwipeAction.ENQUEUE_ALL, meta)

        assertEquals(1, enqueuedItems?.size)
        assertEquals("Canción añadida a la cola", toastMessage)
    }

    @Test
    fun executeForTrack_addToPlaylist_invokesOnAddToPlaylistWithResolvedSong() {
        var addedSong: Song? = null
        val song =
            Song(
                id = 101L,
                uriString = "content://music/101",
                title = "Around The World",
                artist = "Daft Punk",
                album = "Homework",
                durationMs = 200000L,
            )

        val coordinator =
            createCoordinator(
                findLocalSongFor = { song },
            )

        val meta =
            TrackIdentity(
                title = "Around The World",
                artist = "Daft Punk",
                album = "Homework",
            )

        coordinator.executeForTrack(
            SubmenuSwipeAction.ADD_TO_PLAYLIST,
            meta,
            onAddToPlaylist = { addedSong = it },
        )

        assertEquals(101L, addedSong?.id)
        assertEquals("Around The World", addedSong?.title)
    }

    @Test
    fun executeForDomainAlbum_playNext_findsSongsAndPlaysBatch() {
        var playedNextItems: List<PlayableItem>? = null
        var toastMessage: String? = null

        val song1 =
            Song(
                id = 1L,
                uriString = "content://music/1",
                title = "One More Time",
                artist = "Daft Punk",
                album = "Discovery",
            )
        val song2 =
            Song(
                id = 2L,
                uriString = "content://music/2",
                title = "Aerodynamic",
                artist = "Daft Punk",
                album = "Discovery",
            )

        val coordinator =
            createCoordinator(
                getLibrarySongs = { listOf(song1, song2) },
                playNextPlayableBatch = { playedNextItems = it },
                toast = { toastMessage = it },
            )

        val album =
            Album(
                name = "Discovery",
                artist = "Daft Punk",
                songCount = 2,
                year = 2001,
            )

        coordinator.executeForAlbum(SubmenuSwipeAction.PLAY_NEXT, album)

        assertEquals(2, playedNextItems?.size)
        assertEquals("2 canciones se reproducirán a continuación", toastMessage)
    }

    @Test
    fun executeForCatalogAlbum_searchSimilar_searchesAndNavigates() {
        var searchedQuery: String? = null
        var navigatedToDiscover = false

        val candidate =
            CatalogTrackCandidate(
                identity =
                    TrackIdentity(
                        title = "Give Life Back to Music",
                        artist = "Daft Punk",
                        album = "Random Access Memories",
                        durationMs = 274000L,
                    ),
                candidates = emptyList(),
            )

        val coordinator =
            createCoordinator(
                searchCatalog = { searchedQuery = it },
                navigateToDiscover = { navigatedToDiscover = true },
                getCatalogCollection = {
                    CatalogCollectionUiState(
                        selectionKey = "key1",
                        title = "Random Access Memories",
                        candidates = listOf(candidate),
                    )
                },
            )

        val catalogAlbum =
            CatalogAlbum(
                id = "album-1",
                title = "Random Access Memories",
                artist = "Daft Punk",
                coverUrl = "https://example.com/cover.jpg",
            )

        coordinator.executeForAlbum(SubmenuSwipeAction.SEARCH_SIMILAR, catalogAlbum)

        assertEquals("Daft Punk", searchedQuery)
        assertTrue(navigatedToDiscover)
    }

    @Test
    fun executeForArtist_searchSimilar_searchesAndNavigates() {
        var searchedQuery: String? = null
        var navigatedToDiscover = false

        val coordinator =
            createCoordinator(
                searchCatalog = { searchedQuery = it },
                navigateToDiscover = { navigatedToDiscover = true },
            )

        coordinator.executeForArtist(SubmenuSwipeAction.SEARCH_SIMILAR, "Justice")

        assertEquals("Justice", searchedQuery)
        assertTrue(navigatedToDiscover)
    }

    @Test
    fun executeForPlayables_playNext_invokesCallback() {
        var playedItems: List<PlayableItem>? = null
        var toastMessage: String? = null

        val coordinator =
            createCoordinator(
                playNextPlayableBatch = { playedItems = it },
                toast = { toastMessage = it },
            )

        val song =
            Song(
                id = 42L,
                uriString = "content://music/42",
                title = "Genesis",
                artist = "Justice",
                album = "Cross",
                durationMs = 230000L,
            )
        val playable = PlayableItem.Local(song)

        coordinator.executeForPlayables(SubmenuSwipeAction.PLAY_NEXT, listOf(playable))

        assertEquals(1, playedItems?.size)
        assertEquals(playable, playedItems?.first())
        assertEquals("Se reproducirá a continuación", toastMessage)
    }

    @Test
    fun executeForTrack_addToPlaylist_whenRemote_invokesPendingCallback() {
        var addedPending: TrackMeta? = null
        val coordinator = createCoordinator()
        val meta =
            TrackIdentity(
                title = "Remote Hit",
                artist = "Streaming Artist",
                album = "Streaming Album",
            )

        coordinator.executeForTrack(
            action = SubmenuSwipeAction.ADD_TO_PLAYLIST,
            track = meta,
            onAddToPlaylist = {},
            onAddPendingToPlaylist = { addedPending = it },
        )

        assertEquals("Remote Hit", addedPending?.title)
        assertEquals("Streaming Artist", addedPending?.artist)
    }

    @Test
    fun executeForArtist_matchesCollaborationsUsingSplitArtists() {
        var enqueuedItems: List<PlayableItem>? = null
        val collabSong =
            Song(
                id = 77L,
                uriString = "file:///collab.mp3",
                title = "Get Lucky",
                artist = "Daft Punk feat. Pharrell Williams",
                album = "RAM",
            )
        val coordinator =
            createCoordinator(
                getLibrarySongs = { listOf(collabSong) },
                addPlayableBatch = { enqueuedItems = it },
            )

        coordinator.executeForArtist(SubmenuSwipeAction.ENQUEUE_ALL, "Daft Punk")

        assertEquals(1, enqueuedItems?.size)
        assertEquals("Get Lucky", enqueuedItems?.first()?.title)
    }

    @Test
    fun executeForArtist_startRadio_whenOnline_seedsFromArtistTopTracks() {
        var playedItems: List<PlayableItem>? = null
        var radioStreamCalls = 0
        val coordinator =
            createCoordinator(
                playPlayableCollection = { items, _ -> playedItems = items },
                startRadioForStream = { radioStreamCalls++ },
                fetchArtistTopTracks = { artist ->
                    listOf(
                        com.bestiapop.android.data.model.OnlineCatalogTrack(
                            identity = TrackIdentity(title = "Top Hit", artist = artist),
                            id = "top-1",
                            provider = "Deezer",
                        ),
                    )
                },
            )

        coordinator.executeForArtist(SubmenuSwipeAction.START_RADIO, "Justice")

        assertEquals(1, playedItems?.size)
        assertEquals("Top Hit", playedItems?.first()?.title)
        assertEquals(1, radioStreamCalls)
    }

    @Test
    fun executeForAlbum_filtersLocalSongsByArtistWhenHomonymousAlbumsExist() {
        var enqueuedItems: List<PlayableItem>? = null
        val songA = Song(id = 1L, uriString = "file:///a.mp3", title = "Hit A", artist = "Artist A", album = "Greatest Hits")
        val songB = Song(id = 2L, uriString = "file:///b.mp3", title = "Hit B", artist = "Artist B", album = "Greatest Hits")
        val coordinator =
            createCoordinator(
                getLibrarySongs = { listOf(songA, songB) },
                addPlayableBatch = { enqueuedItems = it },
            )

        coordinator.executeForAlbum(SubmenuSwipeAction.ENQUEUE_ALL, "Greatest Hits", artistName = "Artist A")

        assertEquals(listOf("Hit A"), enqueuedItems?.map { it.title })
    }
}
