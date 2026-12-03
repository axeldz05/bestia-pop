package com.bestiapop.android.ui.state

import android.app.Application
import android.content.Context
import android.media.AudioManager
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.preferences.PlaybackPreferencesRepository
import com.bestiapop.android.data.preferences.PlaybackSettings
import com.bestiapop.android.testutil.MediumTest
import com.bestiapop.android.testutil.TemporaryPreferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@Category(MediumTest::class)
class AudioVolumeCoordinatorTest {
    @Test
    fun setVolume_whenBoostDisabled_clampsToMax1() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-1")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            var boostEnabled = false
            var currentSettings = PlaybackSettings(volumeBoostEnabled = false, volumeBoostAmount = 0f)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { boostEnabled },
                    getPlaybackSettings = { currentSettings },
                )

            coordinator.setVolume(1.5f)
            assertEquals(1.0f, coordinator.volumeLevel.value, 0.01f)
        }

    @Test
    fun setVolume_whenBoostEnabled_allowsBoostUpTo2() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-2")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            var boostEnabled = true
            var currentSettings = PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.5f)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { boostEnabled },
                    getPlaybackSettings = { currentSettings },
                )

            coordinator.setVolume(1.5f)
            assertEquals(1.5f, coordinator.volumeLevel.value, 0.01f)
            assertTrue(coordinator.isVolumeBoostActive())
        }

    @Test
    fun restoreVolumeBoost_restoresLevelCorrectly() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)
            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-5")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { PlaybackSettings() },
                )

            val settings = PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.4f)
            coordinator.restoreVolumeBoost(settings)
            assertEquals(1.4f, coordinator.volumeLevel.value, 0.01f)
        }

    @Test
    fun setVolumeBoostAmount_updatesLevelAndPersists() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)
            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-6")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0f) },
                )

            coordinator.setVolumeBoostAmount(0.6f)
            assertEquals(1.6f, coordinator.volumeLevel.value, 0.01f)
        }

    @Test
    fun handleVolumeUp_whenSystemVolumeAtMax_incrementsBoost() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-7")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            val currentSettings = PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.2f)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { currentSettings },
                )

            val handled = coordinator.handleVolumeUp()
            assertTrue(handled)
            assertEquals(1.3f, coordinator.volumeLevel.value, 0.01f)
            assertTrue(coordinator.volumeBoostHudVisible.value)
        }

    @Test
    fun handleVolumeDown_whenBoostActive_decrementsBoost() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-8")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            val currentSettings = PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.3f)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { currentSettings },
                )

            val handled = coordinator.handleVolumeDown()
            assertTrue(handled)
            assertEquals(1.2f, coordinator.volumeLevel.value, 0.01f)
            assertTrue(coordinator.consumeVolumeDownUpAction())
            assertFalse(coordinator.consumeVolumeDownUpAction())
        }

    @Test
    fun handleVolumeUp_whenSystemVolumeBelowMaxAndBoostPositive_preservesBoostWithoutDrop() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(2)
            val lowVol = (maxVol / 2).coerceAtLeast(1).coerceAtMost(maxVol - 1)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, lowVol, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-9")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)
            preferences.setVolumeBoostEnabled(true)
            preferences.setVolumeBoostAmount(0.5f)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.5f) },
                )

            val handled = coordinator.handleVolumeUp()
            assertFalse(handled)
            assertFalse(coordinator.consumeVolumeUpAction())
            assertEquals(0.5f, preferences.settingsFlow.first().volumeBoostAmount, 0.01f)
        }

    @Test
    fun handleVolumeDown_whenReachingZeroBoostBelowMax_dropsLevelToDeviceVolumeRatio() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(2)
            val halfVol = (maxVol / 2).coerceAtLeast(1).coerceAtMost(maxVol - 1)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, halfVol, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-10")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.1f) },
                )

            val firstHandled = coordinator.handleVolumeDown()
            assertTrue(firstHandled)
            assertEquals(halfVol.toFloat() / maxVol.toFloat(), coordinator.volumeLevel.value, 0.02f)

            val secondHandled = coordinator.handleVolumeDown()
            assertFalse(secondHandled)
        }

    @Test
    fun refreshDeviceVolume_updatesVolumeLevelAfterExternalChange() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(2)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-11")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { false },
                    getPlaybackSettings = { PlaybackSettings(volumeBoostEnabled = false, volumeBoostAmount = 0f) },
                )
            assertEquals(1.0f, coordinator.volumeLevel.value, 0.01f)

            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0)
            coordinator.refreshDeviceVolume()
            assertEquals(1f / maxVol.toFloat(), coordinator.volumeLevel.value, 0.01f)
        }

    @Test
    fun refreshDeviceVolume_syncsDownWhenSystemVolumeDropsDuringActiveBoost() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(2)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-12")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.5f) },
                )
            coordinator.restoreVolumeBoost(PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.5f))
            assertEquals(1.5f, coordinator.volumeLevel.value, 0.01f)

            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0)
            coordinator.refreshDeviceVolume()
            assertEquals(1f / maxVol.toFloat(), coordinator.volumeLevel.value, 0.01f)
            assertFalse(coordinator.isVolumeBoostActive())
        }

    @Test
    fun setVolumeBoostEnabled_whenHardwareBelowMax_doesNotOverstateVolumeLevel() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(2)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-13")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)
            var boostPref = false

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { boostPref },
                    getPlaybackSettings = { PlaybackSettings(volumeBoostEnabled = boostPref, volumeBoostAmount = 0f) },
                )

            boostPref = true
            coordinator.setVolumeBoostEnabled(true)
            assertEquals(1f / maxVol.toFloat(), coordinator.volumeLevel.value, 0.01f)

            boostPref = false
            coordinator.setVolumeBoostEnabled(false)
            assertEquals(1f / maxVol.toFloat(), coordinator.volumeLevel.value, 0.01f)
            assertFalse(coordinator.isVolumeBoostActive())
        }

    @Test
    fun restoreAndSetBoostAmount_whenHardwareBelowMax_doNotOverstateBoost() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(2)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-14")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)
            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.4f) },
                )

            coordinator.restoreVolumeBoost(PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.4f))
            assertEquals(1f / maxVol.toFloat(), coordinator.volumeLevel.value, 0.01f)

            coordinator.setVolumeBoostAmount(0.6f)
            assertEquals(1f / maxVol.toFloat(), coordinator.volumeLevel.value, 0.01f)
            assertFalse(coordinator.isVolumeBoostActive())
        }

    @Test
    fun setVolumeBoostDisabled_clearsPersistedBoostAmountInPreferences() =
        runTest {
            val context: Context = ApplicationProvider.getApplicationContext()
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)

            val storage = TemporaryPreferencesDataStore(context, "audio-volume-test-15")
            val preferences = PlaybackPreferencesRepository(storage.dataStore)
            preferences.setVolumeBoostEnabled(true)
            preferences.setVolumeBoostAmount(0.7f)

            val coordinator =
                AudioVolumeCoordinator(
                    audioManager = audioManager,
                    playbackPreferences = preferences,
                    scope = CoroutineScope(Dispatchers.Unconfined),
                    isBoostPrefEnabled = { true },
                    getPlaybackSettings = { PlaybackSettings(volumeBoostEnabled = true, volumeBoostAmount = 0.7f) },
                )

            coordinator.setVolumeBoostEnabled(false)
            val saved = preferences.settingsFlow.first { !it.volumeBoostEnabled }
            assertFalse(saved.volumeBoostEnabled)
            assertEquals(0f, saved.volumeBoostAmount, 0.001f)
        }
}
