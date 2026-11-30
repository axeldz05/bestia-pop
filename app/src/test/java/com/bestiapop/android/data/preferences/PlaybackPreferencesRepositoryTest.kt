package com.bestiapop.android.data.preferences

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.model.RepeatMode
import com.bestiapop.android.testutil.MediumTest
import com.bestiapop.android.testutil.TemporaryPreferencesDataStore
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
class PlaybackPreferencesRepositoryTest {
    @Test
    fun soundModesAndGrace_areEmittedAndRestoredTogetherAfterColdStart() =
        runTest {
            val storage =
                TemporaryPreferencesDataStore(
                    ApplicationProvider.getApplicationContext(),
                    "playback-preferences",
                )
            try {
                val repository = PlaybackPreferencesRepository(storage.dataStore)
                repository.setVolumeBoostEnabled(true)
                repository.setVolumeBoostAmount(0.65f)
                repository.setStereoLeftGain(0.25f)
                repository.setStereoRightGain(0.8f)
                repository.setRememberShuffleOnLaunch(false)
                repository.setRememberRepeatOnLaunch(false)
                repository.setAutoplayOnLaunch(true)
                repository.setLastShuffleEnabled(true)
                repository.setLastRepeatMode(RepeatMode.ALL)
                repository.setClearShuffleOnManualPlay(false)
                repository.setClearRepeatAllOnManualPlay(true)
                repository.setClearRepeatOneOnManualPlay(false)
                repository.setClearShuffleOnSkip(true)
                repository.setClearRepeatOneOnSkip(false)
                repository.setStreamSkipGraceSeconds(17)

                val expected =
                    PlaybackSettings(
                        volumeBoostEnabled = true,
                        volumeBoostAmount = 0.65f,
                        stereoLeftGain = 0.25f,
                        stereoRightGain = 0.8f,
                        rememberShuffleOnLaunch = false,
                        rememberRepeatOnLaunch = false,
                        autoplayOnLaunch = true,
                        lastShuffleEnabled = true,
                        lastRepeatMode = RepeatMode.ALL,
                        clearShuffleOnManualPlay = false,
                        clearRepeatAllOnManualPlay = true,
                        clearRepeatOneOnManualPlay = false,
                        clearShuffleOnSkip = true,
                        clearRepeatOneOnSkip = false,
                        streamSkipGraceSeconds = 17,
                    )
                assertEquals(expected, repository.settingsFlow.first())

                storage.restart()

                val restored =
                    PlaybackPreferencesRepository(storage.dataStore)
                        .settingsFlow
                        .first()
                assertEquals(expected, restored)
            } finally {
                storage.close()
            }
        }

    @Test
    fun oemScreenOffCleanupHint_isIndependentOfPlaybackSettingsAndSurvivesRestart() =
        runTest {
            val storage =
                TemporaryPreferencesDataStore(
                    ApplicationProvider.getApplicationContext(),
                    "playback-preferences-oem-hint",
                )
            try {
                val repository = PlaybackPreferencesRepository(storage.dataStore)
                assertEquals(false, repository.oemScreenOffCleanupHintDismissed.first())
                repository.dismissOemScreenOffCleanupHint()
                assertEquals(true, repository.oemScreenOffCleanupHintDismissed.first())
                storage.restart()
                assertEquals(
                    true,
                    PlaybackPreferencesRepository(storage.dataStore)
                        .oemScreenOffCleanupHintDismissed
                        .first(),
                )
            } finally {
                storage.close()
            }
        }

    @Test
    fun equalizerOverlay_staysSyncedAcrossDynamicToggleAndRuleMutations() =
        runTest {
            val storage =
                TemporaryPreferencesDataStore(
                    ApplicationProvider.getApplicationContext(),
                    "playback-preferences-eq-overlay",
                )
            val repository = PlaybackPreferencesRepository(storage.dataStore)
            try {
                val live =
                    EqualizerSettings(
                        enabled = true,
                        dynamicEnabled = true,
                        bandCount = 5,
                        bandGainsDb = listOf(4f, 1f, 0f, -1f, 3f),
                        presetName = EQUALIZER_PRESET_CUSTOM,
                    )
                repository.setEqualizerSettingsLive(live)

                repository.setDynamicEqualizerEnabled(false)
                assertFalse(
                    repository.settingsFlow
                        .first()
                        .equalizerSettings.dynamicEnabled,
                )

                val rule =
                    DynamicEqualizerRule(
                        id = "rule-overlay-test",
                        targetType = EqualizerTargetType.SONG,
                        targetKey = "artist|title",
                        targetName = "Title",
                        targetArtist = "Artist",
                        bandCount = 5,
                        bandGainsDb = listOf(4f, 1f, 0f, -1f, 3f),
                        presetName = EQUALIZER_PRESET_CUSTOM,
                    )
                repository.saveDynamicEqualizerRule(rule)
                assertTrue(
                    repository.settingsFlow
                        .first()
                        .equalizerSettings.dynamicRules
                        .any { it.id == rule.id },
                )

                repository.removeDynamicEqualizerRule(rule.id)
                assertTrue(
                    repository.settingsFlow
                        .first()
                        .equalizerSettings.dynamicRules
                        .none { it.id == rule.id },
                )
            } finally {
                repository.setEqualizerSettings(EqualizerSettings())
                repository.settingsFlow.first()
                storage.close()
            }
        }
}
