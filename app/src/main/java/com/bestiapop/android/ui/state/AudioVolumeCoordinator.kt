package com.bestiapop.android.ui.state

import android.media.AudioManager
import com.bestiapop.android.data.preferences.PlaybackPreferencesRepository
import com.bestiapop.android.data.preferences.PlaybackSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coordinator for audio volume calculations, volume boost HUD auto-hide timeouts,
 * hardware volume key interception, and stereo balance controls.
 * Keeps [com.bestiapop.android.ui.MusicPlayerViewModel] lean.
 */
class AudioVolumeCoordinator(
    private val audioManager: AudioManager,
    private val playbackPreferences: PlaybackPreferencesRepository,
    private val scope: CoroutineScope,
    private val isBoostPrefEnabled: () -> Boolean,
    private val getPlaybackSettings: () -> PlaybackSettings,
) {
    companion object {
        const val VOLUME_BOOST_STEP = 0.10f
        const val VOLUME_BOOST_HUD_DURATION_MS = 2000L
        const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    }

    private val _volumeLevel = MutableStateFlow(getDeviceVolumeRatio())
    val volumeLevel: StateFlow<Float> = _volumeLevel.asStateFlow()

    private val _volumeBoostHudVisible = MutableStateFlow(false)
    val volumeBoostHudVisible: StateFlow<Boolean> = _volumeBoostHudVisible.asStateFlow()

    private var hudHideJob: Job? = null
    private var handledVolumeUpAction = false
    private var handledVolumeDownAction = false
    private var pendingBoostAmount: Float? = null

    private fun currentBoostAmount(): Float = (pendingBoostAmount ?: getPlaybackSettings().volumeBoostAmount).coerceIn(0f, 1f)

    private fun levelForBoost(boostAmount: Float): Float {
        val deviceRatio = getDeviceVolumeRatio().coerceAtMost(1f)
        return if (isBoostPrefEnabled() && boostAmount > 0.001f && deviceRatio >= 0.999f) {
            1f + boostAmount
        } else {
            deviceRatio
        }
    }

    fun getDeviceVolumeRatio(): Float {
        val current = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return (current.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    fun refreshDeviceVolume() {
        val deviceRatio = getDeviceVolumeRatio()
        if (!isBoostPrefEnabled() || currentBoostAmount() <= 0.001f || deviceRatio < 0.999f) {
            _volumeLevel.value = deviceRatio
        }
    }

    fun setSystemVolumeRatio(systemRatio: Float) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val targetVolume = (systemRatio.coerceIn(0f, 1f) * max).toInt().coerceIn(0, max)
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
        } catch (_: Exception) {
        }
    }

    fun setVolume(ratio: Float) {
        val boostEnabled = isBoostPrefEnabled()
        val clamped = if (boostEnabled) ratio.coerceIn(0f, 2f) else ratio.coerceIn(0f, 1f)
        val systemRatio = clamped.coerceAtMost(1f)
        setSystemVolumeRatio(systemRatio)

        val boostAmount = if (boostEnabled && clamped > 1f) (clamped - 1f).coerceIn(0f, 1f) else 0f
        if (boostEnabled) {
            pendingBoostAmount = boostAmount
            _volumeLevel.value = clamped
            scope.launch { playbackPreferences.setVolumeBoostAmount(boostAmount) }
        } else {
            pendingBoostAmount = 0f
            _volumeLevel.value = systemRatio
            if (getPlaybackSettings().volumeBoostAmount > 0.001f) {
                scope.launch { playbackPreferences.setVolumeBoostAmount(0f) }
            }
        }
    }

    fun setVolumeBoostAmount(amount: Float) {
        val clamped = amount.coerceIn(0f, 1f)
        pendingBoostAmount = clamped
        if (isBoostPrefEnabled()) {
            _volumeLevel.value = levelForBoost(clamped)
        }
        scope.launch { playbackPreferences.setVolumeBoostAmount(clamped) }
    }

    fun setVolumeBoostEnabled(enabled: Boolean) {
        scope.launch {
            val deviceRatio = getDeviceVolumeRatio().coerceAtMost(1f)
            if (enabled) {
                playbackPreferences.setVolumeBoostEnabled(true)
                var amount = currentBoostAmount()
                if (amount <= 0f) {
                    amount = 0.20f
                    pendingBoostAmount = amount
                    playbackPreferences.setVolumeBoostAmount(amount)
                }
                _volumeLevel.value = if (deviceRatio >= 0.999f) 1f + amount else deviceRatio
            } else {
                pendingBoostAmount = 0f
                playbackPreferences.disableVolumeBoost()
                _volumeLevel.value = deviceRatio
            }
        }
    }

    fun restoreVolumeBoost(settings: PlaybackSettings) {
        pendingBoostAmount = null
        if (!settings.volumeBoostEnabled) {
            if (_volumeLevel.value > 1f) {
                _volumeLevel.value = getDeviceVolumeRatio().coerceAtMost(1f)
            }
            return
        }
        val amount = settings.volumeBoostAmount.coerceIn(0f, 1f)
        _volumeLevel.value = levelForBoost(amount)
    }

    fun showVolumeBoostHud() {
        hudHideJob?.cancel()
        _volumeBoostHudVisible.value = true
        hudHideJob =
            scope.launch {
                delay(VOLUME_BOOST_HUD_DURATION_MS)
                _volumeBoostHudVisible.value = false
            }
    }

    fun hideVolumeBoostHud() {
        hudHideJob?.cancel()
        _volumeBoostHudVisible.value = false
    }

    fun handleVolumeUp(): Boolean {
        if (!isBoostPrefEnabled()) {
            handledVolumeUpAction = false
            return false
        }

        val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        if (currentVol < maxVol) {
            // Let the system step STREAM_MUSIC toward max without abruptly zeroing active software boost.
            handledVolumeUpAction = false
            refreshDeviceVolume()
            return false
        }

        handledVolumeUpAction = true
        val currentBoost = currentBoostAmount()
        val newBoost = (currentBoost + VOLUME_BOOST_STEP).coerceIn(0f, 1f)
        pendingBoostAmount = newBoost
        val newRatio = 1f + newBoost
        _volumeLevel.value = newRatio
        scope.launch { playbackPreferences.setVolumeBoostAmount(newBoost) }
        showVolumeBoostHud()
        return true
    }

    fun handleVolumeDown(): Boolean {
        if (!isBoostPrefEnabled()) {
            hideVolumeBoostHud()
            handledVolumeDownAction = false
            return false
        }

        val currentBoost = currentBoostAmount()
        if (currentBoost > 0.001f) {
            handledVolumeDownAction = true
            val newBoost = (currentBoost - VOLUME_BOOST_STEP).coerceAtLeast(0f)
            pendingBoostAmount = newBoost
            scope.launch { playbackPreferences.setVolumeBoostAmount(newBoost) }
            _volumeLevel.value = if (newBoost > 0.001f) 1f + newBoost else getDeviceVolumeRatio()
            showVolumeBoostHud()
            return true
        }

        hideVolumeBoostHud()
        handledVolumeDownAction = false
        return false
    }

    fun consumeVolumeUpAction(): Boolean {
        val wasHandled = handledVolumeUpAction
        handledVolumeUpAction = false
        return wasHandled
    }

    fun consumeVolumeDownUpAction(): Boolean {
        val wasHandled = handledVolumeDownAction
        handledVolumeDownAction = false
        return wasHandled
    }

    fun isVolumeBoostActive(): Boolean = isBoostPrefEnabled() && _volumeLevel.value > 1.0f

    fun setStereoLeftGain(gain: Float) {
        scope.launch { playbackPreferences.setStereoLeftGain(gain) }
    }

    fun setStereoRightGain(gain: Float) {
        scope.launch { playbackPreferences.setStereoRightGain(gain) }
    }

    fun resetStereoBalance() {
        scope.launch {
            playbackPreferences.setStereoLeftGain(1f)
            playbackPreferences.setStereoRightGain(1f)
        }
    }
}
