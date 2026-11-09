package com.bestiapop.android.ui.state

import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.network.MetadataFetcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
