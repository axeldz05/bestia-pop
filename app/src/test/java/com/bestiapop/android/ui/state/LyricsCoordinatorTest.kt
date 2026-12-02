package com.bestiapop.android.ui.state

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.preferences.JapanesePhoneticMode
import com.bestiapop.android.data.preferences.LyricsPreferencesRepository
import com.bestiapop.android.testutil.FakeMusicRepository
import com.bestiapop.android.testutil.MediumTest
import com.bestiapop.android.testutil.TemporaryPreferencesDataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@Category(MediumTest::class)
class LyricsCoordinatorTest {
    private fun testSong(
        id: Long,
        title: String = "Title",
        artist: String = "Artist",
        lyrics: String? = null,
    ): Song =
        Song(
            id = id,
            uriString = "file:///song_$id.mp3",
            title = title,
            artist = artist,
            album = "Album",
            lyrics = lyrics,
        )

    private class TestLyricsRepo(
        var localLyrics: String? = null,
        var onlineLyrics: String? = null,
    ) : FakeMusicRepository() {
        var updatedSongId: Long? = null
        var updatedLyrics: String? = null

        override suspend fun findLocalLyrics(song: Song): String? = localLyrics

        override suspend fun fetchSongLyrics(song: Song): String? = onlineLyrics

        override suspend fun updateSongLyrics(
            songId: Long,
            lyrics: String?,
        ) {
            updatedSongId = songId
            updatedLyrics = lyrics
        }
    }

    @Test
    fun ensureLyrics_whenLocalLyricsExist_updatesRepoAndRuntime() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-1")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            val repo = TestLyricsRepo(localLyrics = "[00:01.00]Local lyrics line")

            var runtimeUpdatedSongId: Long? = null
            var runtimeUpdatedLyrics: String? = null

            val coordinator =
                LyricsCoordinator(
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    repository = repo,
                    lyricsPreferences = prefs,
                    updateCurrentSongLyrics = { id, l ->
                        runtimeUpdatedSongId = id
                        runtimeUpdatedLyrics = l
                    },
                    updateCurrentItemLyrics = {},
                )

            val song = testSong(42L)
            coordinator.ensureLyrics(song)

            assertEquals(42L, repo.updatedSongId)
            assertEquals("[00:01.00]Local lyrics line", repo.updatedLyrics)
            assertEquals(42L, runtimeUpdatedSongId)
            assertEquals("[00:01.00]Local lyrics line", runtimeUpdatedLyrics)
            assertFalse(coordinator.isFetching.value)
            assertNull(coordinator.fetchError.value)
        }

    @Test
    fun ensureLyrics_whenNoLyricsFound_setsFetchError() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-2")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            val repo = TestLyricsRepo(localLyrics = null, onlineLyrics = null)

            val coordinator =
                LyricsCoordinator(
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    repository = repo,
                    lyricsPreferences = prefs,
                    updateCurrentSongLyrics = { _, _ -> },
                    updateCurrentItemLyrics = {},
                )

            val song = testSong(99L)
            coordinator.ensureLyrics(song)

            assertEquals("No se encontró letra", coordinator.fetchError.value)
            assertFalse(coordinator.isFetching.value)

            coordinator.clearFetchError()
            assertNull(coordinator.fetchError.value)
        }

    @Test
    fun preferences_updateCorrectly() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-3")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            val repo = TestLyricsRepo()

            val coordinator =
                LyricsCoordinator(
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    repository = repo,
                    lyricsPreferences = prefs,
                    updateCurrentSongLyrics = { _, _ -> },
                    updateCurrentItemLyrics = {},
                )

            coordinator.setPhoneticGuideEnabled(false)
            coordinator.setJapanesePhoneticMode(JapanesePhoneticMode.HIRAGANA)
            coordinator.setAskBeforeGoogleTranslate(false)

            val settings = prefs.settingsFlow.first { !it.askBeforeGoogleTranslate }
            assertFalse(settings.phoneticGuideEnabled)
            assertEquals(JapanesePhoneticMode.HIRAGANA, settings.japanesePhoneticMode)
            assertFalse(settings.askBeforeGoogleTranslate)
        }

    @Test
    fun ensureRomanization_forLatinText_cachesEmptyListWithoutRemoteCall() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-4")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            val repo = TestLyricsRepo()

            val coordinator =
                LyricsCoordinator(
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    repository = repo,
                    lyricsPreferences = prefs,
                    updateCurrentSongLyrics = { _, _ -> },
                    updateCurrentItemLyrics = {},
                )

            // Latin only text
            coordinator.ensureRomanization(10L, listOf("Hello world", "Another line"))

            // Should return null for romanized lines since it's empty
            assertNull(coordinator.getRomanizedLines(10L))
            assertEquals(0, coordinator.translationState.value.romanizationVersion)
        }

    @Test
    fun ensureLyrics_whenOffline_blocksOnlineFetchAndSetsError() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-offline-1")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            val repo = TestLyricsRepo(localLyrics = null, onlineLyrics = "Online lyrics line")

            val coordinator =
                LyricsCoordinator(
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    repository = repo,
                    lyricsPreferences = prefs,
                    updateCurrentSongLyrics = { _, _ -> },
                    updateCurrentItemLyrics = {},
                    isOnline = { false },
                )

            val song = testSong(77L)
            coordinator.ensureLyrics(song, force = true)

            assertEquals(com.bestiapop.android.data.model.OfflineMessages.connectionDisabled, coordinator.fetchError.value)
            assertNull(repo.updatedSongId)
            assertFalse(coordinator.isFetching.value)
        }

    @Test
    fun translateWithGoogle_whenOffline_toastsAndBlocks() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-offline-2")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            val repo = TestLyricsRepo()

            var toasted: String? = null
            val coordinator =
                LyricsCoordinator(
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    repository = repo,
                    lyricsPreferences = prefs,
                    updateCurrentSongLyrics = { _, _ -> },
                    updateCurrentItemLyrics = {},
                    isOnline = { false },
                    toast = { toasted = it },
                )

            coordinator.confirmGoogleTranslate(testSong(88L), listOf("line 1"))

            assertEquals(com.bestiapop.android.data.model.OfflineMessages.connectionDisabled, toasted)
            assertFalse(coordinator.translationState.value.isFetchingTranslation)
        }

    @Test
    fun ensureLyrics_whenOfflineWithoutForce_allowsRetryOnceOnline() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-offline-retry")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            val repo = TestLyricsRepo(localLyrics = null, onlineLyrics = "Recovered lyrics")
            var online = false

            val coordinator =
                LyricsCoordinator(
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    repository = repo,
                    lyricsPreferences = prefs,
                    updateCurrentSongLyrics = { _, _ -> },
                    updateCurrentItemLyrics = {},
                    isOnline = { online },
                )

            val song = testSong(301L)
            coordinator.ensureLyrics(song, force = false)
            assertNull(repo.updatedLyrics)

            online = true
            coordinator.ensureLyrics(song, force = false)
            assertEquals("Recovered lyrics", repo.updatedLyrics)
        }

    @Test
    fun ensureLyrics_whenRapidTrackSwitch_cancelsPreviousAndFetchesLatest() =
        runBlocking {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-rapid-switch")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            val firstStarted = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val repo =
                object : FakeMusicRepository() {
                    val savedBySong = mutableMapOf<Long, String?>()

                    override suspend fun fetchSongLyrics(song: Song): String? {
                        if (song.id == 1L) {
                            firstStarted.complete(Unit)
                            gate.await()
                            return "Lyrics 1"
                        }
                        return "Lyrics ${song.id}"
                    }

                    override suspend fun updateSongLyrics(
                        songId: Long,
                        lyrics: String?,
                    ) {
                        savedBySong[songId] = lyrics
                    }
                }

            val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val coordinator =
                    LyricsCoordinator(
                        scope = testScope,
                        repository = repo,
                        lyricsPreferences = prefs,
                        updateCurrentSongLyrics = { _, _ -> },
                        updateCurrentItemLyrics = {},
                    )

                coordinator.ensureLyrics(testSong(1L))
                firstStarted.await()
                coordinator.ensureLyrics(testSong(2L))

                for (attempt in 0 until 50) {
                    if (repo.savedBySong.containsKey(2L)) break
                    delay(10L)
                }
                gate.complete(Unit)

                assertEquals("Lyrics 2", repo.savedBySong[2L])
                assertFalse(coordinator.isFetching.value)
            } finally {
                testScope.cancel()
            }
        }

    @Test
    fun ensureLyrics_transientNetworkError_allowsRetryWithoutForce() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val storage = TemporaryPreferencesDataStore(context, "lyrics-test-network-retry")
            val prefs = LyricsPreferencesRepository(storage.dataStore)
            var nextResult: com.bestiapop.android.domain.repository.LyricsLookupResult =
                com.bestiapop.android.domain.repository.LyricsLookupResult.NetworkError
            val repo =
                object : FakeMusicRepository() {
                    var updatedLyrics: String? = null

                    override suspend fun fetchSongLyricsResult(song: Song) = nextResult

                    override suspend fun updateSongLyrics(
                        songId: Long,
                        lyrics: String?,
                    ) {
                        updatedLyrics = lyrics
                    }
                }
            val coordinator =
                LyricsCoordinator(
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    repository = repo,
                    lyricsPreferences = prefs,
                    updateCurrentSongLyrics = { _, _ -> },
                    updateCurrentItemLyrics = {},
                    isOnline = { true },
                )

            val song = testSong(404L)
            coordinator.ensureLyrics(song, force = false)
            assertNull(repo.updatedLyrics)
            assertEquals("Error al buscar letra", coordinator.fetchError.value)

            nextResult =
                com.bestiapop.android.domain.repository.LyricsLookupResult
                    .Found("Recovered after error")
            coordinator.ensureLyrics(song, force = false)
            assertEquals("Recovered after error", repo.updatedLyrics)
        }
}
