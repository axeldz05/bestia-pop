package com.bestiapop.android

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.os.Build
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.imageLoader
import coil.memory.MemoryCache
import com.bestiapop.android.data.db.AppDatabase
import com.bestiapop.android.data.model.DownloadLane
import com.bestiapop.android.data.model.lane
import com.bestiapop.android.data.preferences.DownloadPreferencesRepository
import com.bestiapop.android.data.repository.MusicRepository
import com.bestiapop.android.data.util.CrashReporter
import com.bestiapop.android.data.util.PlaybackDiagnostics
import com.bestiapop.android.domain.radio.RadioEngine
import com.bestiapop.android.domain.radio.createBestiaPopRadioEngine
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.service.IdentifyExecutionLauncher
import com.bestiapop.android.service.OnlineDownloadServiceLauncher
import com.bestiapop.android.service.PlaybackRuntime
import com.bestiapop.android.service.ProcessDownloadCoordinator
import com.bestiapop.android.service.ProcessDownloadRuntime
import com.bestiapop.android.service.ProcessIdentifyRuntime
import com.bestiapop.android.service.ProcessSaveWhileListeningCoordinator
import com.bestiapop.android.ui.theme.DynamicThemeEngine
import com.google.firebase.crashlytics.FirebaseCrashlytics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

class BestiaPopApplication :
    Application(),
    ImageLoaderFactory {
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val playlistTargetMutexes = ConcurrentHashMap<Long, Mutex>()

    internal fun launchProcessWork(block: suspend () -> Unit) {
        processScope.launch { block() }
    }

    val musicRepository: MusicRepository by lazy {
        MusicRepository(this)
    }

    val radioEngine: RadioEngine by lazy { createBestiaPopRadioEngine() }

    internal val processDownloads: ProcessDownloadCoordinator by lazy {
        ProcessDownloadCoordinator.create(
            context = this,
            scope = processScope,
            onPlaylistTargetCompleted = { target, song ->
                val mutex = playlistTargetMutexes.computeIfAbsent(target.playlistId) { Mutex() }
                mutex.withLock {
                    val pendingTracks = musicRepository.getPlaylistPendingTracks(target.playlistId)
                    val targetKeys =
                        (TrackMatchKeys.candidateMatchKeys(target.identity) + TrackMatchKeys.candidateMatchKeys(song)).toSet()
                    val matchedPending =
                        pendingTracks.firstOrNull { pending ->
                            TrackMatchKeys.candidateMatchKeys(pending).any { it in targetKeys }
                        }
                    val existingSongIds =
                        musicRepository.getPlaylistSongsOrdered(target.playlistId).mapTo(HashSet()) { it.id }
                    if (song.id !in existingSongIds) {
                        if (matchedPending != null) {
                            musicRepository.addSongToPlaylist(target.playlistId, song.id, position = matchedPending.position)
                        } else {
                            musicRepository.addSongToPlaylist(target.playlistId, song.id)
                        }
                    }
                    musicRepository.removePlaylistPendingTrack(
                        playlistId = target.playlistId,
                        artist = matchedPending?.artist ?: target.identity.artist,
                        title = matchedPending?.title ?: target.identity.title,
                    )
                }
            },
        )
    }

    internal val processDownloadRuntime: ProcessDownloadRuntime by lazy {
        ProcessDownloadRuntime.create(
            context = this,
            scope = processScope,
            repository = musicRepository,
            processDownloads = processDownloads,
            acquireExecutionLease = { source ->
                val allowMetered =
                    if (source.lane == DownloadLane.AUTOSAVE) {
                        DownloadPreferencesRepository(this@BestiaPopApplication)
                            .settingsFlow
                            .first()
                            .downloadOnMeteredNetwork
                    } else {
                        true
                    }
                OnlineDownloadServiceLauncher.acquire(
                    context = this,
                    source = source,
                    allowMeteredBackgroundJob = allowMetered,
                )
            },
            scheduleDeferredAutosave = {
                OnlineDownloadServiceLauncher.scheduleDeferredAutomaticJob(this)
            },
        )
    }

    internal val processIdentifyRuntime: ProcessIdentifyRuntime by lazy {
        ProcessIdentifyRuntime.create(
            context = this,
            scope = processScope,
            repository = musicRepository,
            acquireExecutionLease = { IdentifyExecutionLauncher.acquire(this) },
            isPlaybackActive = { playbackRuntime.isPlaybackActive },
            isResolvingStream = { playbackRuntime.resolvingRemote.value },
            isSongActiveInPlayback = { songId -> playbackRuntime.isSongActiveInPlayback(songId) },
        )
    }

    val shouldAutoResumeDownloads: Boolean by lazy {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            true
        } else {
            val manager = getSystemService(ActivityManager::class.java)
            manager
                .getHistoricalProcessExitReasons(packageName, 0, 1)
                .firstOrNull()
                ?.reason != ApplicationExitInfo.REASON_USER_REQUESTED
        }
    }

    val playbackRuntime: PlaybackRuntime by lazy {
        val saveWhileListeningDownloads =
            ProcessSaveWhileListeningCoordinator(
                scope = processScope,
                runtime = processDownloadRuntime,
            )
        PlaybackRuntime.create(
            context = this,
            repository = musicRepository,
            radioEngine = radioEngine,
            pendingListenDao = AppDatabase.getDatabase(this).pendingListenDao(),
            saveDownloads = saveWhileListeningDownloads,
        )
    }

    override fun onCreate() {
        super.onCreate()
        com.bestiapop.android.data.network.HttpClients
            .initialize(this)
        val appConnectivity =
            com.bestiapop.android.data.network
                .ConnectivityObserver(this)
        com.bestiapop.android.data.network.YouTubeExtractor
            .init(this)
        com.bestiapop.android.data.network.YouTubeExtractor.isMeteredNetwork = {
            appConnectivity.isMetered()
        }
        com.bestiapop.android.data.network.HttpClients.isOfflineMode = {
            com.bestiapop.android.data.preferences.NetworkPreferencesRepository
                .isOfflineModeSync(this)
        }
        // Configure telemetry and Crashlytics gates BEFORE initializing PlaybackDiagnostics
        // so opt-out and offline mode suppress any early Crashlytics logs or reports.
        val isOffline =
            com.bestiapop.android.data.preferences.NetworkPreferencesRepository
                .isOfflineModeSync(this)
        val telemetryPermitted =
            !isOffline &&
                com.bestiapop.android.data.preferences.TelemetryPreferencesRepository
                    .isTelemetryEnabledSync(this)
        CrashReporter.isEnabled = telemetryPermitted
        FirebaseCrashlytics.getInstance().setCrashlyticsCollectionEnabled(telemetryPermitted && !BuildConfig.DEBUG)
        PlaybackDiagnostics.init(this)
        if (telemetryPermitted) {
            processScope.launch(Dispatchers.IO) {
                com.bestiapop.android.data.system.SystemStabilityMonitor
                    .checkHistoricalExitReasons(this@BestiaPopApplication)
            }
        }
        PlaybackDiagnostics.log(PlaybackDiagnostics.TAG_LIFECYCLE, "BestiaPopApplication.onCreate version=${BuildConfig.VERSION_NAME}")
        registerActivityLifecycleCallbacks(
            object : ActivityLifecycleCallbacks {
                override fun onActivityCreated(
                    activity: android.app.Activity,
                    savedInstanceState: android.os.Bundle?,
                ) {
                    PlaybackDiagnostics.log(
                        PlaybackDiagnostics.TAG_LIFECYCLE,
                        "${activity.javaClass.simpleName}.onCreate(savedInstanceState=${savedInstanceState != null})",
                    )
                }

                override fun onActivityStarted(activity: android.app.Activity) {
                    PlaybackDiagnostics.log(PlaybackDiagnostics.TAG_LIFECYCLE, "${activity.javaClass.simpleName}.onStart()")
                }

                override fun onActivityResumed(activity: android.app.Activity) {
                    PlaybackDiagnostics.log(
                        PlaybackDiagnostics.TAG_LIFECYCLE,
                        "${activity.javaClass.simpleName}.onResume() [UI in FOREGROUND]",
                    )
                    com.bestiapop.android.data.system.SystemStabilityMonitor.updateAppForegroundState(
                        this@BestiaPopApplication,
                        isForeground = true,
                        screenName = activity.javaClass.simpleName,
                    )
                }

                override fun onActivityPaused(activity: android.app.Activity) {
                    PlaybackDiagnostics.log(
                        PlaybackDiagnostics.TAG_LIFECYCLE,
                        "${activity.javaClass.simpleName}.onPause() [UI losing focus]",
                    )
                }

                override fun onActivityStopped(activity: android.app.Activity) {
                    PlaybackDiagnostics.log(
                        PlaybackDiagnostics.TAG_LIFECYCLE,
                        "${activity.javaClass.simpleName}.onStop() [UI in BACKGROUND]",
                    )
                    com.bestiapop.android.data.system.SystemStabilityMonitor.updateAppForegroundState(
                        this@BestiaPopApplication,
                        isForeground = false,
                    )
                }

                override fun onActivitySaveInstanceState(
                    activity: android.app.Activity,
                    outState: android.os.Bundle,
                ) = Unit

                override fun onActivityDestroyed(activity: android.app.Activity) {
                    PlaybackDiagnostics.log(
                        PlaybackDiagnostics.TAG_LIFECYCLE,
                        "${activity.javaClass.simpleName}.onDestroy(isFinishing=${activity.isFinishing})",
                    )
                }
            },
        )
    }

    override fun newImageLoader(): ImageLoader {
        val activityManager = getSystemService(android.app.ActivityManager::class.java)
        val isLowRam = activityManager?.isLowRamDevice == true
        val maxMemoryPercent = if (isLowRam) 0.10 else 0.15

        return ImageLoader
            .Builder(this)
            .okHttpClient { com.bestiapop.android.data.network.HttpClients.images }
            .components {
                add(
                    com.bestiapop.android.data.network
                        .YouTubeThumbnailInterceptor(
                            context = this@BestiaPopApplication,
                            isMetered = com.bestiapop.android.data.network
                                .ConnectivityObserver(this@BestiaPopApplication)::isMetered,
                        ),
                )
            }.memoryCache {
                MemoryCache
                    .Builder(this)
                    .maxSizePercent(maxMemoryPercent)
                    .build()
            }.diskCache {
                DiskCache
                    .Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }.crossfade(true)
            .allowHardware(true)
            .allowRgb565(true)
            .decoderDispatcher(Dispatchers.IO.limitedParallelism(4))
            .respectCacheHeaders(false)
            .build()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        PlaybackDiagnostics.log(PlaybackDiagnostics.TAG_LIFECYCLE, "BestiaPopApplication.onTrimMemory(level=$level)")
        com.bestiapop.android.data.system.SystemStabilityMonitor
            .recordMemoryTrim(this, level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            DynamicThemeEngine.clearCache()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        PlaybackDiagnostics.warn(PlaybackDiagnostics.TAG_LIFECYCLE, "BestiaPopApplication.onLowMemory() received")
        com.bestiapop.android.data.system.SystemStabilityMonitor
            .recordLowMemory(this)
        trimCaches()
    }

    private fun trimCaches() {
        try {
            imageLoader.memoryCache?.clear()
        } catch (_: Exception) {
        }
        DynamicThemeEngine.clearCache()
        com.bestiapop.android.domain.usecase.GetLibrarySongsUseCase
            .clearSharedCaches()
        com.bestiapop.android.domain.util
            .clearAlbumNameCaches()
        com.bestiapop.android.domain.util.MetadataSplitter
            .clearDynamicArtistAliases()
        com.bestiapop.android.domain.util.MetadataSplitter
            .clearCaches()
        com.bestiapop.android.domain.util.NaturalTextOrder
            .clearCaches()
        com.bestiapop.android.domain.util.PhoneticMatchHelper
            .clearCaches()
        com.bestiapop.android.domain.util.IdentifyRanking
            .clearCaches()
        com.bestiapop.android.domain.util.TrackMatchKeys
            .clearCaches()
        com.bestiapop.android.data.network.MetadataFetcher
            .clearCaches()
        com.bestiapop.android.data.network.HttpClients
            .evictIdleConnections()
    }
}
