package com.bestiapop.android.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.bestiapop.android.data.model.RepeatMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

private val Context.playbackDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "playback_settings",
)

/** Max LoudnessEnhancer target gain when slider is at 200% (+12 dB). */
const val MAX_VOLUME_BOOST_GAIN_MB = 1200

data class PlaybackSettings(
    val volumeBoostEnabled: Boolean = false,
    /** Fraction of the >100% range: 0 = no boost, 1 = full [MAX_VOLUME_BOOST_GAIN_MB]. */
    val volumeBoostAmount: Float = 0f,
    /** Independent left-channel attenuation (1 = full, 0 = mute). */
    val stereoLeftGain: Float = 1f,
    /** Independent right-channel attenuation (1 = full, 0 = mute). */
    val stereoRightGain: Float = 1f,
    val rememberShuffleOnLaunch: Boolean = true,
    val rememberRepeatOnLaunch: Boolean = true,
    /** Cold start: resume last queue/track. Local and remote use the same flag. Default off. */
    val autoplayOnLaunch: Boolean = false,
    val lastShuffleEnabled: Boolean = false,
    val lastRepeatMode: RepeatMode = RepeatMode.OFF,
    val clearShuffleOnManualPlay: Boolean = true,
    val clearRepeatAllOnManualPlay: Boolean = false,
    val clearRepeatOneOnManualPlay: Boolean = true,
    val clearShuffleOnSkip: Boolean = false,
    val clearRepeatOneOnSkip: Boolean = true,
    /**
     * How long a failing online track keeps being retried before the queue moves on. 0 = skip on the
     * first error (the old behaviour); anything above that re-extracts the stream and re-prepares
     * until the window closes, so a track is not dropped over one bad CDN response.
     */
    val streamSkipGraceSeconds: Int = DEFAULT_STREAM_SKIP_GRACE_SECONDS,
    val openNowPlayingOnPlay: Boolean = true,
    val crossfadeEnabled: Boolean = false,
    val crossfadeDurationSeconds: Int = DEFAULT_CROSSFADE_DURATION_SECONDS,
    val equalizerSettings: EqualizerSettings = EqualizerSettings(),
)

const val DEFAULT_STREAM_SKIP_GRACE_SECONDS = 3
const val MAX_STREAM_SKIP_GRACE_SECONDS = 30
const val DEFAULT_CROSSFADE_DURATION_SECONDS = 3
const val MIN_CROSSFADE_DURATION_SECONDS = 1
const val MAX_CROSSFADE_DURATION_SECONDS = 10

fun clampStreamSkipGraceSeconds(seconds: Int): Int = seconds.coerceIn(0, MAX_STREAM_SKIP_GRACE_SECONDS)

fun clampCrossfadeDurationSeconds(seconds: Int): Int = seconds.coerceIn(MIN_CROSSFADE_DURATION_SECONDS, MAX_CROSSFADE_DURATION_SECONDS)

data class PlaybackModesSnapshot(
    val shuffle: Boolean,
    val repeat: RepeatMode,
    val applyRepeatToPlayer: Boolean,
)

/** Pure restore of Now Playing shuffle/repeat after MediaController connect. */
object PlaybackModeRestore {
    fun resolve(
        settings: PlaybackSettings,
        hasLiveSession: Boolean,
        liveRepeat: RepeatMode,
        liveShuffle: Boolean = settings.lastShuffleEnabled,
    ): PlaybackModesSnapshot =
        resolve(
            rememberShuffle = settings.rememberShuffleOnLaunch,
            rememberRepeat = settings.rememberRepeatOnLaunch,
            lastShuffle = settings.lastShuffleEnabled,
            lastRepeat = settings.lastRepeatMode,
            hasLiveSession = hasLiveSession,
            liveRepeat = liveRepeat,
            liveShuffle = liveShuffle,
        )

    fun resolve(
        rememberShuffle: Boolean,
        rememberRepeat: Boolean,
        lastShuffle: Boolean,
        lastRepeat: RepeatMode,
        hasLiveSession: Boolean,
        liveRepeat: RepeatMode,
        liveShuffle: Boolean = lastShuffle,
    ): PlaybackModesSnapshot {
        if (hasLiveSession) {
            return PlaybackModesSnapshot(
                shuffle = liveShuffle,
                repeat = liveRepeat,
                applyRepeatToPlayer = false,
            )
        }
        return PlaybackModesSnapshot(
            shuffle = rememberShuffle && lastShuffle,
            repeat = if (rememberRepeat) lastRepeat else RepeatMode.OFF,
            applyRepeatToPlayer = true,
        )
    }
}

/** Pure shuffle/repeat clears after a manual play or in-app skip. */
object PlaybackModeClear {
    /** Starting radio always disables shuffle and Repeat One; Repeat All remains intentional. */
    fun afterRadioStart(repeat: RepeatMode): Pair<Boolean, RepeatMode> = false to if (repeat == RepeatMode.ONE) RepeatMode.OFF else repeat

    fun afterManualPlay(
        shuffle: Boolean,
        repeat: RepeatMode,
        settings: PlaybackSettings,
    ): Pair<Boolean, RepeatMode> {
        val nextShuffle = if (settings.clearShuffleOnManualPlay) false else shuffle
        val nextRepeat =
            when (repeat) {
                RepeatMode.ALL -> if (settings.clearRepeatAllOnManualPlay) RepeatMode.OFF else repeat
                RepeatMode.ONE -> if (settings.clearRepeatOneOnManualPlay) RepeatMode.OFF else repeat
                RepeatMode.OFF -> RepeatMode.OFF
            }
        return nextShuffle to nextRepeat
    }

    fun afterSkip(
        shuffle: Boolean,
        repeat: RepeatMode,
        settings: PlaybackSettings,
    ): Pair<Boolean, RepeatMode> {
        val nextShuffle = if (settings.clearShuffleOnSkip) false else shuffle
        val nextRepeat =
            if (settings.clearRepeatOneOnSkip && repeat == RepeatMode.ONE) RepeatMode.OFF else repeat
        return nextShuffle to nextRepeat
    }
}

fun parseRepeatModeName(name: String?): RepeatMode = name?.let { runCatching { RepeatMode.valueOf(it) }.getOrNull() } ?: RepeatMode.OFF

fun clampVolumeBoostAmount(amount: Float): Float = amount.coerceIn(0f, 1f)

fun clampStereoGain(gain: Float): Float = gain.coerceIn(0f, 1f)

class PlaybackPreferencesRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.playbackDataStore)

    private object Keys {
        val VOLUME_BOOST_ENABLED = booleanPreferencesKey("volume_boost_enabled")
        val VOLUME_BOOST_AMOUNT = floatPreferencesKey("volume_boost_amount")
        val STEREO_LEFT_GAIN = floatPreferencesKey("stereo_left_gain")
        val STEREO_RIGHT_GAIN = floatPreferencesKey("stereo_right_gain")
        val REMEMBER_SHUFFLE_ON_LAUNCH = booleanPreferencesKey("remember_shuffle_on_launch")
        val REMEMBER_REPEAT_ON_LAUNCH = booleanPreferencesKey("remember_repeat_on_launch")
        val AUTOPLAY_ON_LAUNCH = booleanPreferencesKey("autoplay_on_launch")
        val LAST_SHUFFLE_ENABLED = booleanPreferencesKey("last_shuffle_enabled")
        val LAST_REPEAT_MODE = stringPreferencesKey("last_repeat_mode")
        val CLEAR_SHUFFLE_ON_MANUAL_PLAY = booleanPreferencesKey("clear_shuffle_on_manual_play")
        val CLEAR_REPEAT_ALL_ON_MANUAL_PLAY = booleanPreferencesKey("clear_repeat_all_on_manual_play")
        val CLEAR_REPEAT_ONE_ON_MANUAL_PLAY = booleanPreferencesKey("clear_repeat_one_on_manual_play")
        val CLEAR_SHUFFLE_ON_SKIP = booleanPreferencesKey("clear_shuffle_on_skip")
        val CLEAR_REPEAT_ONE_ON_SKIP = booleanPreferencesKey("clear_repeat_one_on_skip")
        val STREAM_SKIP_GRACE_SECONDS = intPreferencesKey("stream_skip_grace_seconds")
        val OPEN_NOW_PLAYING_ON_PLAY = booleanPreferencesKey("open_now_playing_on_play")
        val CROSSFADE_ENABLED = booleanPreferencesKey("crossfade_enabled")
        val CROSSFADE_DURATION_SECONDS = intPreferencesKey("crossfade_duration_seconds")
        val EQUALIZER_ENABLED = booleanPreferencesKey("equalizer_enabled")
        val EQUALIZER_DYNAMIC_ENABLED = booleanPreferencesKey("equalizer_dynamic_enabled")
        val EQUALIZER_BAND_COUNT = intPreferencesKey("equalizer_band_count")
        val EQUALIZER_BAND_GAINS = stringPreferencesKey("equalizer_band_gains")
        val EQUALIZER_PRESET_NAME = stringPreferencesKey("equalizer_preset_name")
        val EQUALIZER_DYNAMIC_RULES = stringPreferencesKey("equalizer_dynamic_rules")
        val OEM_SCREEN_OFF_CLEANUP_HINT_DISMISSED =
            booleanPreferencesKey("oem_screen_off_cleanup_hint_dismissed")
    }

    companion object {
        private val inMemoryEqualizerOverlay = MutableStateFlow<EqualizerSettings?>(null)
    }

    val oemScreenOffCleanupHintDismissed: Flow<Boolean> =
        dataStore.data.map { prefs ->
            prefs[Keys.OEM_SCREEN_OFF_CLEANUP_HINT_DISMISSED] ?: false
        }

    val settingsFlow: Flow<PlaybackSettings> =
        combine(dataStore.data, inMemoryEqualizerOverlay) { prefs, overlay ->
            val eqBandCount =
                (prefs[Keys.EQUALIZER_BAND_COUNT] ?: DEFAULT_EQUALIZER_BAND_COUNT)
                    .coerceIn(MIN_EQUALIZER_BANDS, MAX_EQUALIZER_BANDS)
            val persistedEq =
                EqualizerSettings(
                    enabled = prefs[Keys.EQUALIZER_ENABLED] ?: false,
                    dynamicEnabled = prefs[Keys.EQUALIZER_DYNAMIC_ENABLED] ?: true,
                    bandCount = eqBandCount,
                    bandGainsDb = decodeBandGains(prefs[Keys.EQUALIZER_BAND_GAINS], eqBandCount),
                    presetName = prefs[Keys.EQUALIZER_PRESET_NAME] ?: EQUALIZER_PRESET_FLAT,
                    dynamicRules = decodeDynamicRules(prefs[Keys.EQUALIZER_DYNAMIC_RULES]),
                )
            PlaybackSettings(
                volumeBoostEnabled = prefs[Keys.VOLUME_BOOST_ENABLED] ?: false,
                volumeBoostAmount = clampVolumeBoostAmount(prefs[Keys.VOLUME_BOOST_AMOUNT] ?: 0f),
                stereoLeftGain = clampStereoGain(prefs[Keys.STEREO_LEFT_GAIN] ?: 1f),
                stereoRightGain = clampStereoGain(prefs[Keys.STEREO_RIGHT_GAIN] ?: 1f),
                rememberShuffleOnLaunch = prefs[Keys.REMEMBER_SHUFFLE_ON_LAUNCH] ?: true,
                rememberRepeatOnLaunch = prefs[Keys.REMEMBER_REPEAT_ON_LAUNCH] ?: true,
                autoplayOnLaunch = prefs[Keys.AUTOPLAY_ON_LAUNCH] ?: false,
                lastShuffleEnabled = prefs[Keys.LAST_SHUFFLE_ENABLED] ?: false,
                lastRepeatMode = parseRepeatModeName(prefs[Keys.LAST_REPEAT_MODE]),
                clearShuffleOnManualPlay = prefs[Keys.CLEAR_SHUFFLE_ON_MANUAL_PLAY] ?: true,
                clearRepeatAllOnManualPlay = prefs[Keys.CLEAR_REPEAT_ALL_ON_MANUAL_PLAY] ?: false,
                clearRepeatOneOnManualPlay = prefs[Keys.CLEAR_REPEAT_ONE_ON_MANUAL_PLAY] ?: true,
                clearShuffleOnSkip = prefs[Keys.CLEAR_SHUFFLE_ON_SKIP] ?: false,
                clearRepeatOneOnSkip = prefs[Keys.CLEAR_REPEAT_ONE_ON_SKIP] ?: true,
                streamSkipGraceSeconds =
                    clampStreamSkipGraceSeconds(
                        prefs[Keys.STREAM_SKIP_GRACE_SECONDS] ?: DEFAULT_STREAM_SKIP_GRACE_SECONDS,
                    ),
                openNowPlayingOnPlay = prefs[Keys.OPEN_NOW_PLAYING_ON_PLAY] ?: true,
                crossfadeEnabled = prefs[Keys.CROSSFADE_ENABLED] ?: false,
                crossfadeDurationSeconds =
                    clampCrossfadeDurationSeconds(
                        prefs[Keys.CROSSFADE_DURATION_SECONDS] ?: DEFAULT_CROSSFADE_DURATION_SECONDS,
                    ),
                equalizerSettings =
                    if (overlay != null) {
                        if (persistedEq == overlay) {
                            inMemoryEqualizerOverlay.compareAndSet(overlay, null)
                        }
                        overlay
                    } else {
                        persistedEq
                    },
            )
        }.distinctUntilChanged()

    fun getCurrentEqualizerSettings(): EqualizerSettings? = inMemoryEqualizerOverlay.value

    fun setEqualizerSettingsLive(settings: EqualizerSettings) {
        inMemoryEqualizerOverlay.value = settings
    }

    suspend fun setVolumeBoostEnabled(enabled: Boolean) {
        dataStore.put(Keys.VOLUME_BOOST_ENABLED, enabled)
    }

    suspend fun disableVolumeBoost() {
        dataStore.edit { prefs ->
            prefs[Keys.VOLUME_BOOST_ENABLED] = false
            prefs[Keys.VOLUME_BOOST_AMOUNT] = 0f
        }
    }

    suspend fun setVolumeBoostAmount(amount: Float) {
        dataStore.put(Keys.VOLUME_BOOST_AMOUNT, clampVolumeBoostAmount(amount))
    }

    suspend fun setStereoLeftGain(gain: Float) {
        dataStore.put(Keys.STEREO_LEFT_GAIN, clampStereoGain(gain))
    }

    suspend fun setStereoRightGain(gain: Float) {
        dataStore.put(Keys.STEREO_RIGHT_GAIN, clampStereoGain(gain))
    }

    suspend fun resetStereoBalance() {
        dataStore.edit { prefs ->
            prefs[Keys.STEREO_LEFT_GAIN] = 1f
            prefs[Keys.STEREO_RIGHT_GAIN] = 1f
        }
    }

    suspend fun setRememberShuffleOnLaunch(enabled: Boolean) {
        dataStore.put(Keys.REMEMBER_SHUFFLE_ON_LAUNCH, enabled)
    }

    suspend fun setRememberRepeatOnLaunch(enabled: Boolean) {
        dataStore.put(Keys.REMEMBER_REPEAT_ON_LAUNCH, enabled)
    }

    suspend fun setAutoplayOnLaunch(enabled: Boolean) {
        dataStore.put(Keys.AUTOPLAY_ON_LAUNCH, enabled)
    }

    suspend fun setLastShuffleEnabled(enabled: Boolean) {
        dataStore.put(Keys.LAST_SHUFFLE_ENABLED, enabled)
    }

    suspend fun setLastRepeatMode(mode: RepeatMode) {
        dataStore.put(Keys.LAST_REPEAT_MODE, mode.name)
    }

    suspend fun setClearShuffleOnManualPlay(enabled: Boolean) {
        dataStore.put(Keys.CLEAR_SHUFFLE_ON_MANUAL_PLAY, enabled)
    }

    suspend fun setClearRepeatAllOnManualPlay(enabled: Boolean) {
        dataStore.put(Keys.CLEAR_REPEAT_ALL_ON_MANUAL_PLAY, enabled)
    }

    suspend fun setClearRepeatOneOnManualPlay(enabled: Boolean) {
        dataStore.put(Keys.CLEAR_REPEAT_ONE_ON_MANUAL_PLAY, enabled)
    }

    suspend fun setClearShuffleOnSkip(enabled: Boolean) {
        dataStore.put(Keys.CLEAR_SHUFFLE_ON_SKIP, enabled)
    }

    suspend fun setClearRepeatOneOnSkip(enabled: Boolean) {
        dataStore.put(Keys.CLEAR_REPEAT_ONE_ON_SKIP, enabled)
    }

    suspend fun setStreamSkipGraceSeconds(seconds: Int) {
        dataStore.put(
            Keys.STREAM_SKIP_GRACE_SECONDS,
            clampStreamSkipGraceSeconds(seconds),
        )
    }

    suspend fun setOpenNowPlayingOnPlay(enabled: Boolean) {
        dataStore.put(Keys.OPEN_NOW_PLAYING_ON_PLAY, enabled)
    }

    suspend fun setCrossfadeEnabled(enabled: Boolean) {
        dataStore.put(Keys.CROSSFADE_ENABLED, enabled)
    }

    suspend fun setCrossfadeDurationSeconds(seconds: Int) {
        dataStore.put(
            Keys.CROSSFADE_DURATION_SECONDS,
            clampCrossfadeDurationSeconds(seconds),
        )
    }

    suspend fun dismissOemScreenOffCleanupHint() {
        dataStore.put(Keys.OEM_SCREEN_OFF_CLEANUP_HINT_DISMISSED, true)
    }

    suspend fun setEqualizerSettings(settings: EqualizerSettings) {
        inMemoryEqualizerOverlay.value = settings
        dataStore.edit { prefs ->
            prefs[Keys.EQUALIZER_ENABLED] = settings.enabled
            prefs[Keys.EQUALIZER_DYNAMIC_ENABLED] = settings.dynamicEnabled
            prefs[Keys.EQUALIZER_BAND_COUNT] =
                settings.bandCount.coerceIn(MIN_EQUALIZER_BANDS, MAX_EQUALIZER_BANDS)
            prefs[Keys.EQUALIZER_BAND_GAINS] = encodeBandGains(settings.bandGainsDb)
            prefs[Keys.EQUALIZER_PRESET_NAME] = settings.presetName
            prefs[Keys.EQUALIZER_DYNAMIC_RULES] = encodeDynamicRules(settings.dynamicRules)
        }
    }

    suspend fun setDynamicEqualizerEnabled(enabled: Boolean) {
        inMemoryEqualizerOverlay.update { overlay -> overlay?.copy(dynamicEnabled = enabled) }
        dataStore.put(Keys.EQUALIZER_DYNAMIC_ENABLED, enabled)
    }

    suspend fun saveDynamicEqualizerRule(rule: DynamicEqualizerRule) {
        var updatedRules: List<DynamicEqualizerRule> = emptyList()
        dataStore.edit { prefs ->
            val currentRules = decodeDynamicRules(prefs[Keys.EQUALIZER_DYNAMIC_RULES]).toMutableList()
            val index =
                currentRules.indexOfFirst {
                    it.id == rule.id || (it.targetType == rule.targetType && it.targetKey == rule.targetKey)
                }
            if (index >= 0) {
                currentRules[index] = rule
            } else {
                currentRules.add(0, rule)
            }
            updatedRules = currentRules
            prefs[Keys.EQUALIZER_DYNAMIC_RULES] = encodeDynamicRules(currentRules)
        }
        inMemoryEqualizerOverlay.update { overlay -> overlay?.copy(dynamicRules = updatedRules) }
    }

    suspend fun removeDynamicEqualizerRule(ruleId: String) {
        var updatedRules: List<DynamicEqualizerRule> = emptyList()
        dataStore.edit { prefs ->
            val currentRules = decodeDynamicRules(prefs[Keys.EQUALIZER_DYNAMIC_RULES]).filterNot { it.id == ruleId }
            updatedRules = currentRules
            prefs[Keys.EQUALIZER_DYNAMIC_RULES] = encodeDynamicRules(currentRules)
        }
        inMemoryEqualizerOverlay.update { overlay -> overlay?.copy(dynamicRules = updatedRules) }
    }
}
