package com.bestiapop.android.ui.state

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.preferences.LibraryPreferencesRepository
import com.bestiapop.android.data.preferences.NAV_HOME
import com.bestiapop.android.data.preferences.NAV_SETTINGS
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UiNavigationCoordinatorTest {
    @Test
    fun reselectingHomeTab_resetsHomeSubNavigationAndTriggersSignal() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val libraryPrefs = LibraryPreferencesRepository(context)

            var clearSearchCalled = false
            var closeDiscoverCalled = false
            var resetHomeExternalCalled = false

            val coordinator =
                UiNavigationCoordinator(
                    scope = this,
                    libraryPreferences = libraryPrefs,
                    onClearSearchQuery = { clearSearchCalled = true },
                    onCloseDiscoverSessionUi = { closeDiscoverCalled = true },
                    onResetHomeExternal = { resetHomeExternalCalled = true },
                    onOpenListenBrainzPlaylist = {},
                    onOpenCfRecommendations = {},
                    onRestoreListenBrainzPlaylist = { true },
                    onRestoreCfRecommendations = { true },
                    isLbPlaylistDetailLoaded = { false },
                    isCfRecommendationsLoaded = { false },
                    toast = {},
                )

            // Coordinator starts at NAV_HOME (0) by default
            assertEquals(NAV_HOME, coordinator.selectedNavIndex.value)
            assertEquals(0L, coordinator.homeTabReselectedTrigger.value)

            // Simulate entering an album inside Home
            coordinator.openLibraryAlbum("A Night at the Opera")
            assertEquals("A Night at the Opera", coordinator.navigation.value.libraryStack.albumName)

            // Re-select Home tab
            coordinator.setSelectedNavIndex(NAV_HOME)

            // Verifications
            assertTrue(clearSearchCalled)
            assertTrue(closeDiscoverCalled)
            assertTrue(resetHomeExternalCalled)
            assertEquals(LibraryBrowseStack.EMPTY, coordinator.navigation.value.libraryStack)
            assertEquals(PlaylistDetailNav.None, coordinator.navigation.value.playlistDetail)
            assertEquals(1L, coordinator.homeTabReselectedTrigger.value)
        }

    @Test
    fun reselectingSettingsTab_resetsPendingSectionAndTriggersSignal() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val libraryPrefs = LibraryPreferencesRepository(context)

            val coordinator =
                UiNavigationCoordinator(
                    scope = this,
                    libraryPreferences = libraryPrefs,
                    onClearSearchQuery = {},
                    onCloseDiscoverSessionUi = {},
                    onResetHomeExternal = {},
                    onOpenListenBrainzPlaylist = {},
                    onOpenCfRecommendations = {},
                    onRestoreListenBrainzPlaylist = { true },
                    onRestoreCfRecommendations = { true },
                    isLbPlaylistDetailLoaded = { false },
                    isCfRecommendationsLoaded = { false },
                    toast = {},
                )

            // Switch to Settings first
            coordinator.setSelectedNavIndex(NAV_SETTINGS)
            assertEquals(NAV_SETTINGS, coordinator.selectedNavIndex.value)
            assertEquals(0L, coordinator.settingsTabReselectedTrigger.value)

            // Re-select Settings tab
            coordinator.setSelectedNavIndex(NAV_SETTINGS)

            // Verifications
            assertEquals(1L, coordinator.settingsTabReselectedTrigger.value)
        }

    @Test
    fun switchingTabs_doesNotTriggerReselectedSignal() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val libraryPrefs = LibraryPreferencesRepository(context)

            val coordinator =
                UiNavigationCoordinator(
                    scope = this,
                    libraryPreferences = libraryPrefs,
                    onClearSearchQuery = {},
                    onCloseDiscoverSessionUi = {},
                    onResetHomeExternal = {},
                    onOpenListenBrainzPlaylist = {},
                    onOpenCfRecommendations = {},
                    onRestoreListenBrainzPlaylist = { true },
                    onRestoreCfRecommendations = { true },
                    isLbPlaylistDetailLoaded = { false },
                    isCfRecommendationsLoaded = { false },
                    toast = {},
                )

            // Initial tab switch to Settings
            coordinator.setSelectedNavIndex(NAV_SETTINGS)
            assertEquals(0L, coordinator.homeTabReselectedTrigger.value)
            assertEquals(0L, coordinator.settingsTabReselectedTrigger.value)

            // Switch from Settings to Home
            coordinator.setSelectedNavIndex(NAV_HOME)
            assertEquals(0L, coordinator.homeTabReselectedTrigger.value)
            assertEquals(0L, coordinator.settingsTabReselectedTrigger.value)
        }

    @Test
    fun activeDetailLayer_tracksLibraryAndDiscoverTransitionsAndClearsLocalStack() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val libraryPrefs = LibraryPreferencesRepository(context)

            val coordinator =
                UiNavigationCoordinator(
                    scope = this,
                    libraryPreferences = libraryPrefs,
                    onClearSearchQuery = {},
                    onCloseDiscoverSessionUi = {},
                    onResetHomeExternal = {},
                    onOpenListenBrainzPlaylist = {},
                    onOpenCfRecommendations = {},
                    onRestoreListenBrainzPlaylist = { true },
                    onRestoreCfRecommendations = { true },
                    isLbPlaylistDetailLoaded = { false },
                    isCfRecommendationsLoaded = { false },
                    toast = {},
                )

            coordinator.openLibraryArtist("Daft Punk")
            assertEquals(ActiveDetailLayer.LIBRARY, coordinator.navigation.value.activeDetailLayer)

            // Opening a streaming-only detail over a local artist switches focus to DISCOVER
            coordinator.setActiveDetailLayer(ActiveDetailLayer.DISCOVER)
            assertEquals(ActiveDetailLayer.DISCOVER, coordinator.navigation.value.activeDetailLayer)
            assertEquals("Daft Punk", coordinator.navigation.value.libraryStack.artistName)

            // Navigating to Discover clears stale local stack
            coordinator.clearLibraryNavigation()
            assertEquals(LibraryBrowseStack.EMPTY, coordinator.navigation.value.libraryStack)
            assertEquals(ActiveDetailLayer.DISCOVER, coordinator.navigation.value.activeDetailLayer)
        }

    @Test
    fun openHomeSearchResults_whenAlreadyOnHomeTab_preservesSearchQueryInsteadOfResetting() =
        runTest {
            var searchClearedCount = 0
            val coordinator =
                UiNavigationCoordinator(
                    scope = backgroundScope,
                    libraryPreferences = LibraryPreferencesRepository(ApplicationProvider.getApplicationContext()),
                    onClearSearchQuery = { searchClearedCount++ },
                    onCloseDiscoverSessionUi = {},
                    onResetHomeExternal = {},
                    onOpenListenBrainzPlaylist = {},
                    onOpenCfRecommendations = {},
                    onRestoreListenBrainzPlaylist = { true },
                    onRestoreCfRecommendations = { true },
                    isLbPlaylistDetailLoaded = { false },
                    isCfRecommendationsLoaded = { false },
                    toast = {},
                )

            coordinator.openLibraryArtist("Daft Punk")
            coordinator.openHomeSearchResults()

            assertEquals(0, searchClearedCount)
            assertEquals(0, coordinator.selectedNavIndex.value)
            assertEquals(LibraryBrowseStack.EMPTY, coordinator.navigation.value.libraryStack)
        }
}
