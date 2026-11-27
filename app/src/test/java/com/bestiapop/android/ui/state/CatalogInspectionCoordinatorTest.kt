package com.bestiapop.android.ui.state

import com.bestiapop.android.data.model.CatalogGenre
import com.bestiapop.android.data.model.CatalogPlaylist
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.network.MetadataFetcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogInspectionCoordinatorTest {
    @Before
    fun setUp() {
        MetadataFetcher.clearCaches()
    }

    @After
    fun tearDown() {
        MetadataFetcher.clearCaches()
    }

    @Test
    fun selectAlbumForInspection_whenCached_rendersImmediatelyWithoutLoading() {
        val testScope = TestScope()
        val coordinator =
            CatalogInspectionCoordinator(
                scope = testScope,
                playOnlineCatalogTrackAsStream = { _, _ -> },
            )

        val track =
            OnlineCatalogTrack(
                identity = TrackIdentity(title = "Instant Song", artist = "Instant Artist", album = "Instant Album"),
                id = "ins_1",
                audioUrl = "yt:ins_1",
            )
        val candidate = MetadataFetcher.toCatalogCandidate(track)
        MetadataFetcher.setCachedAlbumTracksForTest("id:test_album_1", listOf(candidate))

        coordinator.selectAlbumForInspection(
            title = "Instant Album",
            artist = "Instant Artist",
            albumId = "test_album_1",
        )

        val state = coordinator.catalogCollection.value
        assertFalse(state.isLoading)
        assertEquals("Instant Album", state.title)
        assertEquals("Instant Artist", state.artist)
        assertEquals(1, state.candidates.size)
        assertEquals("Instant Song", state.candidates.first().title)
    }

    @Test
    fun selectPlaylistForInspection_preservesPlaylistTitleAndCreatorFromCachedTracks() {
        val testScope = TestScope()
        val coordinator =
            CatalogInspectionCoordinator(
                scope = testScope,
                playOnlineCatalogTrackAsStream = { _, _ -> },
            )

        val track =
            OnlineCatalogTrack(
                identity = TrackIdentity(title = "Track 1", artist = "Track Artist", album = "Track Album"),
                id = "pl_1",
                audioUrl = "yt:pl_1",
            )
        val candidate = MetadataFetcher.toCatalogCandidate(track)
        MetadataFetcher.setCachedPlaylistTracksForTest("playlist:dz_pl_1", listOf(candidate))

        coordinator.selectPlaylistForInspection(
            CatalogPlaylist(
                id = "dz_pl_1",
                title = "Curated Playlist Title",
                creator = "Curator Name",
                coverUrl = "https://example.com/pl.jpg",
            ),
        )

        val state = coordinator.catalogCollection.value
        assertEquals(CatalogCollectionKind.PLAYLIST, state.kind)
        assertEquals("Curated Playlist Title", state.title)
        assertEquals("Curator Name", state.artist)
        assertEquals(1, state.candidates.size)
    }

    @Test
    fun selectArtistForInspection_ignoresDuplicateWhileAlreadyLoadedOrLoading() {
        val testScope = TestScope()
        val coordinator =
            CatalogInspectionCoordinator(
                scope = testScope,
                playOnlineCatalogTrackAsStream = { _, _ -> },
            )

        coordinator.selectArtistForInspection("Daft Punk")
        val firstKey = coordinator.catalogCollection.value.selectionKey
        assertTrue(coordinator.catalogCollection.value.isLoading)

        coordinator.selectArtistForInspection("daft punk")
        assertEquals(firstKey, coordinator.catalogCollection.value.selectionKey)
    }

    @Test
    fun clearSelectedCollection_popsBackToParentOrEmpty() {
        val testScope = TestScope()
        val coordinator =
            CatalogInspectionCoordinator(
                scope = testScope,
                playOnlineCatalogTrackAsStream = { _, _ -> },
            )

        coordinator.selectGenreForInspection(CatalogGenre(id = 132L, name = "Pop"))
        assertEquals("Pop", coordinator.catalogCollection.value.title)
        assertNull(coordinator.catalogCollection.value.artist)
        coordinator.clearSelectedCollection()
        assertFalse(coordinator.catalogCollection.value.isOpen)
    }

    @Test
    fun clearAllSelectedCollections_clearsEntireNestedStack() {
        val testScope = TestScope()
        val coordinator =
            CatalogInspectionCoordinator(
                scope = testScope,
                playOnlineCatalogTrackAsStream = { _, _ -> },
            )

        coordinator.selectGenreForInspection(CatalogGenre(id = 132L, name = "Pop"))
        coordinator.selectArtistForInspection("Daft Punk")
        assertNotNull(coordinator.catalogCollection.value.parent)

        coordinator.clearAllSelectedCollections()
        assertFalse(coordinator.catalogCollection.value.isOpen)
        assertNull(coordinator.catalogCollection.value.parent)
    }
}
