package com.bestiapop.android.service

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.bestiapop.android.BestiaPopApplication
import com.bestiapop.android.MainActivity
import com.bestiapop.android.R
import com.bestiapop.android.data.model.OfflineMessages
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.network.ConnectivityObserver
import com.bestiapop.android.data.network.GoogleVideoRange
import com.bestiapop.android.data.network.HttpClients
import com.bestiapop.android.data.preferences.MAX_VOLUME_BOOST_GAIN_MB
import com.bestiapop.android.data.preferences.PlaybackPreferencesRepository
import com.bestiapop.android.data.preferences.PlaybackSettings
import com.bestiapop.android.data.preferences.centerFrequenciesForBandCount
import com.bestiapop.android.data.preferences.clampStereoGain
import com.bestiapop.android.data.preferences.resolveActiveRule
import com.bestiapop.android.data.system.BACKGROUND_RESTRICTION_CONFIRM_MS
import com.bestiapop.android.data.system.BackgroundExecutionProbe
import com.bestiapop.android.data.util.CrashReporter
import com.bestiapop.android.data.util.MusicFileStore
import com.bestiapop.android.data.util.PlaybackDiagnostics
import com.bestiapop.android.service.library.BestiaPopMediaLibraryCallback
import com.bestiapop.android.service.library.MediaLibraryBrowseProvider
import com.bestiapop.android.ui.state.AudioVolumeCoordinator
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

private const val EXOPLAYER_MIN_BUFFER_MS = 15_000
private const val EXOPLAYER_MAX_BUFFER_MS = 35_000
private const val EXOPLAYER_METERED_MIN_BUFFER_MS = 10_000
private const val EXOPLAYER_METERED_MAX_BUFFER_MS = 20_000
private const val EXOPLAYER_BUFFER_FOR_PLAYBACK_MS = 250
private const val EXOPLAYER_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 500
private const val EXOPLAYER_TARGET_AUDIO_BUFFER_BYTES = 1024 * 1024 // 1 MB
private const val EXOPLAYER_METERED_TARGET_AUDIO_BUFFER_BYTES = 512 * 1024 // 512 KB

@OptIn(UnstableApi::class)
class MusicService : MediaLibraryService() {
    private var player: ExoPlayer? = null
    private var mediaLibrarySession: MediaLibrarySession? = null
    private var latestPlaybackSettings: PlaybackSettings = PlaybackSettings()
    private var appliedSettings = MusicServiceAppliedSettings(1f, 1f, 0)
    private var foregroundPromoteRetryScheduled = false
    private var foregroundPromoteRetryAttempts = 0
    private var lastPausedAtElapsedRealtime: Long = 0L
    private var pauseGraceJob: Job? = null
    private var crossfadeJob: Job? = null
    private var crossfadeFadeInEnabledForCurrentItem = false
    private var volumeReceiverRegistered = false
    private val volumeChangeReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) {
                val streamType =
                    intent?.getIntExtra(
                        AudioVolumeCoordinator.EXTRA_VOLUME_STREAM_TYPE,
                        AudioManager.STREAM_MUSIC,
                    )
                if (streamType == AudioManager.STREAM_MUSIC) {
                    applyBoost(latestPlaybackSettings)
                }
            }
        }
    private var restrictionNoticePosted = false
    private var restrictionConfirmJob: Job? = null
    private var appOpsWatcher: AppOpsManager.OnOpChangedListener? = null
    private var serviceWakeLock: PowerManager.WakeLock? = null
    private val equalizerAudioProcessor = EqualizerAudioProcessor()
    private val stereoBalanceProcessor = StereoBalanceAudioProcessor()
    private val audioStore by lazy { MusicFileStore(this) }
    private val libraryBrowseProvider by lazy {
        MediaLibraryBrowseProvider(
            repository = (application as BestiaPopApplication).musicRepository,
            scope = serviceScope,
        )
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var notificationProvider: RefreshingMediaNotificationProvider

    override fun onCreate() {
        super.onCreate()
        PlaybackDiagnostics.log(PlaybackDiagnostics.TAG_SERVICE, "MusicService.onCreate() starting")
        createPlaybackNotificationChannel()
        if (!volumeReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                volumeChangeReceiver,
                IntentFilter(AudioVolumeCoordinator.ACTION_VOLUME_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            volumeReceiverRegistered = true
        }
        watchBackgroundAppOps()
        maybeNotifyBackgroundRestriction("onCreate")
        notificationProvider =
            RefreshingMediaNotificationProvider(
                context = this,
                notificationId = PLAYBACK_NOTIFICATION_ID,
                channelId = PLAYBACK_CHANNEL_ID,
                channelNameResourceId = R.string.playback_notification_channel,
            ).apply { setSmallIcon(R.drawable.ic_stat_bestiapop) }
        setMediaNotificationProvider(notificationProvider)
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_ALWAYS)
        setForegroundServiceTimeoutMs(MediaSessionService.DEFAULT_FOREGROUND_SERVICE_TIMEOUT_MS)
        setListener(
            object : MediaSessionService.Listener {
                override fun onForegroundServiceStartNotAllowedException() {
                    handleForegroundServiceStartDenied()
                }
            },
        )
        val p = buildPlayer()
        player = p
        p.addListener(playerListener)

        val callback =
            BestiaPopMediaLibraryCallback(
                scope = serviceScope,
                application = application as BestiaPopApplication,
                audioStore = audioStore,
                browseProvider = libraryBrowseProvider,
                publishShuffleExtras = ::publishShuffleExtras,
                applyShuffleOrder = ::applyShuffleOrder,
            )
        mediaLibrarySession =
            MediaLibrarySession
                .Builder(this, p, callback)
                .setSessionActivity(mainActivityPendingIntent())
                .setBitmapLoader(CoilBitmapLoader(this, serviceScope))
                .build()

        val playbackPreferences = PlaybackPreferencesRepository(this)
        serviceScope.launch {
            var prevSettings: PlaybackSettings? = null
            playbackPreferences.settingsFlow.collectLatest { settings ->
                val prev = prevSettings
                latestPlaybackSettings = settings
                prevSettings = settings

                if (prev == null || prev.equalizerSettings != settings.equalizerSettings) {
                    applyEqualizer(settings)
                }
                if (prev == null || prev.stereoLeftGain != settings.stereoLeftGain || prev.stereoRightGain != settings.stereoRightGain) {
                    applyStereoBalance(settings)
                }
                if (prev == null || prev.volumeBoostEnabled != settings.volumeBoostEnabled ||
                    prev.volumeBoostAmount != settings.volumeBoostAmount
                ) {
                    applyBoost(settings)
                }
                if (prev == null || prev.crossfadeEnabled != settings.crossfadeEnabled ||
                    prev.crossfadeDurationSeconds != settings.crossfadeDurationSeconds
                ) {
                    updateCrossfadeLoop(restart = true)
                }
            }
        }
    }

    private var bufferingWatchdogJob: Job? = null
    private var lastRecoveryAttemptElapsedRealtime = 0L
    private var consecutiveRecoveryAttempts = 0

    private fun isAudioSinkOrHardwareError(error: PlaybackException): Boolean =
        error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED

    private fun recoverStuckBufferingPlayer() {
        val p = player ?: return
        val mediaId = p.currentMediaItem?.mediaId
        PlaybackDiagnostics.warn(
            PlaybackDiagnostics.TAG_SERVICE,
            "recoverStuckBufferingPlayer: attempting retry for stuck buffering item=$mediaId",
        )
        val runtime = (application as? BestiaPopApplication)?.playbackRuntime
        if (runtime?.onBufferingTimeout(mediaId) == true) {
            return
        }
        val currentIndex = p.currentMediaItemIndex
        val currentPosition = p.currentPosition.coerceAtLeast(0L)
        try {
            p.seekTo(currentIndex, currentPosition)
            p.prepare()
            p.play()
        } catch (e: Exception) {
            PlaybackDiagnostics.error(
                PlaybackDiagnostics.TAG_SERVICE,
                "recoverStuckBufferingPlayer: failed to recover: ${e.message}",
                e,
            )
        }
    }

    private fun recoverPlayerAfterError(error: PlaybackException) {
        if (!isAudioSinkOrHardwareError(error)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastRecoveryAttemptElapsedRealtime < 10_000L) {
            consecutiveRecoveryAttempts++
            if (consecutiveRecoveryAttempts > 2) {
                PlaybackDiagnostics.warn(
                    PlaybackDiagnostics.TAG_SERVICE,
                    "recoverPlayerAfterError: exceeded max consecutive recovery attempts ($consecutiveRecoveryAttempts), stopping recovery",
                )
                CrashReporter.recordNonFatal(
                    error,
                    mapOf(
                        "playback_phase" to "audio_sink_recovery_exceeded",
                        "error_code" to error.errorCode.toString(),
                        "error_code_name" to error.errorCodeName,
                        "consecutive_attempts" to consecutiveRecoveryAttempts.toString(),
                    ),
                )
                (application as? BestiaPopApplication)?.playbackRuntime?.onAudioSinkRecoveryExhausted()
                return
            }
        } else {
            consecutiveRecoveryAttempts = 1
        }
        lastRecoveryAttemptElapsedRealtime = now

        val p = player ?: return
        PlaybackDiagnostics.warn(
            PlaybackDiagnostics.TAG_SERVICE,
            "recoverPlayerAfterError: attempting audio sink / player recovery for error=${error.errorCodeName} (${error.errorCode})",
        )

        val currentItems = (0 until p.mediaItemCount).map { p.getMediaItemAt(it) }
        val currentIndex = p.currentMediaItemIndex
        val currentPosition = p.currentPosition.coerceAtLeast(0L)
        val playWhenReady = p.playWhenReady
        val savedRepeatMode = p.repeatMode
        val savedShuffleEnabled = p.shuffleModeEnabled
        val savedVolume = p.volume

        p.removeListener(playerListener)
        try {
            p.stop()
            p.release()
        } catch (e: Exception) {
            PlaybackDiagnostics.warn(PlaybackDiagnostics.TAG_SERVICE, "Error releasing dead player: ${e.message}")
        }

        val newPlayer =
            try {
                buildPlayer()
            } catch (e: Exception) {
                PlaybackDiagnostics.error(
                    PlaybackDiagnostics.TAG_SERVICE,
                    "recoverPlayerAfterError: failed to rebuild player: ${e.message}",
                    e,
                )
                return
            }
        player = newPlayer
        newPlayer.addListener(playerListener)
        newPlayer.repeatMode = savedRepeatMode
        newPlayer.shuffleModeEnabled = savedShuffleEnabled
        newPlayer.volume = savedVolume
        mediaLibrarySession?.player = newPlayer

        applyStereoBalance(latestPlaybackSettings)
        applyBoost(latestPlaybackSettings)

        if (currentItems.isNotEmpty()) {
            newPlayer.setMediaItems(currentItems, currentIndex, currentPosition)
            applyEqualizer(latestPlaybackSettings, currentItems.getOrNull(currentIndex))
            if (savedShuffleEnabled) {
                applyIdentityShuffleOrderIfEnabled()
            }
            newPlayer.prepare()
            if (playWhenReady) {
                newPlayer.play()
            }
        } else {
            applyEqualizer(latestPlaybackSettings, null)
        }
        updateWakeMode()
        updateCrossfadeLoop(restart = true)
    }

    private fun buildPlayer(): ExoPlayer {
        val audioAttributes =
            AudioAttributes
                .Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA)
                .build()

        val renderersFactory =
            object : DefaultRenderersFactory(this) {
                init {
                    setEnableDecoderFallback(true)
                    setMediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                        val decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                        if (mimeType.startsWith("audio/")) {
                            decoders.sortedWith(
                                compareBy { info ->
                                    audioCodecPriority(info.name, info.softwareOnly)
                                },
                            )
                        } else {
                            decoders
                        }
                    }
                }

                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink =
                    DefaultAudioSink
                        .Builder(context)
                        .setEnableFloatOutput(false)
                        .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                        .setAudioProcessors(arrayOf(equalizerAudioProcessor, stereoBalanceProcessor))
                        .build()
            }

        val connectivityObserver = ConnectivityObserver(this)
        val loadControl = DynamicMeteredLoadControl(isMetered = connectivityObserver::isMetered)

        val newPlayer =
            ExoPlayer
                .Builder(this)
                .setRenderersFactory(renderersFactory)
                .setLoadControl(loadControl)
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NONE)
                .setMediaSourceFactory(UserAgentMediaSourceFactory(this))
                .build()

        return newPlayer
    }

    private val playerListener =
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val p = player ?: return
                PlaybackDiagnostics.logPlayerState(
                    event = "ExoPlayer.onPlaybackStateChanged",
                    isPlaying = p.isPlaying,
                    playWhenReady = p.playWhenReady,
                    playbackState = playbackState,
                    currentMediaId = p.currentMediaItem?.mediaId,
                    positionMs = p.currentPosition,
                )
                updateWakeMode()
                updateCrossfadeLoop()
                if (playbackState == Player.STATE_BUFFERING) {
                    if (p.playWhenReady) {
                        acquireTransientWakeLock(BUFFERING_WAKE_LOCK_TIMEOUT_MS)
                        bufferingWatchdogJob?.cancel()
                        bufferingWatchdogJob =
                            serviceScope.launch {
                                delay(BUFFERING_WATCHDOG_TIMEOUT_MS)
                                val activePlayer = player ?: return@launch
                                if (activePlayer.playbackState == Player.STATE_BUFFERING && activePlayer.playWhenReady) {
                                    PlaybackDiagnostics.warn(
                                        PlaybackDiagnostics.TAG_SERVICE,
                                        "MusicService: Buffering watchdog timeout (>25s) in STATE_BUFFERING on item=${activePlayer.currentMediaItem?.mediaId}. Recovering player.",
                                    )
                                    recoverStuckBufferingPlayer()
                                }
                            }
                    }
                } else if (playbackState == Player.STATE_READY) {
                    bufferingWatchdogJob?.cancel()
                    bufferingWatchdogJob = null
                    if (p.isPlaying) {
                        releaseTransientWakeLock()
                    }
                    if (latestPlaybackSettings.volumeBoostEnabled && latestPlaybackSettings.volumeBoostAmount > 0f) {
                        applyBoost(latestPlaybackSettings)
                    }
                } else if (playbackState == Player.STATE_IDLE) {
                    bufferingWatchdogJob?.cancel()
                    bufferingWatchdogJob = null
                    releaseTransientWakeLock()
                } else if (playbackState == Player.STATE_ENDED) {
                    bufferingWatchdogJob?.cancel()
                    bufferingWatchdogJob = null
                    if (p.playWhenReady && p.mediaItemCount > 0) {
                        acquireTransientWakeLock(15_000L)
                    } else {
                        releaseTransientWakeLock()
                    }
                }
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                PlaybackDiagnostics.log(
                    PlaybackDiagnostics.TAG_SERVICE,
                    "ExoPlayer.onAudioSessionIdChanged: sessionId=$audioSessionId",
                )
            }

            override fun onPlayerError(error: PlaybackException) {
                PlaybackDiagnostics.logPlayerError(error, player?.currentMediaItem?.mediaId)
                releaseTransientWakeLock()
                recoverPlayerAfterError(error)
            }

            override fun onPlayWhenReadyChanged(
                playWhenReady: Boolean,
                reason: Int,
            ) {
                val p = player ?: return
                val reasonStr =
                    when (reason) {
                        Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER_REQUEST"
                        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "AUDIO_FOCUS_LOSS"
                        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "AUDIO_BECOMING_NOISY"
                        Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
                        Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_MEDIA_ITEM"
                        else -> "REASON_$reason"
                    }
                PlaybackDiagnostics.logPlayerState(
                    event = "ExoPlayer.onPlayWhenReadyChanged(playWhenReady=$playWhenReady, reason=$reasonStr)",
                    isPlaying = p.isPlaying,
                    playWhenReady = playWhenReady,
                    playbackState = p.playbackState,
                    currentMediaId = p.currentMediaItem?.mediaId,
                    positionMs = p.currentPosition,
                )
                foregroundPromoteRetryAttempts = 0
                persistPlaybackEngaged(isPlaybackEngaged())
                updateWakeMode()
                if (playWhenReady) {
                    pauseGraceJob?.cancel()
                    pauseGraceJob = null
                    lastPausedAtElapsedRealtime = 0L
                    (application as? BestiaPopApplication)?.playbackRuntime?.onPlaybackStartedFromService()
                } else {
                    bufferingWatchdogJob?.cancel()
                    bufferingWatchdogJob = null
                    releaseTransientWakeLock()
                    if (p.mediaItemCount > 0 && p.playbackState != Player.STATE_ENDED) {
                        lastPausedAtElapsedRealtime = SystemClock.elapsedRealtime()
                        pauseGraceJob?.cancel()
                        pauseGraceJob =
                            serviceScope.launch {
                                delay(PAUSE_GRACE_PERIOD_MS)
                                PlaybackDiagnostics.log(
                                    PlaybackDiagnostics.TAG_SERVICE,
                                    "MusicService: Pause grace period expired. Refreshing foreground status.",
                                )
                                triggerNotificationUpdate()
                                if (!isPlaybackEngaged()) {
                                    stopServiceAndClearForeground("pause grace period expired", notifyTaskRemoved = false)
                                }
                            }
                    } else {
                        pauseGraceJob?.cancel()
                        pauseGraceJob = null
                        lastPausedAtElapsedRealtime = 0L
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val p = player ?: return
                PlaybackDiagnostics.logPlayerState(
                    event = "ExoPlayer.onIsPlayingChanged(isPlaying=$isPlaying)",
                    isPlaying = isPlaying,
                    playWhenReady = p.playWhenReady,
                    playbackState = p.playbackState,
                    currentMediaId = p.currentMediaItem?.mediaId,
                    positionMs = p.currentPosition,
                )
                if (isPlaying) {
                    foregroundPromoteRetryAttempts = 0
                    releaseTransientWakeLock()
                    (application as? BestiaPopApplication)?.playbackRuntime?.onPlaybackStartedFromService()
                }
                persistPlaybackEngaged(isPlaybackEngaged())
                updateWakeMode()
                updateCrossfadeLoop()
            }

            override fun onMediaItemTransition(
                mediaItem: MediaItem?,
                reason: Int,
            ) {
                val p = player ?: return
                PlaybackDiagnostics.logMediaItemTransition(mediaItem, reason)
                applyEqualizer(latestPlaybackSettings, mediaItem)
                crossfadeFadeInEnabledForCurrentItem = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                if (latestPlaybackSettings.crossfadeEnabled) {
                    p.volume =
                        if (crossfadeFadeInEnabledForCurrentItem) {
                            0f
                        } else {
                            calculateCrossfadeVolume(
                                positionMs = p.currentPosition,
                                durationMs = p.duration,
                                crossfadeDurationSeconds = latestPlaybackSettings.crossfadeDurationSeconds,
                                applyFadeIn = false,
                            )
                        }
                }
                updateWakeMode()
                updateCrossfadeLoop(restart = true)
                if (p.playWhenReady) {
                    if (!p.isPlaying || p.playbackState != Player.STATE_READY) {
                        acquireTransientWakeLock(BUFFERING_WAKE_LOCK_TIMEOUT_MS)
                    } else {
                        releaseTransientWakeLock()
                    }
                }
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                applyEqualizer(
                    settings = latestPlaybackSettings,
                    mediaItem = player?.currentMediaItem,
                    explicitMetadata = mediaMetadata,
                )
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                    reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                ) {
                    crossfadeFadeInEnabledForCurrentItem = false
                }
                updateCrossfadeLoop(restart = true)
            }

            override fun onTimelineChanged(
                timeline: androidx.media3.common.Timeline,
                reason: Int,
            ) {
                PlaybackDiagnostics.log(
                    PlaybackDiagnostics.TAG_PLAYBACK,
                    "ExoPlayer.onTimelineChanged: windowCount=${timeline.windowCount}, reason=$reason",
                )
                applyIdentityShuffleOrderIfEnabled()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                PlaybackDiagnostics.log(
                    PlaybackDiagnostics.TAG_PLAYBACK,
                    "ExoPlayer.onShuffleModeEnabledChanged: shuffleModeEnabled=$shuffleModeEnabled",
                )
                if (shuffleModeEnabled) {
                    applyIdentityShuffleOrderIfEnabled()
                }
            }
        }

    private fun updateCrossfadeLoop(restart: Boolean = false) {
        val p = player ?: return
        if (!latestPlaybackSettings.crossfadeEnabled) {
            crossfadeJob?.cancel()
            crossfadeJob = null
            if (p.volume != 1f) {
                p.volume = 1f
            }
            return
        }
        if (!p.isPlaying) {
            crossfadeJob?.cancel()
            crossfadeJob = null
            val targetVolume =
                calculateCrossfadeVolume(
                    positionMs = p.currentPosition,
                    durationMs = p.duration,
                    crossfadeDurationSeconds = latestPlaybackSettings.crossfadeDurationSeconds,
                    applyFadeIn = crossfadeFadeInEnabledForCurrentItem,
                )
            if (shouldUpdateCrossfadeVolume(p.volume, targetVolume)) {
                p.volume = targetVolume
            }
            return
        }
        if (restart) {
            crossfadeJob?.cancel()
            crossfadeJob = null
        } else if (crossfadeJob?.isActive == true) {
            return
        }

        crossfadeJob =
            serviceScope.launch {
                while (isActive && p.isPlaying && latestPlaybackSettings.crossfadeEnabled) {
                    val positionMs = p.currentPosition
                    val durationMs = p.duration
                    val crossfadeDurationSeconds = latestPlaybackSettings.crossfadeDurationSeconds
                    val targetVolume =
                        calculateCrossfadeVolume(
                            positionMs = positionMs,
                            durationMs = durationMs,
                            crossfadeDurationSeconds = crossfadeDurationSeconds,
                            applyFadeIn = crossfadeFadeInEnabledForCurrentItem,
                        )
                    if (shouldUpdateCrossfadeVolume(p.volume, targetVolume)) {
                        p.volume = targetVolume
                    }
                    val fadeMs = (crossfadeDurationSeconds * 1000L).coerceIn(500L, 10000L)
                    if (durationMs > 1500L && positionMs >= 0L) {
                        val effectiveFadeMs = minOf(fadeMs, durationMs / 3).coerceAtLeast(500L)
                        val timeUntilFadeOut = (durationMs - effectiveFadeMs) - positionMs
                        if (positionMs in effectiveFadeMs until (durationMs - effectiveFadeMs) && timeUntilFadeOut > 100L) {
                            // Stable body of the track: volume is 1.0f. Cap sleep so long tracks re-sync drift/speed changes.
                            delay(minOf(timeUntilFadeOut, 5_000L))
                            continue
                        }
                    } else if (durationMs in 1L..1500L || positionMs < 0L) {
                        // Short track or negative position: avoid spinning at 25Hz.
                        delay(1000L)
                        continue
                    } else if (durationMs <= 0L && positionMs >= fadeMs) {
                        // Duration not yet known, but already reached 1.0f full volume: avoid spinning at 25Hz while metadata resolves.
                        delay(1000L)
                        continue
                    }
                    delay(40L)
                }
            }
    }

    private fun applyEqualizer(
        settings: PlaybackSettings,
        mediaItem: MediaItem? = player?.currentMediaItem,
        explicitMetadata: MediaMetadata? = null,
    ) {
        val eq = settings.equalizerSettings
        equalizerAudioProcessor.isEnabled = eq.enabled
        if (!eq.enabled) return

        val activeRule =
            if (eq.dynamicEnabled) {
                val itemMetadata = mediaItem?.mediaMetadata
                val fallbackItem =
                    (application as? BestiaPopApplication)
                        ?.playbackRuntime
                        ?.currentItem
                        ?.value
                val title =
                    itemMetadata?.title?.toString()?.takeIf { it.isNotBlank() }
                        ?: explicitMetadata?.title?.toString()?.takeIf { it.isNotBlank() }
                        ?: fallbackItem?.title.orEmpty()
                val artist =
                    itemMetadata?.artist?.toString()?.takeIf { it.isNotBlank() }
                        ?: explicitMetadata?.artist?.toString()?.takeIf { it.isNotBlank() }
                        ?: fallbackItem?.artist.orEmpty()
                val album =
                    itemMetadata?.albumTitle?.toString()?.takeIf { it.isNotBlank() }
                        ?: explicitMetadata?.albumTitle?.toString()?.takeIf { it.isNotBlank() }
                        ?: fallbackItem?.album.orEmpty()
                val trackMeta =
                    if (title.isNotEmpty() || artist.isNotEmpty() || album.isNotEmpty()) {
                        TrackIdentity(
                            title = title,
                            artist = artist,
                            album = album,
                        )
                    } else {
                        null
                    }
                if (trackMeta != null) {
                    resolveActiveRule(trackMeta, eq.dynamicRules)
                } else {
                    null
                }
            } else {
                null
            }

        val (bandCount, gains) =
            if (activeRule != null) {
                activeRule.bandCount to activeRule.bandGainsDb
            } else {
                eq.bandCount to eq.bandGainsDb
            }

        val freqs = centerFrequenciesForBandCount(bandCount)
        equalizerAudioProcessor.updateBands(freqs, gains)
    }

    private fun applyStereoBalance(settings: PlaybackSettings) {
        appliedSettings =
            appliedSettings.copy(
                leftGain = clampStereoGain(settings.stereoLeftGain),
                rightGain = clampStereoGain(settings.stereoRightGain),
            )
        stereoBalanceProcessor.leftGain = appliedSettings.leftGain
        stereoBalanceProcessor.rightGain = appliedSettings.rightGain
        publishAppliedSettings()
    }

    private fun isDeviceMusicVolumeAtMax(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return current >= max
    }

    private fun applyBoost(settings: PlaybackSettings) {
        val clampedAmount =
            if (settings.volumeBoostEnabled && isDeviceMusicVolumeAtMax()) {
                settings.volumeBoostAmount.coerceIn(0f, 1f)
            } else {
                0f
            }
        if (clampedAmount <= 0f) {
            stereoBalanceProcessor.boostGain = 1f
            appliedSettings = appliedSettings.copy(targetGainMb = 0)
            publishAppliedSettings()
            return
        }
        val gainMb = (clampedAmount * MAX_VOLUME_BOOST_GAIN_MB).toInt()
        appliedSettings = appliedSettings.copy(targetGainMb = gainMb)

        // Software boost via soft-saturation processor (always active and guaranteed across all HALs):
        // Maps 0f..1f amount to 1.0x..3.0x gain (+0 dB to +9.5 dB) with warm soft-knee saturation.
        stereoBalanceProcessor.boostGain = 1f + (clampedAmount * 2.0f)

        PlaybackDiagnostics.log(
            PlaybackDiagnostics.TAG_SERVICE,
            "applyBoost: soft-saturation boost active (boostGain=${stereoBalanceProcessor.boostGain})",
        )
        publishAppliedSettings()
    }

    private fun publishAppliedSettings() {
        MusicServiceSettingsProbe.publish(appliedSettings)
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        PlaybackDiagnostics.log(
            PlaybackDiagnostics.TAG_SERVICE,
            "MusicService.onStartCommand(intentAction=${intent?.action}, flags=$flags, startId=$startId)",
        )
        super.onStartCommand(intent, flags, startId)
        maybeNotifyBackgroundRestriction("onStartCommand")
        return START_NOT_STICKY
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        PlaybackDiagnostics.log(
            PlaybackDiagnostics.TAG_SERVICE,
            "MusicService.onGetSession(callerPackage=${controllerInfo.packageName}, uid=${controllerInfo.uid})",
        )
        return mediaLibrarySession
    }

    override fun onUpdateNotificationAsync(
        session: MediaSession,
        startInForegroundRequired: Boolean,
    ): ListenableFuture<Void?> {
        val p = player
        val isEngaged = isPlaybackEngaged()
        val calculatedForeground =
            playbackForegroundRequired(
                startInForegroundRequired = startInForegroundRequired,
                playWhenReady = p?.playWhenReady == true,
                mediaItemCount = p?.mediaItemCount ?: 0,
                playbackState = p?.playbackState ?: Player.STATE_IDLE,
                isWithinPauseGracePeriod = isWithinPauseGracePeriod(),
            )
        PlaybackDiagnostics.log(
            PlaybackDiagnostics.TAG_SERVICE,
            "MusicService.onUpdateNotificationAsync: media3StartForegroundRequired=$startInForegroundRequired, " +
                "calculatedForeground=$calculatedForeground, isPlaybackEngaged=$isEngaged, " +
                "isPlaying=${p?.isPlaying}, playWhenReady=${p?.playWhenReady}, items=${p?.mediaItemCount}, state=${p?.playbackState}",
        )
        maybeNotifyBackgroundRestriction("notification")
        return super.onUpdateNotificationAsync(session, calculatedForeground)
    }

    /**
     * Media3's default also requires [Player.isPlaying]. A Remote placeholder is intentionally
     * engaged while IDLE and resolving, so task removal must follow our play intent policy.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = player
        PlaybackDiagnostics.log(
            PlaybackDiagnostics.TAG_SERVICE,
            "MusicService.onTaskRemoved(rootIntent=${rootIntent?.action}): stopping playback and service, " +
                "isPlaying=${p?.isPlaying}, playWhenReady=${p?.playWhenReady}, items=${p?.mediaItemCount}, state=${p?.playbackState}",
        )
        try {
            p?.stop()
            p?.clearMediaItems()
        } catch (_: Exception) {
        }
        stopServiceAndClearForeground("task removed by user")
    }

    private fun stopServiceAndClearForeground(
        reason: String,
        notifyTaskRemoved: Boolean = true,
    ) {
        PlaybackDiagnostics.warn(
            PlaybackDiagnostics.TAG_SERVICE,
            "MusicService: Stopping service ($reason).",
        )
        persistPlaybackEngaged(false)
        pauseGraceJob?.cancel()
        pauseGraceJob = null
        lastPausedAtElapsedRealtime = 0L
        if (notifyTaskRemoved) {
            (application as? BestiaPopApplication)?.playbackRuntime?.onTaskRemovedNotEngaged()
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager?.cancel(PLAYBACK_NOTIFICATION_ID)
            notificationManager?.cancel(RESTRICTION_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
        pauseAllPlayersAndStopSelf()
        stopSelf()
    }

    override fun onDestroy() {
        PlaybackDiagnostics.warn(
            PlaybackDiagnostics.TAG_SERVICE,
            "MusicService.onDestroy() invoked! Releasing player and session.",
        )
        persistPlaybackEngaged(false)
        if (volumeReceiverRegistered) {
            runCatching { unregisterReceiver(volumeChangeReceiver) }
            volumeReceiverRegistered = false
        }
        stopWatchingBackgroundAppOps()
        releaseTransientWakeLock()
        serviceWakeLock = null
        clearListener()
        serviceScope.cancel()
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }

    private fun isRemoteMediaItem(item: MediaItem?): Boolean {
        if (item == null) return false
        val id = item.mediaId
        if (id.startsWith("http") || id.startsWith("remote:") || id.startsWith("remote://")) return true
        val scheme = item.localConfiguration?.uri?.scheme
        return scheme == "http" || scheme == "https"
    }

    private fun updateWakeMode() {
        val p = player ?: return
        val currentIsRemote = isRemoteMediaItem(p.currentMediaItem)
        val nextIndex = p.nextMediaItemIndex
        val nextIsRemote =
            if (nextIndex != C.INDEX_UNSET && nextIndex < p.mediaItemCount) {
                isRemoteMediaItem(p.getMediaItemAt(nextIndex))
            } else {
                false
            }
        p.setWakeMode(playbackWakeMode(currentIsRemote = currentIsRemote, nextIsRemote = nextIsRemote))
    }

    private fun acquireTransientWakeLock(timeoutMs: Long = BUFFERING_WAKE_LOCK_TIMEOUT_MS) {
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        try {
            val lock =
                serviceWakeLock ?: powerManager
                    .newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "BestiaPop:TransientTransition",
                    ).apply {
                        setReferenceCounted(false)
                        serviceWakeLock = this
                    }
            lock.acquire(timeoutMs)
            PlaybackDiagnostics.log(PlaybackDiagnostics.TAG_SERVICE, "MusicService: Acquired transient WakeLock (${timeoutMs}ms)")
        } catch (e: Exception) {
            PlaybackDiagnostics.warn(PlaybackDiagnostics.TAG_SERVICE, "Failed to acquire transient WakeLock: ${e.message}")
        }
    }

    private fun releaseTransientWakeLock() {
        try {
            val lock = serviceWakeLock
            if (lock != null && lock.isHeld) {
                lock.release()
                PlaybackDiagnostics.log(PlaybackDiagnostics.TAG_SERVICE, "MusicService: Released transient WakeLock")
            }
        } catch (_: Exception) {
        }
    }

    private fun isPlaybackEngaged(): Boolean {
        val p = player ?: return false
        return PlaybackServiceLifetimePolicy.isPlaybackEngaged(
            playWhenReady = p.playWhenReady,
            mediaItemCount = p.mediaItemCount,
            playbackState = p.playbackState,
        )
    }

    private fun isWithinPauseGracePeriod(): Boolean {
        val pausedAt = lastPausedAtElapsedRealtime
        if (pausedAt <= 0L) return false
        val elapsed = SystemClock.elapsedRealtime() - pausedAt
        return elapsed in 0L..PAUSE_GRACE_PERIOD_MS
    }

    private fun createPlaybackNotificationChannel() {
        val notificationManager = getSystemService(NotificationManager::class.java) ?: return
        val channelName = getString(R.string.playback_notification_channel)
        val existing = notificationManager.getNotificationChannel(PLAYBACK_CHANNEL_ID)
        if (existing == null) {
            val channel =
                NotificationChannel(
                    PLAYBACK_CHANNEL_ID,
                    channelName,
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.playback_notification_channel_description)
                    setShowBadge(false)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                }
            notificationManager.createNotificationChannel(channel)
        }
        if (notificationManager.getNotificationChannel(RESTRICTION_CHANNEL_ID) == null) {
            notificationManager.createNotificationChannel(
                NotificationChannel(
                    RESTRICTION_CHANNEL_ID,
                    getString(R.string.playback_restricted_notification_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = getString(R.string.playback_restricted_notification_text)
                    setShowBadge(true)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                },
            )
        }
    }

    private fun mainActivityPendingIntent(): PendingIntent {
        val intent =
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_NOW_PLAYING, true)
            }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun handleForegroundServiceStartDenied() {
        val lastNotif = if (::notificationProvider.isInitialized) notificationProvider.lastMediaNotification else null
        PlaybackDiagnostics.warn(
            PlaybackDiagnostics.TAG_SERVICE,
            "handleForegroundServiceStartDenied: Media3 foreground service start was DENIED! " +
                "isPlaying=${player?.isPlaying}, playWhenReady=${player?.playWhenReady}, state=${player?.playbackState}, " +
                "hasCachedNotification=${lastNotif != null}, retryAttempts=$foregroundPromoteRetryAttempts",
        )

        // Attempt direct Service.startForeground using cached MediaNotification.
        // On Android 14+, updating an active service via ServiceCompat.startForeground is permitted,
        // whereas Media3's internal ContextCompat.startForegroundService is rejected from background.
        if (lastNotif != null && isPlaybackEngaged()) {
            val fgsType =
                if (Build.VERSION.SDK_INT >= 29) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                }
            try {
                ServiceCompat.startForeground(
                    this,
                    lastNotif.notificationId,
                    lastNotif.notification,
                    fgsType,
                )
                PlaybackDiagnostics.log(
                    PlaybackDiagnostics.TAG_SERVICE,
                    "handleForegroundServiceStartDenied: successfully recovered foreground status directly",
                )
                foregroundPromoteRetryAttempts = 0
                return
            } catch (e: Exception) {
                PlaybackDiagnostics.error(
                    PlaybackDiagnostics.TAG_SERVICE,
                    "handleForegroundServiceStartDenied: direct startForeground recovery failed: ${e.message}",
                )
                try {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(lastNotif.notificationId, lastNotif.notification)
                } catch (_: Exception) {
                }
            }
        }

        CrashReporter.recordNonFatal(
            IllegalStateException("Media3 foreground service start was denied"),
            mapOf(
                "playback_phase" to "start_foreground",
                "play_when_ready" to (player?.playWhenReady?.toString() ?: "null"),
                "playback_state" to (player?.playbackState?.toString() ?: "null"),
            ),
        )
        if (BackgroundExecutionProbe.current(this).blocksBackgroundPlayback) {
            maybeNotifyBackgroundRestriction("startForegroundDenied")
            return
        }
        if (foregroundPromoteRetryScheduled ||
            foregroundPromoteRetryAttempts >= FOREGROUND_RETRY_DELAYS_MS.size ||
            !isPlaybackEngaged()
        ) {
            return
        }
        val retryDelay = FOREGROUND_RETRY_DELAYS_MS[foregroundPromoteRetryAttempts]
        foregroundPromoteRetryAttempts++
        foregroundPromoteRetryScheduled = true
        PlaybackDiagnostics.log(
            PlaybackDiagnostics.TAG_SERVICE,
            "handleForegroundServiceStartDenied: Scheduling retry attempt $foregroundPromoteRetryAttempts in ${retryDelay}ms",
        )
        serviceScope.launch {
            delay(retryDelay)
            foregroundPromoteRetryScheduled = false
            if (isPlaybackEngaged()) {
                PlaybackDiagnostics.log(
                    PlaybackDiagnostics.TAG_SERVICE,
                    "handleForegroundServiceStartDenied: Executing delayed notification refresh retry",
                )
                triggerNotificationUpdate()
            }
        }
    }

    private fun persistPlaybackEngaged(engaged: Boolean) {
        getSharedPreferences(PLAYBACK_LIFETIME_PREFS, MODE_PRIVATE).edit {
            putBoolean(KEY_PLAYBACK_ENGAGED, engaged)
        }
    }

    private fun wasPlaybackEngaged(): Boolean =
        getSharedPreferences(PLAYBACK_LIFETIME_PREFS, MODE_PRIVATE)
            .getBoolean(KEY_PLAYBACK_ENGAGED, false)

    private fun watchBackgroundAppOps() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val appOps = getSystemService(AppOpsManager::class.java) ?: return
        val watchedPackage = packageName
        val watcher =
            AppOpsManager.OnOpChangedListener { _, changedPackage ->
                if (changedPackage != null && changedPackage != watchedPackage) return@OnOpChangedListener
                serviceScope.launch { maybeNotifyBackgroundRestriction("appops") }
            }
        appOpsWatcher = watcher
        appOps.startWatchingMode(
            com.bestiapop.android.data.system.OPSTR_RUN_ANY_IN_BACKGROUND,
            packageName,
            watcher,
        )
    }

    private fun stopWatchingBackgroundAppOps() {
        val watcher = appOpsWatcher ?: return
        getSystemService(AppOpsManager::class.java)?.stopWatchingMode(watcher)
        appOpsWatcher = null
    }

    private fun maybeNotifyBackgroundRestriction(source: String) {
        val status = BackgroundExecutionProbe.current(this)
        if (!status.blocksBackgroundPlayback) {
            restrictionConfirmJob?.cancel()
            restrictionConfirmJob = null
            if (restrictionNoticePosted) {
                getSystemService(NotificationManager::class.java)
                    ?.cancel(RESTRICTION_NOTIFICATION_ID)
                restrictionNoticePosted = false
            }
            return
        }
        if (!isPlaybackEngaged() && !wasPlaybackEngaged()) return
        if (restrictionNoticePosted) return
        if (source == "startForegroundDenied") {
            postBackgroundRestrictionNotice(source)
            return
        }
        if (restrictionConfirmJob?.isActive == true) return
        restrictionConfirmJob =
            serviceScope.launch {
                delay(BACKGROUND_RESTRICTION_CONFIRM_MS)
                val confirmed = BackgroundExecutionProbe.current(this@MusicService)
                if (!confirmed.blocksBackgroundPlayback) return@launch
                if (!isPlaybackEngaged() && !wasPlaybackEngaged()) return@launch
                if (restrictionNoticePosted) return@launch
                postBackgroundRestrictionNotice(source)
            }
    }

    private fun postBackgroundRestrictionNotice(source: String) {
        restrictionNoticePosted = true
        PlaybackDiagnostics.warn(
            PlaybackDiagnostics.TAG_SERVICE,
            "MusicService: background execution blocked while engaged (source=$source)",
        )
        notifyBackgroundRestrictionBlockedForeground()
    }

    private fun notifyBackgroundRestrictionBlockedForeground() {
        val notificationManager = getSystemService(NotificationManager::class.java) ?: return
        val contentIntent =
            PendingIntent.getActivity(
                this,
                1,
                BackgroundExecutionProbe.applicationDetailsIntent(this, newTask = true),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val notification =
            Notification
                .Builder(this, RESTRICTION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_bestiapop)
                .setContentTitle(getString(R.string.playback_restricted_notification_title))
                .setContentText(getString(R.string.playback_restricted_notification_text))
                .setStyle(
                    Notification
                        .BigTextStyle()
                        .bigText(getString(R.string.playback_restricted_notification_text)),
                ).setContentIntent(contentIntent)
                .setAutoCancel(false)
                .setOngoing(true)
                .build()
        notificationManager.notify(RESTRICTION_NOTIFICATION_ID, notification)
    }

    companion object {
        internal fun audioCodecPriority(
            name: String,
            isSoftwareOnly: Boolean,
        ): Int {
            val isUnisoc = name.startsWith("c2.unisoc.") || name.startsWith("OMX.unisoc.")
            val isSoftware =
                isSoftwareOnly || name.startsWith("c2.android.") || name.startsWith("OMX.google.")
            return when {
                isSoftware && !isUnisoc -> 0
                !isSoftware && !isUnisoc -> 1
                else -> 2
            }
        }

        const val PLAYBACK_CHANNEL_ID = "playback_channel"
        const val PLAYBACK_NOTIFICATION_ID = 1001
        const val EXTRA_OPEN_NOW_PLAYING = "com.bestiapop.android.OPEN_NOW_PLAYING"
        const val ACTION_SET_SHUFFLE_ORDER = "com.bestiapop.android.SET_SHUFFLE_ORDER"
        const val EXTRA_SHUFFLE_ORDER = "shuffle_order"
        const val EXTRA_SHUFFLE_ENABLED = "shuffle_enabled"
        const val PAUSE_GRACE_PERIOD_MS = 10 * 60 * 1000L
        const val BUFFERING_WAKE_LOCK_TIMEOUT_MS = 30_000L
        const val BUFFERING_WATCHDOG_TIMEOUT_MS = 25_000L

        private val FOREGROUND_RETRY_DELAYS_MS = longArrayOf(750L, 2_000L, 5_000L)
        private const val PLAYBACK_LIFETIME_PREFS = "playback_lifetime"
        private const val KEY_PLAYBACK_ENGAGED = "engaged"
        private const val RESTRICTION_NOTIFICATION_ID = 1002
        const val RESTRICTION_CHANNEL_ID = "playback_restricted_channel"

        fun shuffleOrderFromPlayer(player: Player): IntArray? {
            if (!player.shuffleModeEnabled) return null
            val timeline = player.currentTimeline
            val n = timeline.windowCount
            if (n <= 0) return null
            val order = IntArray(n)
            var idx = timeline.getFirstWindowIndex(true)
            var i = 0
            while (idx != C.INDEX_UNSET && i < n) {
                order[i++] = idx
                idx = timeline.getNextWindowIndex(idx, Player.REPEAT_MODE_OFF, true)
            }
            return if (i == n) order else null
        }
    }

    private fun applyIdentityShuffleOrderIfEnabled() {
        val p = player ?: return
        if (!p.shuffleModeEnabled) return
        val count = p.mediaItemCount
        if (count > 0) {
            val identity = IntArray(count) { it }
            try {
                p.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(identity, 0L))
            } catch (e: Exception) {
                PlaybackDiagnostics.warn(
                    PlaybackDiagnostics.TAG_SERVICE,
                    "Failed to apply identity shuffle order: ${e.message}",
                )
            }
        }
    }

    private fun applyShuffleOrder(
        indices: IntArray?,
        explicitEnabled: Boolean? = null,
    ) {
        val p = player ?: return
        val enabled = explicitEnabled ?: (indices != null && indices.isNotEmpty())
        if (!enabled) {
            p.shuffleModeEnabled = false
            publishShuffleExtras()
            return
        }
        p.shuffleModeEnabled = true
        applyIdentityShuffleOrderIfEnabled()
        publishShuffleExtras()
    }

    private fun publishShuffleExtras() {
        val session = mediaLibrarySession ?: return
        val extras = Bundle()
        val p = player
        if (p != null && p.shuffleModeEnabled) {
            shuffleOrderFromPlayer(p)?.let { extras.putIntArray(EXTRA_SHUFFLE_ORDER, it) }
        }
        session.setSessionExtras(extras)
    }
}

/**
 * Builds media sources with a per-item HTTP User-Agent when [StreamPlaybackTag] is set.
 * Local file / content URIs bypass network and caching layers, reusing a shared [DefaultMediaSourceFactory].
 */
@UnstableApi
internal class UserAgentMediaSourceFactory(
    private val context: Context,
) : MediaSource.Factory {
    private val extractorsFactory = DefaultExtractorsFactory()
    private val localDataSourceFactory = DefaultDataSource.Factory(context)
    private val localMediaSourceFactory = DefaultMediaSourceFactory(localDataSourceFactory, extractorsFactory)
    private val remoteMediaSourceFactories = java.util.concurrent.ConcurrentHashMap<String, MediaSource.Factory>()

    private var drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider? = null
    private var loadErrorHandlingPolicy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy? = null

    override fun setDrmSessionManagerProvider(
        drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider,
    ): MediaSource.Factory {
        this.drmSessionManagerProvider = drmSessionManagerProvider
        localMediaSourceFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        for (factory in remoteMediaSourceFactories.values) {
            factory.setDrmSessionManagerProvider(drmSessionManagerProvider)
        }
        return this
    }

    override fun setLoadErrorHandlingPolicy(
        loadErrorHandlingPolicy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy,
    ): MediaSource.Factory {
        this.loadErrorHandlingPolicy = loadErrorHandlingPolicy
        localMediaSourceFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        for (factory in remoteMediaSourceFactories.values) {
            factory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
        }
        return this
    }

    override fun getSupportedTypes(): IntArray = intArrayOf(C.CONTENT_TYPE_OTHER, C.CONTENT_TYPE_HLS, C.CONTENT_TYPE_DASH)

    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val uri = mediaItem.localConfiguration?.uri
        if (!isRemoteUri(uri)) {
            return localMediaSourceFactory.createMediaSource(mediaItem)
        }

        val tag = mediaItem.streamPlaybackTag()
        val userAgent = tag?.userAgent?.trim().orEmpty()
        val cacheKey =
            tag
                ?.videoId
                ?.takeIf { it.isNotBlank() }
                ?.let { vid ->
                    com.bestiapop.android.data.stream.BestiaPopMediaCache
                        .cacheKey(vid, uri?.toString())
                }

        val effectiveMediaItem =
            if (!cacheKey.isNullOrBlank() && mediaItem.localConfiguration?.customCacheKey.isNullOrBlank()) {
                mediaItem.buildUpon().setCustomCacheKey(cacheKey).build()
            } else {
                mediaItem
            }

        if (!cacheKey.isNullOrBlank()) {
            GoogleVideoRange
                .remainingLength(uri?.host, uri?.getQueryParameter("clen"), 0L)
                ?.let { expectedClen ->
                    com.bestiapop.android.data.stream.BestiaPopMediaCache
                        .evictTruncatedEntryIfNeeded(context, cacheKey, expectedClen)
                }
        }

        val factory =
            remoteMediaSourceFactories.computeIfAbsent(userAgent) { ua ->
                val httpFactory =
                    DefaultHttpDataSource
                        .Factory()
                        .setConnectTimeoutMs(15000)
                        .setReadTimeoutMs(20000)
                if (ua.isNotBlank()) {
                    httpFactory.setUserAgent(ua)
                }
                val upstreamFactory = DefaultDataSource.Factory(context, httpFactory)
                val dataSourceFactory = GoogleVideoBoundedDataSourceFactory(upstreamFactory)
                val cachedFactory =
                    com.bestiapop.android.data.stream.BestiaPopMediaCache
                        .createCacheDataSourceFactory(context, dataSourceFactory)
                val newFactory = DefaultMediaSourceFactory(cachedFactory, extractorsFactory)
                drmSessionManagerProvider?.let { newFactory.setDrmSessionManagerProvider(it) }
                loadErrorHandlingPolicy?.let { newFactory.setLoadErrorHandlingPolicy(it) }
                newFactory
            }

        return factory.createMediaSource(effectiveMediaItem)
    }

    internal fun remoteFactoryCount(): Int = remoteMediaSourceFactories.size

    private fun isRemoteUri(uri: Uri?): Boolean {
        if (uri == null) return false
        val scheme = uri.scheme?.lowercase() ?: return false
        return scheme == "http" || scheme == "https"
    }
}

internal fun shouldResumeAfterStickyRestart(
    intentNull: Boolean,
    wasEngaged: Boolean,
): Boolean = false

/** Local files: AudioTrack holds the native lock; a Java WakeLock trips OEM killers. */
@OptIn(UnstableApi::class)
internal fun playbackWakeMode(
    currentIsRemote: Boolean,
    nextIsRemote: Boolean = false,
): Int = if (currentIsRemote) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE

internal fun playbackForegroundRequired(
    startInForegroundRequired: Boolean,
    playWhenReady: Boolean,
    mediaItemCount: Int,
    playbackState: Int,
    isWithinPauseGracePeriod: Boolean = false,
): Boolean =
    startInForegroundRequired ||
        (playWhenReady && mediaItemCount > 0) ||
        (isWithinPauseGracePeriod && mediaItemCount > 0 && playbackState != Player.STATE_ENDED)

@OptIn(UnstableApi::class)
internal fun boundGoogleVideoRequest(dataSpec: DataSpec): DataSpec {
    val uri = dataSpec.uri
    val scheme = uri.scheme
    if ((scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
        HttpClients.isOfflineMode()
    ) {
        throw IOException(OfflineMessages.blockedByUser)
    }
    val remainingLength =
        googleVideoBoundedLength(
            host = uri.host,
            contentLengthParam = uri.getQueryParameter("clen"),
            position = dataSpec.position,
            requestedLength = dataSpec.length,
        ) ?: return dataSpec
    return dataSpec.subrange(0L, remainingLength)
}

/**
 * Bounds initial `googlevideo.com` requests below `clen` so the CDN does not reject a single
 * full-entity GET, while seamlessly fetching the remaining tail byte(s) and reporting the true
 * content length to [CacheDataSource] so `SimpleCache` does not truncate the final audio sample.
 */
@OptIn(UnstableApi::class)
internal class GoogleVideoBoundedDataSourceFactory(
    private val upstreamFactory: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = GoogleVideoBoundedDataSource(upstreamFactory.createDataSource())
}

@OptIn(UnstableApi::class)
internal class GoogleVideoBoundedDataSource(
    private val upstream: DataSource,
) : DataSource {
    private var pendingTailSpec: DataSpec? = null

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        pendingTailSpec = null
        val boundedSpec = boundGoogleVideoRequest(dataSpec)
        val fullRemaining =
            if (dataSpec.position == 0L &&
                dataSpec.length == C.LENGTH_UNSET.toLong() &&
                boundedSpec.length > 0L
            ) {
                GoogleVideoRange.remainingLength(
                    dataSpec.uri.host,
                    dataSpec.uri.getQueryParameter("clen"),
                    0L,
                )
            } else {
                null
            }
        val openedLength = upstream.open(boundedSpec)
        if (fullRemaining != null &&
            boundedSpec.length < fullRemaining &&
            openedLength == boundedSpec.length
        ) {
            pendingTailSpec = dataSpec.subrange(boundedSpec.length, fullRemaining - boundedSpec.length)
            return fullRemaining
        }
        return openedLength
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        val bytesRead = upstream.read(buffer, offset, length)
        if (bytesRead != C.RESULT_END_OF_INPUT) return bytesRead
        val tailSpec = pendingTailSpec ?: return C.RESULT_END_OF_INPUT
        pendingTailSpec = null
        upstream.close()
        upstream.open(tailSpec)
        return upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        pendingTailSpec = null
        upstream.close()
    }
}

@OptIn(UnstableApi::class)
internal class DynamicMeteredLoadControl(
    private val isMetered: () -> Boolean,
) : LoadControl {
    private val sharedAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)

    private val unmetered =
        DefaultLoadControl
            .Builder()
            .setAllocator(sharedAllocator)
            .setBufferDurationsMs(
                EXOPLAYER_MIN_BUFFER_MS,
                EXOPLAYER_MAX_BUFFER_MS,
                EXOPLAYER_BUFFER_FOR_PLAYBACK_MS,
                EXOPLAYER_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            ).setTargetBufferBytes(EXOPLAYER_TARGET_AUDIO_BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

    private val metered =
        DefaultLoadControl
            .Builder()
            .setAllocator(sharedAllocator)
            .setBufferDurationsMs(
                EXOPLAYER_METERED_MIN_BUFFER_MS,
                EXOPLAYER_METERED_MAX_BUFFER_MS,
                EXOPLAYER_BUFFER_FOR_PLAYBACK_MS,
                EXOPLAYER_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            ).setTargetBufferBytes(EXOPLAYER_METERED_TARGET_AUDIO_BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

    private fun active(): DefaultLoadControl = if (isMetered()) metered else unmetered

    override fun onPrepared(playerId: PlayerId) {
        unmetered.onPrepared(playerId)
        metered.onPrepared(playerId)
    }

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>,
    ) {
        unmetered.onTracksSelected(parameters, trackGroups, trackSelections)
        metered.onTracksSelected(parameters, trackGroups, trackSelections)
    }

    override fun onStopped(playerId: PlayerId) {
        unmetered.onStopped(playerId)
        metered.onStopped(playerId)
    }

    override fun onReleased(playerId: PlayerId) {
        unmetered.onReleased(playerId)
        metered.onReleased(playerId)
    }

    override fun getAllocator(playerId: PlayerId): Allocator = sharedAllocator

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = active().getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = active().retainBackBufferFromKeyframe(playerId)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean = active().shouldContinueLoading(parameters)

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long,
    ): Boolean = active().shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean = active().shouldStartPlayback(parameters)
}

internal fun googleVideoBoundedLength(
    host: String?,
    contentLengthParam: String?,
    position: Long,
    requestedLength: Long,
): Long? {
    if (requestedLength != C.LENGTH_UNSET.toLong()) return null
    val remaining =
        GoogleVideoRange.remainingLength(
            host,
            contentLengthParam,
            position,
        ) ?: return null
    return if (position == 0L && remaining > 1L) remaining - 1L else remaining
}
