package com.bestiapop.android.ui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CatalogSearchCoordinatorTest {
    @Test
    fun recordDraftToRecent_savesNonBlankDraft() {
        val testScope = TestScope()
        val savedSearches = mutableListOf<String>()

        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = { savedSearches.add(it) },
            )

        coordinator.setDraft("  Queen Live At Wembley  ")
        coordinator.recordDraftToRecent()

        assertEquals(1, savedSearches.size)
        assertEquals("Queen Live At Wembley", savedSearches.first())
    }

    @Test
    fun recordDraftToRecent_ignoresBlankDraft() {
        val testScope = TestScope()
        val savedSearches = mutableListOf<String>()

        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = { savedSearches.add(it) },
            )

        coordinator.setDraft("    ")
        coordinator.recordDraftToRecent()

        assertTrue(savedSearches.isEmpty())
    }

    @Test
    fun searchDebounced_withZeroDebounce_executesImmediatelyWithoutDelay() {
        val testScope = TestScope()
        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = {},
            )

        coordinator.searchDebounced(query = "Queen", debounceMs = 0L)
        assertEquals("Queen", coordinator.lastQuery)
    }

    @Test
    fun searchDebounced_cancelsEarlierDebounceWhenNewQueryArrives() {
        val testScope = TestScope()
        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = {},
            )

        coordinator.searchDebounced(query = "Quee", debounceMs = 300L)
        testScope.testScheduler.advanceTimeBy(100L)
        testScope.testScheduler.runCurrent()
        assertEquals("", coordinator.lastQuery)

        coordinator.searchDebounced(query = "Queen", debounceMs = 300L)
        testScope.testScheduler.advanceTimeBy(200L)
        testScope.testScheduler.runCurrent()
        assertEquals("", coordinator.lastQuery)

        testScope.testScheduler.advanceTimeBy(100L)
        testScope.testScheduler.runCurrent()
        assertEquals("Queen", coordinator.lastQuery)
    }

    @Test
    fun search_cancelsPreviousActiveSearchJob() {
        val testScope = TestScope()
        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = {},
            )

        coordinator.search(query = "First")
        assertEquals("First", coordinator.lastQuery)
        testScope.testScheduler.runCurrent()
        assertTrue(coordinator.state.value.isSearching)

        coordinator.search(query = "Second")
        assertEquals("Second", coordinator.lastQuery)
        testScope.testScheduler.runCurrent()
        assertTrue(coordinator.state.value.isSearching)
    }

    @Test
    fun searchDebounced_withBlankQuery_cancelsSearchAndResetsSearchingState() {
        val testScope = TestScope()
        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = {},
            )

        coordinator.search(query = "Queen")
        testScope.testScheduler.runCurrent()
        assertTrue(coordinator.state.value.isSearching)

        coordinator.searchDebounced(query = "   ")
        assertFalse(coordinator.state.value.isSearching)
        assertEquals("", coordinator.lastQuery)
    }

    @Test
    fun cancelSearch_cancelsActiveJobsAndClearsResults() {
        val testScope = TestScope()
        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = {},
            )

        coordinator.search(query = "Beatles")
        testScope.testScheduler.runCurrent()
        assertTrue(coordinator.state.value.isSearching)

        coordinator.cancelSearch(clearResults = true)
        assertFalse(coordinator.state.value.isSearching)
        assertFalse(coordinator.state.value.isLoadingMore)
        assertFalse(coordinator.state.value.canLoadMore)
        assertEquals("", coordinator.lastQuery)
    }

    @Test
    fun setCategory_songs_initializesEmptySecondaryCategories() {
        val testScope = TestScope()
        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = {},
            )

        coordinator.setCategory(com.bestiapop.android.data.model.CatalogCategory.SONGS)
        assertTrue(
            coordinator.state.value.albums
                .isEmpty(),
        )
        assertTrue(
            coordinator.state.value.artists
                .isEmpty(),
        )
        assertTrue(
            coordinator.state.value.playlists
                .isEmpty(),
        )
    }

    @Test
    fun setDraft_clearsPreviousResults_whenDraftChanges() {
        val testScope = TestScope()
        val coordinator =
            CatalogSearchCoordinator(
                scope = testScope,
                isOnline = { true },
                onNotifyToast = {},
                onSaveRecentSearch = {},
            )

        coordinator.setDraft("Queen")
        assertEquals("Queen", coordinator.state.value.searchQueryDraft)

        coordinator.setDraft("Coldplay")
        assertEquals("Coldplay", coordinator.state.value.searchQueryDraft)
        assertTrue(
            coordinator.state.value.tracks
                .isEmpty(),
        )
        assertTrue(
            coordinator.state.value.albums
                .isEmpty(),
        )
        assertTrue(
            coordinator.state.value.artists
                .isEmpty(),
        )
        assertTrue(
            coordinator.state.value.playlists
                .isEmpty(),
        )
        assertTrue(coordinator.state.value.isSearching)

        coordinator.setDraft("")
        assertFalse(coordinator.state.value.isSearching)
    }
}
