package com.bestiapop.android.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import com.bestiapop.android.BestiaPopApplication
import com.bestiapop.android.data.db.AppDatabase
import com.bestiapop.android.data.listenbrainz.LbApiResult
import com.bestiapop.android.data.listenbrainz.LbPlaylistSummary
import com.bestiapop.android.data.listenbrainz.MatchedCfRecommendations
import com.bestiapop.android.data.listenbrainz.MatchedLbPlaylist
import com.bestiapop.android.data.listenbrainz.rematchLocals
import com.bestiapop.android.data.model.ActiveDownload
import com.bestiapop.android.data.model.ActiveDownloadSource
import com.bestiapop.android.data.model.Album
import com.bestiapop.android.data.model.Artist
import com.bestiapop.android.data.model.CandidateDownloadState
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.CatalogCategory
import com.bestiapop.android.data.model.CatalogGenre
import com.bestiapop.android.data.model.CatalogPlaylist
import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.ColorSchemeData
import com.bestiapop.android.data.model.CustomTheme
import com.bestiapop.android.data.model.DiscoverPlaybackOrigin
import com.bestiapop.android.data.model.DownloadConflict
import com.bestiapop.android.data.model.DownloadLane
import com.bestiapop.android.data.model.DownloadMessages
import com.bestiapop.android.data.model.GenreGroup
import com.bestiapop.android.data.model.IdentifyApplyFields
import com.bestiapop.android.data.model.IdentifyCandidate
import com.bestiapop.android.data.model.IdentifySearchFilters
import com.bestiapop.android.data.model.LibraryJobProgress
import com.bestiapop.android.data.model.OfflineMessages
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.PlaylistMessages
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.model.WifiTransferState
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.data.model.isSavedRemote
import com.bestiapop.android.data.model.isStreamHistory
import com.bestiapop.android.data.model.lane
import com.bestiapop.android.data.model.toIdentity
import com.bestiapop.android.data.model.toListenBrainzCatalogTrack
import com.bestiapop.android.data.model.toPlayableItem
import com.bestiapop.android.data.network.ConnectivityObserver
import com.bestiapop.android.data.network.ListenBrainzClient
import com.bestiapop.android.data.network.MetadataFetcher
import com.bestiapop.android.data.network.YouTubeExtractor
import com.bestiapop.android.data.preferences.DEFAULT_CROSSFADE_DURATION_SECONDS
import com.bestiapop.android.data.preferences.DEFAULT_STREAM_SKIP_GRACE_SECONDS
import com.bestiapop.android.data.preferences.DiscoverSourcePreference
import com.bestiapop.android.data.preferences.DownloadPreferencesRepository
import com.bestiapop.android.data.preferences.DownloadSettings
import com.bestiapop.android.data.preferences.DynamicEqualizerRule
import com.bestiapop.android.data.preferences.EQUALIZER_PRESETS
import com.bestiapop.android.data.preferences.EQUALIZER_PRESET_CUSTOM
import com.bestiapop.android.data.preferences.EQUALIZER_PRESET_FLAT
import com.bestiapop.android.data.preferences.EqualizerSettings
import com.bestiapop.android.data.preferences.EqualizerTargetType
import com.bestiapop.android.data.preferences.FastScrollSettings
import com.bestiapop.android.data.preferences.FastScrollSide
import com.bestiapop.android.data.preferences.GenreTaxonomyRepository
import com.bestiapop.android.data.preferences.IdentifyReviewStore
import com.bestiapop.android.data.preferences.JapanesePhoneticMode
import com.bestiapop.android.data.preferences.LibraryBlobsSettings
import com.bestiapop.android.data.preferences.LibraryPreferencesRepository
import com.bestiapop.android.data.preferences.LibraryStackLookups
import com.bestiapop.android.data.preferences.LibraryTagWritePreferencesRepository
import com.bestiapop.android.data.preferences.LibraryTagWriteSettings
import com.bestiapop.android.data.preferences.LibraryUiPreferencesCodec
import com.bestiapop.android.data.preferences.ListenBrainzPreferencesRepository
import com.bestiapop.android.data.preferences.ListenBrainzSettings
import com.bestiapop.android.data.preferences.LyricsPreferencesRepository
import com.bestiapop.android.data.preferences.LyricsSettings
import com.bestiapop.android.data.preferences.MAX_EQUALIZER_BANDS
import com.bestiapop.android.data.preferences.MAX_EQUALIZER_GAIN_DB
import com.bestiapop.android.data.preferences.MIN_EQUALIZER_BANDS
import com.bestiapop.android.data.preferences.MIN_EQUALIZER_GAIN_DB
import com.bestiapop.android.data.preferences.NAV_DISCOVER
import com.bestiapop.android.data.preferences.NAV_DOWNLOADS
import com.bestiapop.android.data.preferences.NAV_LIBRARY
import com.bestiapop.android.data.preferences.NAV_PLAYLISTS
import com.bestiapop.android.data.preferences.NAV_SETTINGS
import com.bestiapop.android.data.preferences.PersistedIdentifyReviewQueue
import com.bestiapop.android.data.preferences.PlaybackPreferencesRepository
import com.bestiapop.android.data.preferences.PlaybackSettings
import com.bestiapop.android.data.preferences.SearchHistoryPreferencesRepository
import com.bestiapop.android.data.preferences.SubmenuGestureSettings
import com.bestiapop.android.data.preferences.SubmenuSwipeAction
import com.bestiapop.android.data.preferences.TelemetryPreferencesRepository
import com.bestiapop.android.data.preferences.ThemePreferencesRepository
import com.bestiapop.android.data.preferences.UiNavSnapshot
import com.bestiapop.android.data.preferences.activeDownloadBadgeCount
import com.bestiapop.android.data.preferences.adaptGainsForNewBandCount
import com.bestiapop.android.data.preferences.centerFrequenciesForBandCount
import com.bestiapop.android.data.preferences.createRuleForTarget
import com.bestiapop.android.data.preferences.evaluatePresetGains
import com.bestiapop.android.data.preferences.resolveActiveRule
import com.bestiapop.android.data.system.BACKGROUND_RESTRICTION_CONFIRM_MS
import com.bestiapop.android.data.system.BackgroundExecutionProbe
import com.bestiapop.android.data.system.BackgroundExecutionStatus
import com.bestiapop.android.data.util.CrashReporter
import com.bestiapop.android.data.util.PlaybackDiagnostics
import com.bestiapop.android.data.util.looksLikeStoragePath
import com.bestiapop.android.domain.radio.RadioEngine
import com.bestiapop.android.domain.radio.RadioMode
import com.bestiapop.android.domain.usecase.BuildSearchPlaybackQueueUseCase
import com.bestiapop.android.domain.usecase.BuildSimilarPlaylistPreviewUseCase
import com.bestiapop.android.domain.usecase.DiscoverFeed
import com.bestiapop.android.domain.usecase.FetchAndMatchCfRecommendationsUseCase
import com.bestiapop.android.domain.usecase.GetDiscoverRecommendationsUseCase
import com.bestiapop.android.domain.usecase.GetTopRelatedItemsUseCase
import com.bestiapop.android.domain.usecase.ImportListenBrainzPlaylistUseCase
import com.bestiapop.android.domain.usecase.MatchListenBrainzTracksUseCase
import com.bestiapop.android.domain.usecase.RelatedAlbumItem
import com.bestiapop.android.domain.usecase.RelatedTrackItem
import com.bestiapop.android.domain.usecase.TopRelatedFeed
import com.bestiapop.android.domain.util.IdentifyAlbumGroup
import com.bestiapop.android.domain.util.IdentifyCatalogQuery
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.KnownAlbumMatch
import com.bestiapop.android.domain.util.MetadataSplitter
import com.bestiapop.android.domain.util.NaturalTextOrder
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.albumArtistKey
import com.bestiapop.android.domain.util.albumGroupKey
import com.bestiapop.android.domain.util.albumIdentityKey
import com.bestiapop.android.domain.util.albumNamesMatch
import com.bestiapop.android.domain.util.assignUniqueKnownAlbumMatches
import com.bestiapop.android.domain.util.clusterIdentifyAlbumGroups
import com.bestiapop.android.domain.util.deduplicateLocalOverRemote
import com.bestiapop.android.domain.util.findAlbumMergeTarget
import com.bestiapop.android.domain.util.findMatchingAlbum
import com.bestiapop.android.domain.util.gapApplyFields
import com.bestiapop.android.domain.util.isTrackNumberLabel
import com.bestiapop.android.domain.util.knownAlbumQueryOf
import com.bestiapop.android.domain.util.needsGapIdentify
import com.bestiapop.android.domain.util.normalizeAlbumName
import com.bestiapop.android.domain.util.toIdentifyCandidate
import com.bestiapop.android.service.PlaybackRuntime
import com.bestiapop.android.service.ProcessDownloadEvent
import com.bestiapop.android.service.ProcessDownloadRequest
import com.bestiapop.android.service.ProcessIdentifyEvent
import com.bestiapop.android.service.WebServerService
import com.bestiapop.android.ui.identify.IdentifyReviewCoordinator
import com.bestiapop.android.ui.state.ActiveDetailLayer
import com.bestiapop.android.ui.state.AudioVolumeCoordinator
import com.bestiapop.android.ui.state.CatalogCollectionKind
import com.bestiapop.android.ui.state.CatalogCollectionUiState
import com.bestiapop.android.ui.state.CatalogDownloadCoordinator
import com.bestiapop.android.ui.state.CatalogInspectionCoordinator
import com.bestiapop.android.ui.state.CatalogSearchUiState
import com.bestiapop.android.ui.state.DiscoverFeedCoordinator
import com.bestiapop.android.ui.state.GroupPlaybackAction
import com.bestiapop.android.ui.state.IdentifyPersistEcho
import com.bestiapop.android.ui.state.IdentifyReviewItem
import com.bestiapop.android.ui.state.IdentifyReviewPhase
import com.bestiapop.android.ui.state.IdentifyReviewState
import com.bestiapop.android.ui.state.IdentifySetupState
import com.bestiapop.android.ui.state.ItemLibraryStatus
import com.bestiapop.android.ui.state.LibraryBrowseFilter
import com.bestiapop.android.ui.state.LibraryBrowseStack
import com.bestiapop.android.ui.state.LibraryEditCoordinator
import com.bestiapop.android.ui.state.LibraryListItem
import com.bestiapop.android.ui.state.LibraryListModel
import com.bestiapop.android.ui.state.LibraryProjectionState
import com.bestiapop.android.ui.state.LibraryScanCoordinator
import com.bestiapop.android.ui.state.LibraryViewMode
import com.bestiapop.android.ui.state.LinkImportCoordinator
import com.bestiapop.android.ui.state.LinkImportUiState
import com.bestiapop.android.ui.state.ListenBrainzIntegrationCoordinator
import com.bestiapop.android.ui.state.LoadableUiState
import com.bestiapop.android.ui.state.LyricsCoordinator
import com.bestiapop.android.ui.state.LyricsTranslationState
import com.bestiapop.android.ui.state.PendingAlbumMerge
import com.bestiapop.android.ui.state.PlaybackExecutionCoordinator
import com.bestiapop.android.ui.state.PlaylistCoordinator
import com.bestiapop.android.ui.state.PlaylistDetailNav
import com.bestiapop.android.ui.state.RadioPlaybackState
import com.bestiapop.android.ui.state.SimilarPlaylistCoordinator
import com.bestiapop.android.ui.state.SimilarPlaylistPreviewState
import com.bestiapop.android.ui.state.SubmenuActionCoordinator
import com.bestiapop.android.ui.state.UiNavigationCoordinator
import com.bestiapop.android.ui.state.UiNavigationState
import com.bestiapop.android.ui.state.attachKnownAlbumMatches
import com.bestiapop.android.ui.state.hasMediumSuggestion
import com.bestiapop.android.ui.state.identifyPersistEcho
import com.bestiapop.android.ui.state.identifyReviewFromPersisted
import com.bestiapop.android.ui.state.identifySearchDraft
import com.bestiapop.android.ui.state.identifySearchFilterAlbum
import com.bestiapop.android.ui.state.identifySearchFilterArtist
import com.bestiapop.android.ui.state.identifySearchFilterYear
import com.bestiapop.android.ui.state.lbMbidOrNull
import com.bestiapop.android.ui.state.leftoverIdentifyReview
import com.bestiapop.android.ui.state.mapToUiState
import com.bestiapop.android.ui.state.mergeIncomingReviewItems
import com.bestiapop.android.ui.state.seedIdentifySearch
import com.bestiapop.android.ui.state.stateInUi
import com.bestiapop.android.ui.state.toPlayableItems
import com.bestiapop.android.ui.state.withGapApplyFields
import com.bestiapop.android.ui.state.withItemSearchChrome
import com.bestiapop.android.ui.theme.DynamicThemeEngine
import com.bestiapop.android.ui.theme.ThemePresets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException

enum class SortOption {
    TITLE,
    ARTIST,
    ALBUM,
    GENRE,
    DATE_ADDED,
}

enum class SortDirection {
    ASC,
    DESC,
    ;

    companion object {
        fun defaultFor(option: SortOption): SortDirection =
            when (option) {
                SortOption.DATE_ADDED -> DESC
                else -> ASC
            }
    }
}

@OptIn(UnstableApi::class)
@kotlin.OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class MusicPlayerViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val app = application as BestiaPopApplication
    private val repository = app.musicRepository
    private val playbackRuntime: PlaybackRuntime = app.playbackRuntime
    private val processDownloadRuntime = app.processDownloadRuntime
    private val processIdentifyRuntime = app.processIdentifyRuntime
    private val themeRepository = ThemePreferencesRepository(application)
    private val listenBrainzPreferences = ListenBrainzPreferencesRepository(application)
    private val playbackPreferences = PlaybackPreferencesRepository(application)
    private val downloadPreferences = DownloadPreferencesRepository(application)
    private val libraryTagWritePreferences = LibraryTagWritePreferencesRepository(application)
    private val libraryPreferences = LibraryPreferencesRepository(application)
    private val lyricsPreferences = LyricsPreferencesRepository(application)
    private val telemetryPreferences = TelemetryPreferencesRepository(application)
    private val identifyReviewStore = IdentifyReviewStore(application)
    private val pendingListenDao = AppDatabase.getDatabase(application).pendingListenDao()
    private val connectivityObserver = ConnectivityObserver(application)
    private val networkPreferences =
        com.bestiapop.android.data.preferences
            .NetworkPreferencesRepository(application)
    val isOfflineMode: StateFlow<Boolean> =
        networkPreferences.offlineModeFlow
            .stateIn(viewModelScope, SharingStarted.Eagerly, networkPreferences.initialOfflineMode)

    fun isNetworkMetered(): Boolean = connectivityObserver.isMetered()

    fun setOfflineMode(enabled: Boolean) {
        viewModelScope.launch {
            networkPreferences.setOfflineMode(enabled)
        }
    }

    private inline fun runIfOnline(action: () -> Unit) {
        if (!connectivityObserver.isCurrentlyOnline()) {
            toast(OfflineMessages.connectionDisabled)
            return
        }
        action()
    }

    // Theme state
    val configuredThemeState: StateFlow<CustomTheme> =
        themeRepository.selectedThemeFlow
            .stateInUi(viewModelScope, themeRepository.initialTheme)

    val currentThemeState: StateFlow<CustomTheme> =
        themeRepository.selectedThemeFlow
            .flatMapLatest { selectedTheme ->
                if (selectedTheme.id == ThemePresets.DYNAMIC_THEME_ID) {
                    val initialState =
                        DynamicThemeEngine.DynamicThemeState(
                            theme = selectedTheme,
                            artworkUri = themeRepository.lastDynamicArtworkUri,
                        )
                    DynamicThemeEngine.dynamicThemeFlow(
                        context = application,
                        artworkUriFlow = playbackRuntime.currentItem.map { it?.artworkUri },
                        initialState = initialState,
                        isDark = selectedTheme.isDark,
                        onThemeChanged = { nextState ->
                            themeRepository.saveDynamicTheme(nextState.theme, nextState.artworkUri)
                        },
                    )
                } else {
                    flowOf(selectedTheme)
                }
            }.stateInUi(viewModelScope, themeRepository.initialTheme)

    // ListenBrainz state
    val listenBrainzSettings: StateFlow<ListenBrainzSettings> =
        listenBrainzPreferences.settingsFlow
            .stateInUi(viewModelScope, ListenBrainzSettings())

    val playbackSettings: StateFlow<PlaybackSettings> = playbackRuntime.playbackSettings

    val downloadSettings: StateFlow<DownloadSettings> =
        downloadPreferences.settingsFlow
            .stateInUi(viewModelScope, DownloadSettings())

    private val _backgroundExecutionStatus = MutableStateFlow(BackgroundExecutionStatus())
    val backgroundExecutionStatus: StateFlow<BackgroundExecutionStatus> =
        _backgroundExecutionStatus.asStateFlow()
    private var backgroundExecutionConfirmJob: Job? = null

    val oemScreenOffCleanupHintDismissed: StateFlow<Boolean> =
        playbackPreferences.oemScreenOffCleanupHintDismissed.stateInUi(viewModelScope, true)

    val libraryTagWriteSettings: StateFlow<LibraryTagWriteSettings> =
        libraryTagWritePreferences.settingsFlow
            .stateInUi(viewModelScope, LibraryTagWriteSettings())

    val telemetryEnabled: StateFlow<Boolean> =
        telemetryPreferences.telemetryEnabledFlow
            .stateInUi(viewModelScope, telemetryPreferences.initialTelemetryEnabled)

    val downloadOnMeteredNetwork: StateFlow<Boolean> =
        downloadSettings.mapToUiState(viewModelScope, true) { it.downloadOnMeteredNetwork }

    val volumeBoostEnabled: StateFlow<Boolean> = playbackPref(false) { it.volumeBoostEnabled }
    val stereoLeftGain: StateFlow<Float> = playbackPref(1f) { it.stereoLeftGain }
    val stereoRightGain: StateFlow<Float> = playbackPref(1f) { it.stereoRightGain }
    val rememberShuffleOnLaunch: StateFlow<Boolean> = playbackPref(true) { it.rememberShuffleOnLaunch }
    val rememberRepeatOnLaunch: StateFlow<Boolean> = playbackPref(true) { it.rememberRepeatOnLaunch }
    val autoplayOnLaunch: StateFlow<Boolean> = playbackPref(false) { it.autoplayOnLaunch }
    val clearShuffleOnManualPlay: StateFlow<Boolean> =
        playbackPref(true) { it.clearShuffleOnManualPlay }
    val clearRepeatAllOnManualPlay: StateFlow<Boolean> =
        playbackPref(false) { it.clearRepeatAllOnManualPlay }
    val clearRepeatOneOnManualPlay: StateFlow<Boolean> =
        playbackPref(true) { it.clearRepeatOneOnManualPlay }
    val clearShuffleOnSkip: StateFlow<Boolean> = playbackPref(false) { it.clearShuffleOnSkip }
    val clearRepeatOneOnSkip: StateFlow<Boolean> = playbackPref(true) { it.clearRepeatOneOnSkip }
    val streamSkipGraceSeconds: StateFlow<Int> =
        playbackPref(DEFAULT_STREAM_SKIP_GRACE_SECONDS) { it.streamSkipGraceSeconds }
    val openNowPlayingOnPlay: StateFlow<Boolean> = playbackPref(true) { it.openNowPlayingOnPlay }
    val crossfadeEnabled: StateFlow<Boolean> = playbackPref(false) { it.crossfadeEnabled }
    val crossfadeDurationSeconds: StateFlow<Int> =
        playbackPref(DEFAULT_CROSSFADE_DURATION_SECONDS) { it.crossfadeDurationSeconds }

    val pendingListenCount: StateFlow<Int> =
        pendingListenDao
            .countFlow()
            .stateInUi(viewModelScope, 0)

    // Raw songs & playlists
    val rawSongs =
        repository.allSongsFlow
            .stateInUi(
                viewModelScope,
                emptyList(),
            )

    private val uiAttached = AtomicBoolean(false)

    val identifyCoordinator =
        IdentifyReviewCoordinator(
            scope = viewModelScope,
            repository = repository,
            identifyReviewStore = identifyReviewStore,
            processIdentifyRuntime = processIdentifyRuntime,
            rawSongs = rawSongs,
            awaitCatalogLoaded = { awaitFirstCatalogLoaded() },
            clearCatalogPreview = { clearCatalogPreview() },
            toast = { toast(it) },
            uiAttached = { uiAttached.get() },
            isOnline = { connectivityObserver.isCurrentlyOnline() },
        )
    val identifyReview: StateFlow<IdentifyReviewState> = identifyCoordinator.identifyReview
    val identifySetup: StateFlow<IdentifySetupState?> = identifyCoordinator.identifySetup

    private data class LibraryLookupIndex(
        val version: Int = 0,
        val localSongsByMatchKey: Map<String, Song> = emptyMap(),
        val allSongsByMatchKey: Map<String, Song> = emptyMap(),
        val allSongsById: Map<Long, Song> = emptyMap(),
        val albumStatusByArtistAndAlbum: Map<String, ItemLibraryStatus> = emptyMap(),
        val albumStatusByTitle: Map<String, ItemLibraryStatus> = emptyMap(),
        val songsByArtistKey: Map<String, List<Song>> = emptyMap(),
    )

    private val libraryIndexSeq = AtomicInteger(0)

    private val libraryLookupIndex: StateFlow<LibraryLookupIndex> =
        rawSongs
            .map { songs ->
                TrackMatchKeys.ensureCapacity(songs.size)
                val keyCapacity = (songs.size * 4).coerceAtLeast(16)
                val idCapacity = (songs.size * 2).coerceAtLeast(16)
                val byId = HashMap<Long, Song>(idCapacity)
                val allByMatchKey = HashMap<String, Song>(keyCapacity)
                val localByMatchKey = HashMap<String, Song>(keyCapacity)
                val albumCapacity = (songs.size * 2).coerceAtLeast(16)
                val albumStatusByArtistAndAlbum = HashMap<String, ItemLibraryStatus>(albumCapacity)
                val albumStatusByTitle = HashMap<String, ItemLibraryStatus>(albumCapacity)
                val byArtistKey = HashMap<String, MutableList<Song>>(songs.size.coerceAtLeast(16))
                val catalogSongs = songs.filter { !it.isStreamHistory }.deduplicateLocalOverRemote()
                val candidateArtists =
                    MetadataSplitter.buildCandidateArtists(
                        catalogSongs,
                        { it.artist },
                        IdentifyRanking::isPlaceholderArtist,
                    )

                for (song in catalogSongs) {
                    val tokens = MetadataSplitter.splitArtists(song.artist, candidateArtists)
                    val songBucketKeys = LinkedHashSet<String>()
                    val rawKey = MetadataSplitter.artistIdentityKey(song.artist)
                    if (rawKey.isNotBlank()) songBucketKeys.add(rawKey)
                    for (token in tokens) {
                        val tokenKey = MetadataSplitter.artistIdentityKey(token)
                        if (tokenKey.isNotBlank()) songBucketKeys.add(tokenKey)
                        for (alias in MetadataSplitter.artistAliases(token)) {
                            val aliasKey = MetadataSplitter.artistIdentityKey(alias)
                            if (aliasKey.isNotBlank()) songBucketKeys.add(aliasKey)
                            val transAliasKey =
                                MetadataSplitter.artistIdentityKey(NaturalTextOrder.transliterateToLatin(alias))
                            if (transAliasKey.isNotBlank()) songBucketKeys.add(transAliasKey)
                        }
                    }
                    for (bucketKey in songBucketKeys) {
                        byArtistKey.getOrPut(bucketKey) { ArrayList(4) }.add(song)
                    }
                }

                for (song in songs) {
                    if (song.id > 0L) {
                        byId[song.id] = song
                    }
                    val status =
                        when {
                            !song.isRemote -> ItemLibraryStatus.DOWNLOADED
                            song.isSavedRemote -> ItemLibraryStatus.SAVED_REMOTE
                            else -> ItemLibraryStatus.NOT_IN_LIBRARY
                        }
                    if (status != ItemLibraryStatus.NOT_IN_LIBRARY) {
                        val artistAlbumKey = albumArtistKey(song.artist, song.album)
                        if (albumStatusByArtistAndAlbum[artistAlbumKey] != ItemLibraryStatus.DOWNLOADED) {
                            albumStatusByArtistAndAlbum[artistAlbumKey] = status
                        }
                        val albumKey = albumIdentityKey(song.album)
                        if (albumStatusByTitle[albumKey] != ItemLibraryStatus.DOWNLOADED) {
                            albumStatusByTitle[albumKey] = status
                        }
                    }
                    if (!song.isRemote) {
                        val canonical = TrackMatchKeys.matchKey(song.artist, song.title)
                        if (canonical.isNotEmpty()) {
                            allByMatchKey[canonical] = song
                            localByMatchKey[canonical] = song
                        }
                    }
                }
                for (song in songs) {
                    if (!song.isRemote) {
                        for (candKey in TrackMatchKeys.candidateMatchKeys(song)) {
                            allByMatchKey.putIfAbsent(candKey, song)
                            localByMatchKey.putIfAbsent(candKey, song)
                        }
                    }
                }
                for (song in songs) {
                    if (song.isRemote && !song.isStreamHistory) {
                        for (candKey in TrackMatchKeys.candidateMatchKeys(song)) {
                            allByMatchKey.putIfAbsent(candKey, song)
                        }
                    }
                }

                LibraryLookupIndex(
                    version = libraryIndexSeq.incrementAndGet(),
                    localSongsByMatchKey = localByMatchKey,
                    allSongsByMatchKey = allByMatchKey,
                    allSongsById = byId,
                    albumStatusByArtistAndAlbum = albumStatusByArtistAndAlbum,
                    albumStatusByTitle = albumStatusByTitle,
                    songsByArtistKey = byArtistKey,
                )
            }.flowOn(Dispatchers.Default)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = LibraryLookupIndex(),
            )

    val libraryLookupVersion: StateFlow<Int> =
        libraryLookupIndex
            .map { it.version }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = 0,
            )

    /** Level 2: Resolves an iterable of song IDs into the corresponding Songs in O(1) per song. */
    fun songsForIds(ids: Iterable<Long>): List<Song> {
        val index = libraryLookupIndex.value.allSongsById
        return ids.mapNotNull { index[it] }
    }

    val playlists = repository.playlistsFlow

    // Sorting & Searching
    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(SortOption.TITLE)
    val sortOption = _sortOption.asStateFlow()

    private val _sortDirection = MutableStateFlow(SortDirection.defaultFor(SortOption.TITLE))
    val sortDirection = _sortDirection.asStateFlow()

    private val _libraryViewMode = MutableStateFlow(LibraryViewMode.ALBUM_GROUPS)
    val libraryViewMode = _libraryViewMode.asStateFlow()

    private val uiNavigationCoordinator =
        UiNavigationCoordinator(
            scope = viewModelScope,
            libraryPreferences = libraryPreferences,
            onClearSearchQuery = { setSearchQuery("") },
            onCloseDiscoverSessionUi = { closeDiscoverSessionUi() },
            onResetHomeExternal = {
                catalogInspectionCoordinator.clearAllSelectedCollections()
                catalogSearchCoordinator.setDraft("")
                catalogSearchCoordinator.cancelSearch()
            },
            onOpenListenBrainzPlaylist = { listenBrainzIntegrationCoordinator.openListenBrainzPlaylist(it) },
            onOpenCfRecommendations = { openCfRecommendations() },
            onRestoreListenBrainzPlaylist = { listenBrainzIntegrationCoordinator.loadListenBrainzPlaylist(it, forRestore = true) },
            onRestoreCfRecommendations = { loadCfRecommendationsForRestore() },
            isLbPlaylistDetailLoaded = {
                listenBrainzIntegrationCoordinator.lbPlaylistDetail.value.data != null ||
                    listenBrainzIntegrationCoordinator.lbPlaylistDetail.value.isLoading
            },
            isCfRecommendationsLoaded = { cfRecommendations.value.data != null || cfRecommendations.value.isLoading },
            toast = ::toast,
        )
    val navigation: StateFlow<UiNavigationState> = uiNavigationCoordinator.navigation
    val selectedNavIndex: StateFlow<Int> = uiNavigationCoordinator.selectedNavIndex
    val pendingSettingsSection: StateFlow<String?> = uiNavigationCoordinator.pendingSettingsSection
    val homeTabReselectedTrigger: StateFlow<Long> = uiNavigationCoordinator.homeTabReselectedTrigger
    val settingsTabReselectedTrigger: StateFlow<Long> = uiNavigationCoordinator.settingsTabReselectedTrigger

    private val libraryPrefsReady = MutableStateFlow(false)
    private val getLibrarySongsUseCase =
        com.bestiapop.android.domain.usecase
            .GetLibrarySongsUseCase()
    private val artistPhotos = MutableStateFlow<Map<String, String>>(emptyMap())
    val libraryProjection =
        LibraryProjectionState(
            scope = viewModelScope,
            rawSongs = repository.allSongsFlow,
            albumOverrides = repository.albumOverridesFlow,
            searchQuery = searchQuery,
            sortOption = sortOption,
            sortDirection = sortDirection,
            artistPhotos = artistPhotos,
            useCase = getLibrarySongsUseCase,
            overlayOpen = identifyReview.map { it.isOpen }.distinctUntilChanged(),
            viewMode = _libraryViewMode,
            browseFilter = navigation.map { it.libraryBrowseFilter }.distinctUntilChanged(),
            playStats = repository.songPlayStatsFlow,
            prefsReady = libraryPrefsReady,
        )

    val frequentSongs: StateFlow<List<Song>> =
        combine(
            libraryProjection.catalogSongs,
            repository.playStatsSummaryFlow,
        ) { songs, statsSummary ->
            getLibrarySongsUseCase.frequentSongs(
                songs = songs,
                playCountsById = statsSummary.playCounts,
                lastPlayedAtById = statsSummary.lastPlayedAt,
                minPlays = 1,
                limit = 20,
            )
        }.flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    fun buildLibraryListModel(
        songs: List<Song>,
        viewMode: LibraryViewMode,
        sortOption: SortOption = this.sortOption.value,
        sortDirection: SortDirection = this.sortDirection.value,
    ): LibraryListModel = libraryProjection.buildListModel(songs, viewMode, sortOption, sortDirection)

    fun buildLibraryListItems(
        songs: List<Song>,
        viewMode: LibraryViewMode,
        sortOption: SortOption = this.sortOption.value,
        sortDirection: SortDirection = this.sortDirection.value,
    ): List<LibraryListItem> = libraryProjection.buildListItems(songs, viewMode, sortOption, sortDirection)

    fun filterLocalSongs(
        songs: List<Song>,
        query: String,
        haystackById: Map<Long, String>? = getLibrarySongsUseCase.getOrBuildHaystack(songs),
    ): List<Song> =
        if (query.isBlank()) {
            emptyList()
        } else {
            getLibrarySongsUseCase.filterSongsWithRelevance(
                songs = songs,
                query = query,
                haystackById = haystackById,
            )
        }

    fun sortSongsWithinAlbum(songs: List<Song>): List<Song> = getLibrarySongsUseCase.sortSongsWithinAlbum(songs)

    fun songsForAlbum(
        songs: List<Song>,
        albumName: String,
    ): List<Song> = getLibrarySongsUseCase.songsForAlbum(songs, albumName)

    fun songsForArtist(
        songs: List<Song>,
        artistName: String,
    ): List<Song> = getLibrarySongsUseCase.songsForArtist(songs, artistName)

    fun songsForGenre(
        songs: List<Song>,
        genreName: String,
    ): List<Song> = getLibrarySongsUseCase.songsMatchingGenre(songs, genreName)

    fun songsFromLibraryListItems(items: List<LibraryListItem>): List<Song> = getLibrarySongsUseCase.songsFromListItems(items)

    fun songsInOrder(
        pool: List<Song>,
        ids: List<Long>,
    ): List<Song> = getLibrarySongsUseCase.songsInOrder(pool, ids)

    fun songsForBrowseProjection(
        filter: LibraryBrowseFilter,
        songs: List<Song>,
        viewMode: LibraryViewMode,
        albums: List<Album>,
        artists: List<Artist>,
        genres: List<GenreGroup>,
    ): List<Song> =
        getLibrarySongsUseCase.songsForBrowseProjection(
            filter = filter,
            songs = songs,
            viewMode = viewMode,
            albums = albums,
            artists = artists,
            genres = genres,
            sortOption = sortOption.value,
            sortDirection = sortDirection.value,
        )

    fun playCurrentLibraryBrowse(shuffle: Boolean) = playbackExecutionCoordinator.playCurrentLibraryBrowse(shuffle)

    // Process-owned playback state. ViewModel only exposes/observes it.
    val currentItem = playbackRuntime.currentItem
    val currentSong = playbackRuntime.currentSong
    val currentSongId: StateFlow<Long?> = currentSong.map { it?.id }.stateInUi(viewModelScope, null)
    val isPlaying = playbackRuntime.isPlaying
    val playbackPositionMs = playbackRuntime.playbackPositionMs
    val repeatMode = playbackRuntime.repeatMode
    val isShuffle = playbackRuntime.isShuffle
    val queue = playbackRuntime.queue
    val displayQueue = playbackRuntime.displayQueue
    val discoverPlaybackOrigin = playbackRuntime.discoverPlaybackOrigin
    val resolvingRemote = playbackRuntime.resolvingRemote
    val isPlaybackLoading = playbackRuntime.isPlaybackLoading

    /** Artists already looked up this session or persisted as confirmed misses. */
    private val artistPhotoAttempted = mutableSetOf<String>()
    private val artistPhotoMissStore =
        com.bestiapop.android.data.preferences
            .TtlNegativeCacheStore(application, "artist_photo_misses")

    val radioActive = playbackRuntime.radioActive
    val radioLoading = playbackRuntime.radioLoading
    private val _activeRadioTargetKey = MutableStateFlow<String?>(null)
    val activeRadioTargetKey: StateFlow<String?> = _activeRadioTargetKey.asStateFlow()
    val radioMode = playbackRuntime.radioMode
    val radioStatusLabel = playbackRuntime.radioStatusLabel
    val radioError = playbackRuntime.radioError
    val radioState: StateFlow<RadioPlaybackState> =
        combine(
            radioActive,
            radioLoading,
            radioMode,
            radioStatusLabel,
            radioError,
        ) { active, loading, mode, statusLabel, error ->
            RadioPlaybackState(
                active = active,
                loading = loading,
                mode = mode,
                statusLabel = statusLabel,
                error = error,
            )
        }.stateInUi(viewModelScope, RadioPlaybackState())

    private val radioEngine = app.radioEngine
    private val buildSimilarPlaylistPreviewUseCase =
        BuildSimilarPlaylistPreviewUseCase(radioEngine, repository)

    private val similarPlaylistCoordinator =
        SimilarPlaylistCoordinator(
            scope = viewModelScope,
            useCase = buildSimilarPlaylistPreviewUseCase,
            isNetworkOnline = { connectivityObserver.isCurrentlyOnline() },
            resolvePreferredRadioMode = ::resolvePreferredRadioMode,
            getListenBrainzSettings = { listenBrainzSettings.value },
            getAllSongs = { repository.allSongsFlow.first() },
            onPlaylistCreated = { playlistId, localCount, pendingCount, downloadMissing ->
                toastPlaylistSaved(localCount, pending = pendingCount)
                setSelectedNavIndex(NAV_PLAYLISTS)
                openLocalPlaylist(playlistId)
                if (downloadMissing && pendingCount > 0) {
                    downloadPlaylistPendingTracks(playlistId)
                }
            },
            playPlayableCollection = { playPlayableCollection(it, startIndex = 0, rotate = false) },
            addPlayableBatch = ::addPlayableBatch,
            toast = ::toast,
        )
    val similarPlaylistPreview: StateFlow<SimilarPlaylistPreviewState?> = similarPlaylistCoordinator.state

    private val _suggestedQueueTracks = MutableStateFlow<List<PlayableItem>>(emptyList())
    val suggestedQueueTracks: StateFlow<List<PlayableItem>> = _suggestedQueueTracks.asStateFlow()

    private val _isLoadingQueueSuggestions = MutableStateFlow(false)
    val isLoadingQueueSuggestions: StateFlow<Boolean> = _isLoadingQueueSuggestions.asStateFlow()

    private var queueSuggestionsJob: Job? = null
    private var lastQueueSuggestionsSeedKey: String? = null

    fun refreshQueueSuggestions(force: Boolean = false) {
        val seed = currentItem.value ?: return
        val seedKey = "${seed.mediaId}|${TrackMatchKeys.matchKey(seed.artist, seed.title)}"
        if (!force && lastQueueSuggestionsSeedKey == seedKey) {
            if (queueSuggestionsJob?.isActive == true || !_isLoadingQueueSuggestions.value) {
                return
            }
        }
        queueSuggestionsJob?.cancel()
        lastQueueSuggestionsSeedKey = seedKey
        lateinit var job: Job
        job =
            viewModelScope.launch(Dispatchers.Default) {
                _isLoadingQueueSuggestions.value = true
                try {
                    val library = repository.allSongsFlow.first()
                    val excludeKeys = displayQueue.value.map { TrackMatchKeys.matchKey(it.artist, it.title) }.toSet()
                    val mode = resolvePreferredRadioMode(null)
                    val networkOnline = connectivityObserver.isCurrentlyOnline()
                    val lb = listenBrainzSettings.value
                    val result =
                        radioEngine.suggest(
                            seed = seed,
                            library = library,
                            mode = mode,
                            excludeKeys = excludeKeys,
                            limit = 8,
                            lbToken = lb.userToken.takeIf { lb.enabled },
                            lbAvailable = lb.enabled && !lb.userToken.isNullOrBlank(),
                            lbUsername = lb.username.takeIf { lb.enabled },
                            networkAvailable = networkOnline,
                        )
                    _suggestedQueueTracks.value = result.items.distinctBy { it.mediaId }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    lastQueueSuggestionsSeedKey = null
                    _suggestedQueueTracks.value = emptyList()
                } finally {
                    if (queueSuggestionsJob === job) {
                        _isLoadingQueueSuggestions.value = false
                    }
                }
            }
        queueSuggestionsJob = job
    }

    fun addPlayableToQueue(item: PlayableItem) {
        addPlayableBatch(listOf(item))
        _suggestedQueueTracks.value = _suggestedQueueTracks.value.filter { it.mediaId != item.mediaId }
    }

    fun playSuggestedTrack(track: PlayableItem) {
        val currentQ = displayQueue.value
        if (currentQ.isEmpty()) {
            playPlayableCollection(listOf(track), startIndex = 0, rotate = false)
        } else {
            val currentSlot = currentItem.value?.queueEntryId
            val currentIndex = currentQ.indexOfFirst { it.queueEntryId == currentSlot }.coerceAtLeast(0)
            playNextPlayableBatch(listOf(track))
            skipToQueueIndex(currentIndex + 1)
        }
        _suggestedQueueTracks.value = _suggestedQueueTracks.value.filter { it.mediaId != track.mediaId }
    }

    val queueFocusEpoch = playbackRuntime.queueFocusEpoch

    private val audioManager = getApplication<Application>().getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val audioVolumeCoordinator =
        AudioVolumeCoordinator(
            audioManager = audioManager,
            playbackPreferences = playbackPreferences,
            scope = viewModelScope,
            isBoostPrefEnabled = { volumeBoostEnabled.value },
            getPlaybackSettings = { playbackSettings.value },
        )
    val volumeLevel: StateFlow<Float> = audioVolumeCoordinator.volumeLevel
    val volumeBoostHudVisible: StateFlow<Boolean> = audioVolumeCoordinator.volumeBoostHudVisible

    val lyricsCoordinator =
        LyricsCoordinator(
            scope = viewModelScope,
            repository = repository,
            lyricsPreferences = lyricsPreferences,
            updateCurrentSongLyrics = { songId, lyrics -> playbackRuntime.updateCurrentSongLyrics(songId, lyrics) },
            updateCurrentItemLyrics = { lyrics -> playbackRuntime.updateCurrentItemLyrics(lyrics) },
            isOnline = { connectivityObserver.isCurrentlyOnline() },
            toast = ::toast,
        )
    val lyricsSettings: StateFlow<LyricsSettings> = lyricsCoordinator.settings
    val lyricsTranslationState: StateFlow<LyricsTranslationState> = lyricsCoordinator.translationState
    val isFetchingLyrics: StateFlow<Boolean> = lyricsCoordinator.isFetching
    val lyricsFetchError: StateFlow<String?> = lyricsCoordinator.fetchError

    private val searchHistoryPreferences = SearchHistoryPreferencesRepository(application)
    val genreTaxonomyRepository = GenreTaxonomyRepository(application)

    val recentSearches: StateFlow<List<String>> =
        searchHistoryPreferences.recentSearchesFlow
            .stateInUi(viewModelScope, emptyList())

    val discoverSource: StateFlow<DiscoverSourcePreference> =
        libraryPreferences.discoverSourceFlow
            .stateInUi(viewModelScope, DiscoverSourcePreference.BOTH)

    val fastScrollSettings: StateFlow<FastScrollSettings> =
        libraryPreferences.fastScrollSettingsFlow
            .stateInUi(viewModelScope, FastScrollSettings())

    val submenuGestureSettings: StateFlow<SubmenuGestureSettings> =
        libraryPreferences.submenuGestureSettingsFlow
            .stateInUi(viewModelScope, SubmenuGestureSettings())

    val libraryBlobsSettings: StateFlow<LibraryBlobsSettings> =
        libraryPreferences.libraryBlobsSettingsFlow
            .stateInUi(viewModelScope, LibraryBlobsSettings())

    val enqueueLibraryOnSearch: StateFlow<Boolean> =
        libraryPreferences.enqueueLibraryOnSearchFlow
            .stateInUi(viewModelScope, true)

    private val buildSearchPlaybackQueueUseCase = BuildSearchPlaybackQueueUseCase()

    private val playbackExecutionCoordinator =
        PlaybackExecutionCoordinator(
            scope = viewModelScope,
            playbackRuntime = playbackRuntime,
            repository = repository,
            libraryProjection = libraryProjection,
            getLibrarySongsUseCase = getLibrarySongsUseCase,
            getLocalSongsByMatchKey = { libraryLookupIndex.value.localSongsByMatchKey },
            getLibraryBrowseFilter = { navigation.value.libraryBrowseFilter },
            getPlaylistDetail = { navigation.value.playlistDetail },
            getLibraryViewMode = { _libraryViewMode.value },
            getSortOption = { _sortOption.value },
            getSortDirection = { _sortDirection.value },
            playlistsFlow = playlists,
            isOpenNowPlayingOnPlay = { playbackSettings.value.openNowPlayingOnPlay },
            togglePlayPause = { togglePlayPause() },
            isPlaying = isPlaying,
            getSongsByArtistKey = { libraryLookupIndex.value.songsByArtistKey },
        )
    val catalogPreviewKey: StateFlow<String?> = playbackExecutionCoordinator.catalogPreviewKey
    val openNowPlayingEvents: SharedFlow<Unit> = playbackExecutionCoordinator.openNowPlayingEvents

    private val discoverFeedCoordinator =
        DiscoverFeedCoordinator(
            scope = viewModelScope,
            repository = repository,
            listenBrainzPreferences = listenBrainzPreferences,
            libraryPreferences = libraryPreferences,
            onClearExternalState = {
                closeListenBrainzPlaylist()
                val detail = navigation.value.playlistDetail
                if (detail is PlaylistDetailNav.ListenBrainz || detail is PlaylistDetailNav.CfRecommendations) {
                    updateNavigation { it.copy(playlistDetail = PlaylistDetailNav.None) }
                    persistNavSnapshot()
                }
            },
        )
    val discoverFeed: StateFlow<DiscoverFeed> = discoverFeedCoordinator.discoverFeed
    val isLoadingDiscoverFeed: StateFlow<Boolean> = discoverFeedCoordinator.isLoadingDiscoverFeed
    val topRelatedFeed: StateFlow<TopRelatedFeed> = discoverFeedCoordinator.topRelatedFeed
    val isLoadingTopRelatedFeed: StateFlow<Boolean> = discoverFeedCoordinator.isLoadingTopRelatedFeed
    val lbDiscover: StateFlow<LoadableUiState<List<LbPlaylistSummary>>> = discoverFeedCoordinator.lbDiscover
    val cfRecommendations: StateFlow<LoadableUiState<MatchedCfRecommendations?>> = discoverFeedCoordinator.cfRecommendations

    private val listenBrainzIntegrationCoordinator =
        ListenBrainzIntegrationCoordinator(
            scope = viewModelScope,
            repository = repository,
            listenBrainzPreferences = listenBrainzPreferences,
            playbackRuntime = playbackRuntime,
            discoverFeedCoordinator = discoverFeedCoordinator,
            enqueuePendingDownloads = { id, tracks, toastQueued ->
                enqueuePendingDownloads(id, tracks, toastQueued)
            },
            getCurrentPlaylistDetail = { navigation.value.playlistDetail },
            toast = ::toast,
            toastPlaylistSaved = ::toastPlaylistSaved,
        )
    val tokenValidation: StateFlow<LoadableUiState<String?>> = listenBrainzIntegrationCoordinator.tokenValidation
    val lbPlaylistDetail: StateFlow<LoadableUiState<MatchedLbPlaylist?>> = listenBrainzIntegrationCoordinator.lbPlaylistDetail

    private val libraryEditCoordinator =
        LibraryEditCoordinator(
            scope = viewModelScope,
            repository = repository,
            updateAlbumArtworkInQueue = { albumName, artworkUri -> playbackRuntime.updateAlbumArtworkInQueue(albumName, artworkUri) },
            onSongsDeleted = { ids -> pruneIdentifyReview(ids) },
            toast = ::toast,
        )
    val pendingAlbumMerge: StateFlow<PendingAlbumMerge?> = libraryEditCoordinator.pendingAlbumMerge
    val pendingDeviceDelete: StateFlow<com.bestiapop.android.domain.repository.PendingDeviceDeleteConfirmation?> =
        libraryEditCoordinator.pendingDeviceDelete

    private val catalogSearchCoordinator =
        com.bestiapop.android.ui.state.CatalogSearchCoordinator(
            scope = viewModelScope,
            isOnline = { connectivityObserver.isCurrentlyOnline() },
            onNotifyToast = ::toast,
            onSaveRecentSearch = ::addRecentSearch,
            onDiscoveredGenres = { genres ->
                viewModelScope.launch(Dispatchers.IO) {
                    genreTaxonomyRepository.resolveUnknownGenres(genres)
                }
            },
        )
    val catalogSearch: StateFlow<CatalogSearchUiState> = catalogSearchCoordinator.state

    private val playlistCoordinator =
        PlaylistCoordinator(
            scope = viewModelScope,
            repository = repository,
            onPlaylistDeleted = { id ->
                val detail = navigation.value.playlistDetail
                if (detail is PlaylistDetailNav.Local && detail.id == id) {
                    closePlaylistDetail()
                }
            },
        )

    private val catalogInspectionCoordinator: CatalogInspectionCoordinator =
        CatalogInspectionCoordinator(
            scope = viewModelScope,
            playOnlineCatalogTrackAsStream = ::playOnlineCatalogTrackAsStream,
            onResetBatchPlaylistTarget = { catalogDownloadCoordinator.resetBatchPlaylistTarget() },
        )
    val catalogCollection: StateFlow<CatalogCollectionUiState> = catalogInspectionCoordinator.catalogCollection

    private val catalogDownloadCoordinator: CatalogDownloadCoordinator =
        CatalogDownloadCoordinator(
            scope = viewModelScope,
            processDownloadRuntime = processDownloadRuntime,
            repository = repository,
            toast = ::toast,
            toastDownloadsQueued = { alreadyQueued, count ->
                toastDownloadsQueued(count = count.takeIf { it > 1 }, alreadyQueued = alreadyQueued)
            },
            toastSongAlreadyInLibrary = { toastSongInLibrary(it, LibraryToastKind.ALREADY) },
            playOnlineCatalogTrackAsStream = ::playOnlineCatalogTrackAsStream,
            playSong = ::playSong,
            rematchDiscover = ::rematchDiscoverAfterLibraryChange,
            launchCycleYouTubeMatch = { query, current, wasPreviewing, apply ->
                catalogInspectionCoordinator.launchCycleYouTubeMatch(query, current, wasPreviewing, apply)
            },
            isOnline = { connectivityObserver.isCurrentlyOnline() },
            isMeteredDownloadBlocked = {
                connectivityObserver.isMetered() && !downloadSettings.value.downloadOnMeteredNetwork
            },
            onInspectPlaylistUrl = ::inspectImportLink,
        )

    private val linkImportCoordinator =
        LinkImportCoordinator(
            scope = viewModelScope,
            repository = repository,
            enqueuePendingDownloads = { id, tracks, toastQueued ->
                enqueuePendingDownloads(id, tracks, toastQueued)
            },
            downloadOnlineTrack = { track, source ->
                downloadOnlineTrack(track, source)
            },
            isOnline = { connectivityObserver.isCurrentlyOnline() },
            toast = ::toast,
        )
    val linkImportUiState: StateFlow<LinkImportUiState> = linkImportCoordinator.uiState

    fun inspectImportLink(url: String) = linkImportCoordinator.inspectLink(url)

    fun importPlaylistWithoutDownloading() = linkImportCoordinator.importPlaylist(downloadAfterImport = false)

    fun importPlaylistAndDownload() = linkImportCoordinator.importPlaylist(downloadAfterImport = true)

    fun downloadSingleTrackFromImportPreview(customUrl: String? = null) = linkImportCoordinator.downloadSingleTrackFromPreview(customUrl)

    fun clearLinkImportState() = linkImportCoordinator.clear()

    private val submenuActionCoordinator =
        SubmenuActionCoordinator(
            scope = viewModelScope,
            addPlayableBatch = ::addPlayableBatch,
            playNextPlayableBatch = ::playNextPlayableBatch,
            startRadioForSong = { startRadio(it) },
            startRadioForStream = { startRadio() },
            playPlayableCollection = { items, index -> playPlayableCollection(items, startIndex = index) },
            searchCatalog = ::searchCatalog,
            navigateToDiscover = {
                runIfOnline {
                    catalogInspectionCoordinator.clearAllSelectedCollections()
                    uiNavigationCoordinator.openHomeSearchResults()
                }
            },
            toast = ::toast,
            getLibrarySongs = { libraryProjection.unfilteredSongs.value },
            resolveAlbumArtwork = { libraryProjection.resolveAlbumArtwork(it) },
            getLocalSongsByMatchKey = { libraryLookupIndex.value.localSongsByMatchKey },
            getAllSongsByMatchKey = { libraryLookupIndex.value.allSongsByMatchKey },
            getCatalogCollection = { catalogInspectionCoordinator.catalogCollection.value },
            findLocalSongFor = ::findLocalSongFor,
            getSongsForArtist = { artistName ->
                val key = MetadataSplitter.artistIdentityKey(artistName)
                if (key.isNotBlank()) libraryLookupIndex.value.songsByArtistKey[key].orEmpty() else emptyList()
            },
        )

    val activeDownloads: StateFlow<List<ActiveDownload>> = processDownloadRuntime.downloads
    val activeDownloadBadgeCount: StateFlow<Int> =
        activeDownloads
            .map { activeDownloadBadgeCount(it) }
            .distinctUntilChanged()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = activeDownloadBadgeCount(activeDownloads.value),
            )
    val downloadConflict: StateFlow<DownloadConflict?> = processDownloadRuntime.downloadConflict

    private val libraryScanCoordinator =
        LibraryScanCoordinator(
            context = application,
            scope = viewModelScope,
            repository = repository,
            libraryPreferences = libraryPreferences,
            identifyProgress = processIdentifyRuntime.progress,
            identifyImportedGaps = { identifyImportedGaps(it) },
            toast = ::toast,
        )
    val libraryJobProgress: StateFlow<LibraryJobProgress?> = libraryScanCoordinator.libraryJobProgress
    private val identifiedWifiSongIds = mutableSetOf<Long>()
    private val _pendingOpenDownloads = MutableStateFlow(false)
    val pendingOpenDownloads = _pendingOpenDownloads.asStateFlow()
    private val _pendingOpenIdentifyReview = MutableStateFlow(false)
    val pendingOpenIdentifyReview = _pendingOpenIdentifyReview.asStateFlow()
    private val _pendingOpenNowPlaying = MutableStateFlow(false)
    val pendingOpenNowPlaying = _pendingOpenNowPlaying.asStateFlow()

    fun requestOpenDownloads() {
        _pendingOpenDownloads.value = true
    }

    fun requestOpenIdentifyReview() {
        setSelectedNavIndex(NAV_LIBRARY)
        _pendingOpenIdentifyReview.value = true
    }

    fun requestOpenNowPlaying() {
        _pendingOpenNowPlaying.value = true
    }

    fun onUiAttached() {
        uiAttached.set(true)
    }

    fun warmupPlayback() {
        playbackRuntime.warmup()
    }

    fun attachPlaybackUi() {
        if (uiAttached.get()) playbackRuntime.attachUi()
    }

    fun onUiDetached() {
        uiAttached.set(false)
        playbackRuntime.detachUi()
    }

    fun dismissOemScreenOffCleanupHint() {
        persistPlayback { dismissOemScreenOffCleanupHint() }
    }

    fun onAppForeground() {
        onUiAttached()
        viewModelScope.launch(Dispatchers.IO) {
            delay(150L) // Ceder prioridad inmediata al render del primer frame y carga de catálogo
            val snapshot = BackgroundExecutionProbe.current(getApplication())
            withContext(Dispatchers.Main.immediate) {
                publishBackgroundExecutionStatus(snapshot)
            }
            processIdentifyRuntime.resumeInterrupted()
            if (app.shouldAutoResumeDownloads) {
                processDownloadRuntime.resumeInterrupted()
            }
        }
    }

    private fun publishBackgroundExecutionStatus(snapshot: BackgroundExecutionStatus) {
        backgroundExecutionConfirmJob?.cancel()
        val current = _backgroundExecutionStatus.value
        val raisingAlarm =
            (snapshot.blocksBackgroundPlayback && !current.blocksBackgroundPlayback) ||
                (snapshot.oemScreenOffCleanupActive && !current.oemScreenOffCleanupActive)
        if (!raisingAlarm) {
            _backgroundExecutionStatus.value = snapshot
            return
        }
        _backgroundExecutionStatus.value =
            snapshot.copy(
                runAnyInBackgroundIgnored = current.runAnyInBackgroundIgnored,
                oemScreenOffCleanupEnabled = current.oemScreenOffCleanupEnabled,
            )
        backgroundExecutionConfirmJob =
            viewModelScope.launch {
                delay(BACKGROUND_RESTRICTION_CONFIRM_MS)
                _backgroundExecutionStatus.value = BackgroundExecutionProbe.current(getApplication())
            }
    }

    fun consumeOpenDownloads() {
        _pendingOpenDownloads.value = false
    }

    fun consumeOpenIdentifyReview() {
        _pendingOpenIdentifyReview.value = false
    }

    fun consumeOpenNowPlaying() {
        _pendingOpenNowPlaying.value = false
    }

    fun setVolume(ratio: Float) = audioVolumeCoordinator.setVolume(ratio)

    fun setVolumeBoostEnabled(enabled: Boolean) = audioVolumeCoordinator.setVolumeBoostEnabled(enabled)

    fun setVolumeBoostAmount(amount: Float) = audioVolumeCoordinator.setVolumeBoostAmount(amount)

    fun showVolumeBoostHud() = audioVolumeCoordinator.showVolumeBoostHud()

    fun hideVolumeBoostHud() = audioVolumeCoordinator.hideVolumeBoostHud()

    fun isVolumeBoostActive(): Boolean = audioVolumeCoordinator.isVolumeBoostActive()

    fun handleVolumeUp(): Boolean = audioVolumeCoordinator.handleVolumeUp()

    fun consumeVolumeUpAction(): Boolean = audioVolumeCoordinator.consumeVolumeUpAction()

    fun handleVolumeDown(): Boolean = audioVolumeCoordinator.handleVolumeDown()

    fun consumeVolumeDownUpAction(): Boolean = audioVolumeCoordinator.consumeVolumeDownUpAction()

    fun refreshDeviceVolume() = audioVolumeCoordinator.refreshDeviceVolume()

    fun setDownloadOnMeteredNetwork(enabled: Boolean) {
        viewModelScope.launch {
            downloadPreferences.setDownloadOnMeteredNetwork(enabled)
        }
    }

    fun setAutoWriteTagsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            libraryTagWritePreferences.setAutoWriteTagsEnabled(enabled)
        }
    }

    fun setTelemetryEnabled(enabled: Boolean) {
        viewModelScope.launch {
            telemetryPreferences.setTelemetryEnabled(enabled)
        }
    }

    fun syncLibraryTagsToFiles() = libraryScanCoordinator.syncLibraryTagsToFiles()

    fun openDownloadSettings() = uiNavigationCoordinator.openDownloadSettings()

    fun openPlaybackSettings() = uiNavigationCoordinator.openPlaybackSettings()

    fun openEqualizer() = uiNavigationCoordinator.openEqualizer()

    private var equalizerDebounceJob: Job? = null
    private var pendingEqualizerSettings: EqualizerSettings? = null

    private fun persistEqualizerSettings(
        settings: EqualizerSettings,
        debounceMs: Long = 0L,
    ) {
        playbackPreferences.setEqualizerSettingsLive(settings)
        equalizerDebounceJob?.cancel()
        if (debounceMs <= 0L) {
            pendingEqualizerSettings = null
            equalizerDebounceJob = null
            persistPlayback { setEqualizerSettings(settings) }
        } else {
            pendingEqualizerSettings = settings
            val app = getApplication<BestiaPopApplication>()
            equalizerDebounceJob =
                viewModelScope.launch {
                    delay(debounceMs)
                    pendingEqualizerSettings = null
                    app.launchProcessWork { playbackPreferences.setEqualizerSettings(settings) }
                }
        }
    }

    private val currentEqualizerSettings: EqualizerSettings
        get() = playbackPreferences.getCurrentEqualizerSettings() ?: playbackSettings.value.equalizerSettings

    private fun findTargetRule(
        activeRule: DynamicEqualizerRule?,
        currentSettings: EqualizerSettings,
    ): DynamicEqualizerRule? {
        if (!currentSettings.dynamicEnabled) return null
        if (activeRule != null) {
            return currentSettings.dynamicRules.firstOrNull { it.id == activeRule.id } ?: activeRule
        }
        val track = playbackRuntime.currentItem.value
        return resolveActiveRule(track, currentSettings.dynamicRules)
    }

    fun setEqualizerSettings(settings: EqualizerSettings) {
        persistEqualizerSettings(settings, debounceMs = 0L)
    }

    fun setEqualizerEnabled(enabled: Boolean) {
        val current = currentEqualizerSettings
        setEqualizerSettings(current.copy(enabled = enabled))
    }

    private fun updateActiveEqualizerCurve(
        activeRule: DynamicEqualizerRule?,
        debounceMs: Long = 0L,
        transform: (bandCount: Int, bandGainsDb: List<Float>, presetName: String) -> Triple<Int, List<Float>, String>?,
    ) {
        val current = currentEqualizerSettings
        val targetRule = findTargetRule(activeRule, current)
        if (targetRule != null && current.dynamicEnabled) {
            val updatedCurve = transform(targetRule.bandCount, targetRule.bandGainsDb, targetRule.presetName) ?: return
            val updatedRule =
                targetRule.copy(
                    bandCount = updatedCurve.first,
                    bandGainsDb = updatedCurve.second,
                    presetName = updatedCurve.third,
                )
            val updatedRules = current.dynamicRules.map { if (it.id == updatedRule.id) updatedRule else it }
            persistEqualizerSettings(current.copy(dynamicRules = updatedRules), debounceMs = debounceMs)
            return
        }
        val updatedCurve = transform(current.bandCount, current.bandGainsDb, current.presetName) ?: return
        persistEqualizerSettings(
            current.copy(
                bandCount = updatedCurve.first,
                bandGainsDb = updatedCurve.second,
                presetName = updatedCurve.third,
            ),
            debounceMs = debounceMs,
        )
    }

    fun setEqualizerBandCount(
        count: Int,
        activeRule: DynamicEqualizerRule? = null,
    ) {
        val clamped = count.coerceIn(MIN_EQUALIZER_BANDS, MAX_EQUALIZER_BANDS)
        updateActiveEqualizerCurve(activeRule) { bandCount, gainsDb, presetName ->
            if (clamped == bandCount) return@updateActiveEqualizerCurve null
            val newGains =
                adaptGainsForNewBandCount(
                    currentGains = gainsDb,
                    currentCount = bandCount,
                    newCount = clamped,
                    presetName = presetName,
                )
            Triple(clamped, newGains, presetName)
        }
    }

    fun setEqualizerBandGain(
        bandIndex: Int,
        gainDb: Float,
        activeRule: DynamicEqualizerRule? = null,
    ) {
        val clampedGain = gainDb.coerceIn(MIN_EQUALIZER_GAIN_DB, MAX_EQUALIZER_GAIN_DB)
        updateActiveEqualizerCurve(activeRule, debounceMs = 250L) { bandCount, gainsDb, _ ->
            val gains = gainsDb.toMutableList()
            if (bandIndex !in gains.indices || gains[bandIndex] == clampedGain) {
                return@updateActiveEqualizerCurve null
            }
            gains[bandIndex] = clampedGain
            Triple(bandCount, gains, EQUALIZER_PRESET_CUSTOM)
        }
    }

    fun setEqualizerPreset(
        presetName: String,
        activeRule: DynamicEqualizerRule? = null,
    ) {
        val preset = EQUALIZER_PRESETS.firstOrNull { it.name == presetName }
        updateActiveEqualizerCurve(activeRule) { bandCount, gainsDb, _ ->
            val newGains =
                if (preset != null) {
                    evaluatePresetGains(preset, centerFrequenciesForBandCount(bandCount))
                } else {
                    gainsDb
                }
            Triple(bandCount, newGains, presetName)
        }
    }

    fun resetEqualizer(activeRule: DynamicEqualizerRule? = null) {
        updateActiveEqualizerCurve(activeRule) { bandCount, _, _ ->
            Triple(bandCount, List(bandCount) { 0f }, EQUALIZER_PRESET_FLAT)
        }
    }

    fun setDynamicEqualizerEnabled(enabled: Boolean) {
        val current = currentEqualizerSettings
        setEqualizerSettings(current.copy(dynamicEnabled = enabled))
    }

    fun applyEqualizerRule(
        targetType: EqualizerTargetType,
        track: TrackMeta?,
        customName: String? = null,
        sourceRule: DynamicEqualizerRule? = null,
    ): Boolean {
        val currentEq = currentEqualizerSettings
        val effectiveSourceRule = sourceRule ?: findTargetRule(null, currentEq)
        val rule =
            createRuleForTarget(
                targetType = targetType,
                track = track,
                settings = currentEq,
                customName = customName,
                sourceRule = effectiveSourceRule,
            ) ?: return false
        val currentRules = currentEq.dynamicRules.toMutableList()
        val index =
            currentRules.indexOfFirst {
                it.id == rule.id || (it.targetType == rule.targetType && it.targetKey == rule.targetKey)
            }
        if (index >= 0) {
            currentRules[index] = rule
        } else {
            currentRules.add(0, rule)
        }
        persistEqualizerSettings(currentEq.copy(dynamicRules = currentRules), debounceMs = 0L)
        return true
    }

    fun removeEqualizerRule(ruleId: String) {
        val current = currentEqualizerSettings
        val updatedRules = current.dynamicRules.filterNot { it.id == ruleId }
        setEqualizerSettings(current.copy(dynamicRules = updatedRules))
    }

    fun loadRuleIntoEqualizer(rule: DynamicEqualizerRule) {
        val current = currentEqualizerSettings
        val active =
            if (current.dynamicEnabled) {
                resolveActiveRule(playbackRuntime.currentItem.value, current.dynamicRules)
            } else {
                null
            }
        val disableConflictingDynamic = active != null && active.id != rule.id
        setEqualizerSettings(
            current.copy(
                bandCount = rule.bandCount,
                bandGainsDb = rule.bandGainsDb,
                presetName = rule.presetName,
                dynamicEnabled = if (disableConflictingDynamic) false else current.dynamicEnabled,
            ),
        )
    }

    fun returnFromTransientSettings(): Boolean = uiNavigationCoordinator.returnFromTransientSettings()

    fun consumePendingSettingsSection(): String? = uiNavigationCoordinator.consumePendingSettingsSection()

    fun setStereoLeftGain(gain: Float) = audioVolumeCoordinator.setStereoLeftGain(gain)

    fun setStereoRightGain(gain: Float) = audioVolumeCoordinator.setStereoRightGain(gain)

    fun resetStereoBalance() = audioVolumeCoordinator.resetStereoBalance()

    fun setRememberShuffleOnLaunch(enabled: Boolean) {
        persistPlayback { setRememberShuffleOnLaunch(enabled) }
    }

    fun setRememberRepeatOnLaunch(enabled: Boolean) {
        persistPlayback { setRememberRepeatOnLaunch(enabled) }
    }

    fun setAutoplayOnLaunch(enabled: Boolean) {
        persistPlayback { setAutoplayOnLaunch(enabled) }
    }

    fun setClearShuffleOnManualPlay(enabled: Boolean) {
        persistPlayback { setClearShuffleOnManualPlay(enabled) }
    }

    fun setClearRepeatAllOnManualPlay(enabled: Boolean) {
        persistPlayback { setClearRepeatAllOnManualPlay(enabled) }
    }

    fun setClearRepeatOneOnManualPlay(enabled: Boolean) {
        persistPlayback { setClearRepeatOneOnManualPlay(enabled) }
    }

    fun setClearShuffleOnSkip(enabled: Boolean) {
        persistPlayback { setClearShuffleOnSkip(enabled) }
    }

    fun setClearRepeatOneOnSkip(enabled: Boolean) {
        persistPlayback { setClearRepeatOneOnSkip(enabled) }
    }

    fun setStreamSkipGraceSeconds(seconds: Int) {
        persistPlayback { setStreamSkipGraceSeconds(seconds) }
    }

    fun setOpenNowPlayingOnPlay(enabled: Boolean) {
        persistPlayback { setOpenNowPlayingOnPlay(enabled) }
    }

    fun setCrossfadeEnabled(enabled: Boolean) {
        persistPlayback { setCrossfadeEnabled(enabled) }
    }

    fun setCrossfadeDurationSeconds(seconds: Int) {
        persistPlayback { setCrossfadeDurationSeconds(seconds) }
    }

    private val storageMigrationsMutex = Mutex()

    fun runPendingStorageMigrations() {
        viewModelScope.launch(Dispatchers.IO) {
            awaitFirstCatalogLoaded()
            runPendingStorageMigrationsInternal()
        }
    }

    private suspend fun runPendingStorageMigrationsInternal() =
        storageMigrationsMutex.withLock {
            if (!libraryPreferences.isCanonicalAudioUrisMigrated()) {
                if (repository.migrateCanonicalAudioUris()) {
                    libraryPreferences.setCanonicalAudioUrisMigrated()
                }
            }
            if (!libraryPreferences.isSdStorageUrisMigrated()) {
                if (repository.migrateStorageAndSdUris()) {
                    if (libraryPreferences.isInitialScanCompleted() && libraryScanCoordinator.hasAudioPermission()) {
                        repository.scanMediaStore()
                    }
                    libraryPreferences.setSdStorageUrisMigrated()
                }
            }
        }

    private suspend fun restoreVolumeBoostIfNeeded() {
        val settings = playbackRuntime.awaitPlaybackSettings()
        audioVolumeCoordinator.restoreVolumeBoost(settings)
    }

    private fun persistPlayback(block: suspend PlaybackPreferencesRepository.() -> Unit) {
        viewModelScope.launch { playbackPreferences.block() }
    }

    private fun <T> playbackPref(
        initial: T,
        select: (PlaybackSettings) -> T,
    ): StateFlow<T> = playbackSettings.mapToUiState(viewModelScope, initial, transform = select)

    init {
        viewModelScope.launch {
            restoreVolumeBoostIfNeeded()
        }
        viewModelScope.launch {
            playbackRuntime.events.collect { toast(it) }
        }
        viewModelScope.launch {
            playbackRuntime.radioLoading.collect { loading ->
                if (!loading) {
                    _activeRadioTargetKey.value = null
                }
            }
        }
        viewModelScope.launch {
            listenBrainzPreferences.settingsFlow
                .distinctUntilChangedBy { Triple(it.userToken, it.username, it.enabled) }
                .drop(1)
                .collect { settings ->
                    if (settings.enabled && !settings.username.isNullOrBlank()) {
                        refreshDiscoverFeed()
                        refreshTopRelatedFeed()
                    }
                }
        }
        viewModelScope.launch {
            hydrateUiPreferences()
            awaitFirstCatalogLoaded()
            pruneRestoredLibraryStack()
        }

        viewModelScope.launch {
            libraryScanCoordinator.warnIfDatabaseWasDowngraded()
            ensureInitialLibraryImport(showRecoveryToast = true)
        }

        viewModelScope.launch(Dispatchers.IO) {
            genreTaxonomyRepository.initialize()
            awaitFirstCatalogLoaded()
            repository.allSongsFlow
                .map { songs ->
                    songs
                        .asSequence()
                        .map { it.genre.trim() }
                        .filter { it.isNotBlank() && it != Song.UNKNOWN_GENRE }
                        .toSet()
                }.distinctUntilChanged()
                .collectLatest { genres ->
                    val allowBackgroundNet =
                        connectivityObserver.isCurrentlyOnline() &&
                            (!connectivityObserver.isMetered() || downloadSettings.value.downloadOnMeteredNetwork)
                    if (genres.isNotEmpty() && allowBackgroundNet) {
                        genreTaxonomyRepository.resolveUnknownGenres(genres.toList())
                    }
                }
        }

        val uriMigrationsDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                awaitFirstCatalogLoaded()
                runPendingStorageMigrationsInternal()
            } finally {
                uriMigrationsDone.complete(Unit)
            }
            if (!libraryPreferences.isDuplicateRemoteSongsReconciled()) {
                repository.reconcileDuplicateRemoteSongs()
                libraryPreferences.setDuplicateRemoteSongsReconciled()
            }
            if (!libraryPreferences.isDeviceDateAddedMigrated()) {
                repository.migrateDateAddedFromDevice()
                libraryPreferences.setDeviceDateAddedMigrated()
            }
            if (!libraryPreferences.isEmbeddedFileTagsMigrated()) {
                val leftover = repository.migrateEmbeddedFileTags()
                libraryPreferences.setEmbeddedFileTagsMigrated()
                identifyReviewStore.removeSongIds(leftover.map { it.id }.toSet())
                identifyCoordinator.identifyImportedGaps(leftover)
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            awaitFirstLibraryIdle()
            uriMigrationsDone.await()
            libraryScanCoordinator.startSilentCorruptFileCrawler { batch ->
                identifyReviewStore.removeSongIds(batch.map { it.id }.toSet())
            }
            // One-shot: the migration leaves the album untouched below HIGH confidence, so without a
            // flag every cold start re-queried the same 'YouTube Music' rows over the network forever.
            if (!libraryPreferences.isLegacyYouTubeMusicMigrated()) {
                repository.migrateLegacyYouTubeMusicSongs()
                libraryPreferences.setLegacyYouTubeMusicMigrated()
            }
            val allowBackgroundNet =
                connectivityObserver.isCurrentlyOnline() &&
                    (!connectivityObserver.isMetered() || downloadSettings.value.downloadOnMeteredNetwork)
            if (allowBackgroundNet) {
                playlistCoordinator.enrichAllPlaylistsPendingArtworks()
            }
        }

        viewModelScope.launch {
            WebServerService.transfers
                .debounce(400)
                .collect { list ->
                    val newIds =
                        list.mapNotNull { transfer ->
                            val id = transfer.songId
                            if (transfer.state == WifiTransferState.DONE &&
                                id != null &&
                                id !in identifiedWifiSongIds
                            ) {
                                id
                            } else {
                                null
                            }
                        }
                    if (newIds.isEmpty()) return@collect
                    val songs =
                        withContext(Dispatchers.IO) {
                            repository.getSongsByIds(newIds)
                        }
                    if (songs.isEmpty()) return@collect
                    identifiedWifiSongIds += songs.map { it.id }
                    identifyImportedGaps(songs)
                }
        }

        viewModelScope.launch {
            processDownloadRuntime.events.collect { event ->
                when (event) {
                    is ProcessDownloadEvent.Completed -> {
                        playbackRuntime.upgradeMatchingRemoteQueueEntries(event.song)
                        rematchDiscoverAfterLibraryChange(extraSong = event.song)
                        if (event.source == ActiveDownloadSource.CATALOG ||
                            event.source == ActiveDownloadSource.LINK ||
                            event.source == ActiveDownloadSource.DISCOVER
                        ) {
                            toastSongInLibrary(event.song.title, LibraryToastKind.ADDED)
                        }
                    }
                }
            }
        }

        // Autosave can finish while no ViewModel exists. A retained/persisted SUCCESS triggers
        // rematching as soon as LB or CF detail is present again.
        viewModelScope.launch {
            combine(
                activeDownloads.map { rows ->
                    rows
                        .asSequence()
                        .filter {
                            it.source.lane == DownloadLane.AUTOSAVE &&
                                it.state == CandidateDownloadState.SUCCESS
                        }.mapNotNull { it.resultSongId }
                        .toSet()
                },
                lbPlaylistDetail.map { it.data != null },
                cfRecommendations.map { it.data != null },
            ) { savedSongIds, hasLbDetail, hasCfDetail ->
                Triple(savedSongIds, hasLbDetail, hasCfDetail)
            }.distinctUntilChanged()
                .collect { (savedSongIds, hasLbDetail, hasCfDetail) ->
                    if (savedSongIds.isNotEmpty() && (hasLbDetail || hasCfDetail)) {
                        rematchDiscoverAfterLibraryChange()
                    }
                }
        }

        // rawSongs, not libraryProjection.songs: the latter also re-emits on every search keystroke and sort
        // change, which restarted these network passes over the whole library each time.
        viewModelScope.launch(Dispatchers.IO) {
            artistPhotoAttempted.addAll(artistPhotoMissStore.loadActiveKeys())
            val persisted = runCatching { repository.getPersistedArtistPhotos() }.getOrDefault(emptyMap())
            if (persisted.isNotEmpty()) {
                artistPhotos.update { persisted + it }
                for (key in persisted.keys) {
                    val normKey = MetadataSplitter.artistIdentityKey(key)
                    if (normKey.isNotBlank()) artistPhotoAttempted.add(normKey)
                }
            }
            awaitFirstLibraryIdle()
            rawSongs
                .map { songs ->
                    val candidates =
                        MetadataSplitter.buildCandidateArtists(
                            songs,
                            { it.artist },
                            IdentifyRanking::isPlaceholderArtist,
                        )
                    val uniqueByNorm = LinkedHashMap<String, String>()
                    for (song in songs) {
                        for (token in MetadataSplitter.splitArtists(song.artist, candidates)) {
                            if (IdentifyRanking.isPlaceholderArtist(token)) continue
                            val norm = MetadataSplitter.artistIdentityKey(token)
                            if (norm.isNotBlank()) {
                                uniqueByNorm.putIfAbsent(norm, token)
                            }
                        }
                    }
                    uniqueByNorm
                }.distinctUntilChanged()
                .collect { artistByNorm ->
                    if (!connectivityObserver.isCurrentlyOnline()) return@collect
                    if (connectivityObserver.isMetered() && !downloadSettings.value.downloadOnMeteredNetwork) {
                        return@collect
                    }
                    val currentMap = artistPhotos.value
                    val unattempted =
                        artistByNorm.entries.filter { (norm, name) ->
                            norm !in artistPhotoAttempted &&
                                currentMap[norm].isNullOrBlank() &&
                                currentMap[name].isNullOrBlank()
                        }
                    if (unattempted.isEmpty()) return@collect
                    val semaphore = Semaphore(4)
                    for (chunk in unattempted.chunked(8)) {
                        if (!connectivityObserver.isCurrentlyOnline()) break
                        val results =
                            coroutineScope {
                                chunk
                                    .map { (norm, name) ->
                                        async {
                                            semaphore.withPermit {
                                                val lookup = MetadataFetcher.fetchArtistPhotoLookup(name)
                                                Triple(norm, name, lookup)
                                            }
                                        }
                                    }.awaitAll()
                            }
                        val fetched = ArrayList<Triple<String, String, String>>()
                        val confirmedMisses = ArrayList<String>()
                        for ((norm, name, lookup) in results) {
                            val photoUrl = lookup.url
                            if (!photoUrl.isNullOrEmpty()) {
                                artistPhotoAttempted.add(norm)
                                fetched.add(Triple(norm, name, photoUrl))
                            } else if (lookup.confirmedByServer) {
                                artistPhotoAttempted.add(norm)
                                confirmedMisses.add(norm)
                            }
                        }
                        if (confirmedMisses.isNotEmpty()) {
                            artistPhotoMissStore.markMisses(confirmedMisses)
                        }
                        if (fetched.isNotEmpty()) {
                            val newPhotos = LinkedHashMap<String, String>(fetched.size * 2)
                            for ((norm, name, photoUrl) in fetched) {
                                newPhotos[norm] = photoUrl
                                newPhotos[name] = photoUrl
                                runCatching { repository.saveArtistPhotoUri(name, photoUrl) }
                            }
                            artistPhotos.update { it + newPhotos }
                        }
                    }
                }
        }
    }

    fun updateSongDuration(
        songId: Long,
        durationMs: Long,
    ) {
        viewModelScope.launch {
            repository.updateSongDuration(songId, durationMs)
        }
    }

    fun setPhoneticGuideEnabled(enabled: Boolean) {
        lyricsCoordinator.setPhoneticGuideEnabled(enabled)
    }

    fun setJapanesePhoneticMode(mode: JapanesePhoneticMode) {
        lyricsCoordinator.setJapanesePhoneticMode(mode)
    }

    fun setAskBeforeGoogleTranslate(ask: Boolean) {
        lyricsCoordinator.setAskBeforeGoogleTranslate(ask)
    }

    fun cancelGoogleTranslatePrompt() {
        lyricsCoordinator.cancelGoogleTranslatePrompt()
    }

    fun confirmGoogleTranslate(
        song: Song,
        lines: List<String>,
    ) {
        lyricsCoordinator.confirmGoogleTranslate(song, lines)
    }

    fun toggleLyricsTranslation(
        song: Song,
        lines: List<String>,
    ) {
        lyricsCoordinator.toggleLyricsTranslation(song, lines)
    }

    fun ensureRomanization(
        songId: Long,
        lines: List<String>,
    ) {
        lyricsCoordinator.ensureRomanization(songId, lines)
    }

    fun getTranslatedLines(songId: Long): List<String>? = lyricsCoordinator.getTranslatedLines(songId)

    fun getRomanizedLines(songId: Long): List<String>? = lyricsCoordinator.getRomanizedLines(songId)

    fun clearLyricsFetchError() {
        lyricsCoordinator.clearFetchError()
    }

    fun ensureLyrics(
        song: Song,
        force: Boolean = false,
    ) {
        lyricsCoordinator.ensureLyrics(song, force)
    }

    fun retryFetchLyrics(song: Song) {
        lyricsCoordinator.retryFetchLyrics(song)
    }

    fun enhanceSongMetadataAndLyrics(song: Song) {
        lyricsCoordinator.enhanceSongMetadataAndLyrics(song)
    }

    fun playSong(
        song: Song,
        playlistOrQueue: List<Song> = emptyList(),
        applyManualModes: Boolean = true,
        openNowPlaying: Boolean = true,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playSong(song, playlistOrQueue, applyManualModes, openNowPlaying)
    }

    fun playSearchedSong(
        song: Song,
        filteredCollection: List<Song>,
        fullCollection: List<Song>,
    ) {
        commitActiveSearchToHistory()
        if (enqueueLibraryOnSearch.value && fullCollection.isNotEmpty()) {
            val queue =
                buildSearchPlaybackQueueUseCase.execute(
                    seedSong = song,
                    fullCollection = fullCollection,
                )
            playCollection(queue, startIndex = 0)
        } else {
            val index = filteredCollection.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
            playCollection(filteredCollection, startIndex = index)
        }
    }

    fun playPlayableCollection(
        items: List<PlayableItem>,
        startIndex: Int = 0,
        fromRadio: Boolean = false,
        rotate: Boolean = true,
        applyManualModes: Boolean = true,
        startShuffled: Boolean = false,
        origin: DiscoverPlaybackOrigin = DiscoverPlaybackOrigin.None,
        resumeAtMs: Long? = null,
        openNowPlaying: Boolean = true,
    ) {
        if (!fromRadio) {
            commitActiveSearchToHistory()
        }
        playbackExecutionCoordinator.playPlayableCollection(
            items,
            startIndex,
            fromRadio,
            rotate,
            applyManualModes,
            startShuffled,
            origin,
            resumeAtMs,
            openNowPlaying,
        )
    }

    fun catalogPreviewKeyFor(track: OnlineCatalogTrack): String = playbackExecutionCoordinator.catalogPreviewKeyForTrack(track)

    fun playOnlineCatalogTrackAsStream(
        track: OnlineCatalogTrack,
        openNowPlaying: Boolean = true,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playOnlineCatalogTrackAsStream(track, openNowPlaying)
    }

    /** Returns matched local (non-remote) Song from library index in O(1) time. */
    fun findLocalSongFor(meta: TrackMeta): Song? = playbackExecutionCoordinator.findLocalSongFor(meta)

    /** Plays local version if available in library; otherwise falls back to online stream. If [collection] is provided, enqueues rest of collection. */
    fun playCatalogOrLocalTrack(
        track: OnlineCatalogTrack,
        collection: List<OnlineCatalogTrack> = emptyList(),
        startShuffled: Boolean = false,
        openNowPlaying: Boolean = true,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playCatalogOrLocalTrack(track, collection, startShuffled, openNowPlaying)
    }

    /** Enqueues local version if available in library; otherwise enqueues online stream. */
    fun enqueueCatalogOrLocalTrack(track: OnlineCatalogTrack) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.enqueueCatalogOrLocalTrack(track)
        toast("Canción añadida a la cola")
    }

    /** Plays collection of candidates, resolving any available local tracks to avoid streaming. */
    fun playCatalogCandidates(
        candidates: List<CatalogTrackCandidate>,
        startIndex: Int = 0,
        startShuffled: Boolean = false,
        openNowPlaying: Boolean = true,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playCatalogCandidates(candidates, startIndex, startShuffled, openNowPlaying)
    }

    /** Plays collection of candidates starting at [startCandidate]. */
    fun playCatalogCandidates(
        candidates: List<CatalogTrackCandidate>,
        startCandidate: CatalogTrackCandidate,
        startShuffled: Boolean = false,
        openNowPlaying: Boolean = true,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playCatalogCandidates(candidates, startCandidate, startShuffled, openNowPlaying)
    }

    /** Plays a single catalog candidate using local file if present, or streaming, enqueuing the rest of [collection] if provided. */
    fun playCatalogCandidate(
        candidate: CatalogTrackCandidate,
        collection: List<CatalogTrackCandidate> = emptyList(),
        startShuffled: Boolean = false,
        openNowPlaying: Boolean = true,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playCatalogCandidate(candidate, collection, startShuffled, openNowPlaying)
    }

    /** Level 2: Downloads a single catalog candidate preserving all candidate matches and identity. */
    fun downloadCatalogCandidate(
        candidate: CatalogTrackCandidate,
        source: ActiveDownloadSource = ActiveDownloadSource.CATALOG,
        targetPlaylistId: Long? = null,
    ) {
        commitActiveSearchToHistory()
        val targetTrack = candidate.currentTrack ?: candidate.effectiveTrack
        val resolvedPlaylistId =
            targetPlaylistId ?: (
                catalogCollection.value.takeIf { it.kind == CatalogCollectionKind.PLAYLIST }?.let {
                    catalogDownloadCoordinator.currentBatchPlaylistId
                }
            )
        val explicitId =
            if (source == ActiveDownloadSource.BATCH) {
                TrackMatchKeys.batchDownloadIdFor(candidate.artist, candidate.title)
            } else {
                null
            }
        downloadOnlineTrack(
            track = targetTrack,
            source = source,
            targetPlaylistId = resolvedPlaylistId,
            existingCandidates = candidate.candidates,
            currentCandidateIndex = candidate.currentCandidateIndex,
            lookupIdentity = candidate.identity,
            explicitId = explicitId,
        )
    }

    /** Returns status of track in library (DOWNLOADED, SAVED_REMOTE, or NOT_IN_LIBRARY) in O(1). */
    fun getTrackLibraryStatus(meta: TrackMeta): ItemLibraryStatus {
        val index = libraryLookupIndex.value
        val song =
            TrackMatchKeys.lookupLocalSong(
                index = index.allSongsByMatchKey,
                meta = meta,
                songsByArtistKey = index.songsByArtistKey,
            ) ?: return ItemLibraryStatus.NOT_IN_LIBRARY
        return if (song.isRemote) ItemLibraryStatus.SAVED_REMOTE else ItemLibraryStatus.DOWNLOADED
    }

    /** Returns status of album in library (DOWNLOADED, SAVED_REMOTE, or NOT_IN_LIBRARY) in O(1). */
    fun getAlbumLibraryStatus(
        albumTitle: String,
        artistName: String,
    ): ItemLibraryStatus {
        val indices = libraryLookupIndex.value
        val key = albumArtistKey(artistName, albumTitle)
        val albumKey = albumIdentityKey(albumTitle)
        return indices.albumStatusByArtistAndAlbum[key]
            ?: indices.albumStatusByTitle[albumKey]
            ?: ItemLibraryStatus.NOT_IN_LIBRARY
    }

    /** Level 2: Returns status of album in library for a [CatalogAlbum]. */
    fun getAlbumLibraryStatus(album: CatalogAlbum): ItemLibraryStatus = getAlbumLibraryStatus(album.title, album.artist)

    /** Level 2: Returns status of album in library for a local [Album]. */
    fun getAlbumLibraryStatus(album: Album): ItemLibraryStatus = getAlbumLibraryStatus(album.name, album.artist)

    /** Preview local file while reviewing identify candidates (toggle if already current). */
    fun previewIdentifyLocalSong(song: Song) = playbackExecutionCoordinator.previewIdentifyLocalSong(song)

    /** Stream-preview a ranked identify candidate via YouTube (same path as catalog). */
    fun previewIdentifyCandidate(candidate: IdentifyCandidate) = playbackExecutionCoordinator.previewIdentifyCandidate(candidate)

    fun clearCatalogPreview() = playbackExecutionCoordinator.clearCatalogPreview()

    /** Stops active catalog preview and pauses playback if currently playing. */
    fun stopCatalogPreview() = playbackExecutionCoordinator.stopCatalogPreview()

    // Unified Collection / Group Pipeline ("Everything is a Playlist")
    fun playCollection(
        songs: List<Song>,
        startIndex: Int = 0,
        startShuffled: Boolean = false,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playCollection(songs, startIndex, startShuffled)
    }

    fun playCollection(
        songs: List<Song>,
        startShuffled: Boolean,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playCollection(songs, startShuffled)
    }

    fun playCollection(
        songs: List<Song>,
        startSong: Song,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playCollection(songs, startSong)
    }

    /**
     * Level 1: Core pipeline for executing playback actions on any collection of songs.
     */
    fun executeGroupPlayback(
        songs: List<Song>,
        action: GroupPlaybackAction,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.executeGroupPlayback(songs, action)
    }

    // Unified Group / Aggregate Actions ("Everything is a Collection")
    fun playAlbum(
        albumName: String,
        startShuffled: Boolean = false,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playAlbum(albumName, startShuffled)
    }

    fun playAlbum(
        album: Album,
        startShuffled: Boolean = false,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playAlbum(album, startShuffled)
    }

    fun playAlbumNext(albumName: String) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playAlbumNext(albumName)
    }

    fun playAlbumNext(album: Album) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playAlbumNext(album)
    }

    fun enqueueAlbum(albumName: String) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.enqueueAlbum(albumName)
    }

    fun enqueueAlbum(album: Album) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.enqueueAlbum(album)
    }

    fun playArtist(
        artistName: String,
        startShuffled: Boolean = false,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playArtist(artistName, startShuffled)
    }

    fun playArtistNext(artistName: String) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playArtistNext(artistName)
    }

    fun enqueueArtist(artistName: String) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.enqueueArtist(artistName)
    }

    fun playGenre(
        genreName: String,
        startShuffled: Boolean = false,
    ) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playGenre(genreName, startShuffled)
    }

    fun playGenreNext(genreName: String) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playGenreNext(genreName)
    }

    fun enqueueGenre(genreName: String) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.enqueueGenre(genreName)
    }

    fun identifyAlbum(album: Album) =
        runIfOnline {
            val albumSongs = songsForAlbum(libraryProjection.unfilteredSongs.value, album.name)
            if (albumSongs.isNotEmpty()) {
                openIdentifySetup(albumSongs, contextTitle = "Álbum: ${album.displayName}")
            }
        }

    fun identifyAlbum(albumName: String) =
        runIfOnline {
            val album = findMatchingAlbum(libraryProjection.unfilteredAlbums.value, albumName)
            if (album != null) {
                val albumSongs = songsForAlbum(libraryProjection.unfilteredSongs.value, album.name)
                if (albumSongs.isNotEmpty()) {
                    openIdentifySetup(albumSongs, contextTitle = "Álbum: ${album.displayName}")
                }
            } else {
                val albumSongs = songsForAlbum(libraryProjection.unfilteredSongs.value, albumName)
                if (albumSongs.isNotEmpty()) {
                    openIdentifySetup(albumSongs, contextTitle = "Álbum: $albumName")
                }
            }
        }

    fun resolveAlbumArtwork(song: Song): String? = libraryProjection.resolveAlbumArtwork(song)

    fun setAlbumArtwork(
        albumName: String,
        artworkUri: String,
    ) {
        libraryEditCoordinator.setAlbumArtwork(albumName, artworkUri)
    }

    /**
     * Save album metadata, or set [pendingAlbumMerge] when [displayName] collides with
     * another album (checked against Room, not the search-filtered UI list).
     */
    fun requestSaveAlbumMetadata(
        source: Album,
        displayName: String,
        artist: String,
        genre: String,
        year: Int,
        artworkUri: String?,
        propagateToSongs: Boolean,
    ) {
        libraryEditCoordinator.requestSaveAlbumMetadata(
            source = source,
            displayName = displayName,
            artist = artist,
            genre = genre,
            year = year,
            artworkUri = artworkUri,
            propagateToSongs = propagateToSongs,
        )
    }

    fun confirmPendingAlbumMerge() {
        libraryEditCoordinator.confirmPendingAlbumMerge()
    }

    fun dismissPendingAlbumMerge() {
        libraryEditCoordinator.dismissPendingAlbumMerge()
    }

    fun mergeAlbumInto(
        sourceAlbumKey: String,
        targetAlbumKey: String,
    ) {
        libraryEditCoordinator.mergeAlbumInto(sourceAlbumKey, targetAlbumKey)
    }

    fun shuffleCollection(songs: List<Song>) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.shuffleCollection(songs)
    }

    fun enqueueCollection(songs: List<Song>) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.enqueueCollection(songs)
    }

    fun togglePlayPause() {
        playbackRuntime.togglePlayPause()
    }

    fun skipToNext() {
        playbackRuntime.skipToNext()
    }

    fun skipToPrevious() {
        playbackRuntime.skipToPrevious()
    }

    fun seekTo(positionMs: Long) {
        playbackRuntime.seekTo(positionMs)
    }

    fun seekToAndPlay(positionMs: Long) {
        playbackRuntime.seekToAndPlay(positionMs)
    }

    fun toggleRepeatMode() {
        playbackRuntime.toggleRepeatMode()
    }

    fun toggleShuffle() {
        playbackRuntime.toggleShuffle()
    }

    // Queue Management
    fun addToQueue(song: Song) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.addToQueue(song)
    }

    fun addToQueueBatch(songs: List<Song>) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.addToQueueBatch(songs)
    }

    fun addPlayableBatch(items: List<PlayableItem>) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.addPlayableBatch(items)
    }

    fun setRadioPreferredMode(mode: RadioMode) {
        playbackRuntime.setRadioPreferredMode(mode)
    }

    private fun resolvePreferredRadioMode(
        mode: RadioMode?,
        networkOnline: Boolean = connectivityObserver.isCurrentlyOnline(),
    ): RadioMode =
        when {
            mode != null -> {
                mode
            }

            playbackRuntime.preferredRadioModeOrNull() != null -> {
                playbackRuntime.preferredRadioModeOrNull()!!
            }

            networkOnline -> {
                RadioMode.BOTH
            }

            else -> {
                RadioMode.KNOWN
            }
        }

    /**
     * Multi-select → similares preview (does **not** mutate the playback queue / radio session).
     */
    fun previewSimilarFromSelection(
        songs: List<Song>,
        mode: RadioMode? = null,
    ) {
        val seeds =
            songs
                .asSequence()
                .map { it.toPlayableItem() }
                .filter { it.artist.isNotBlank() && it.title.isNotBlank() }
                .take(RadioEngine.MAX_SEEDS)
                .toList()
        if (seeds.isEmpty()) {
            toastRadioNeedsSeed()
            return
        }
        similarPlaylistCoordinator.open(seeds, mode)
    }

    fun openSimilarPreview(
        seeds: List<PlayableItem>,
        mode: RadioMode? = null,
    ) = similarPlaylistCoordinator.open(seeds, mode)

    fun dismissSimilarPreview() = similarPlaylistCoordinator.dismiss()

    fun toggleSimilarPreviewItem(key: String) = similarPlaylistCoordinator.toggleItem(key)

    fun setSimilarPreviewMode(mode: RadioMode) = similarPlaylistCoordinator.setMode(mode)

    fun setSimilarPreviewPlaylistName(name: String) = similarPlaylistCoordinator.setPlaylistName(name)

    fun confirmSimilarPreviewAsPlaylist(
        name: String? = null,
        downloadMissing: Boolean = false,
    ) = similarPlaylistCoordinator.confirmAsPlaylist(name, downloadMissing)

    fun playSimilarPreview() = similarPlaylistCoordinator.play()

    fun enqueueSimilarPreview() = similarPlaylistCoordinator.enqueue()

    fun stopRadio() {
        playbackRuntime.stopRadio()
    }

    fun clearRadioError() {
        playbackRuntime.clearRadioError()
    }

    fun startRadio(
        seedSong: Song? = null,
        seedPlayable: PlayableItem? = null,
        mode: RadioMode? = null,
        auto: Boolean = false,
        announceMode: Boolean = false,
    ) {
        commitActiveSearchToHistory()
        playbackRuntime.startRadio(
            seedSong = seedSong,
            seedPlayable = seedPlayable,
            mode = mode,
            auto = auto,
            announceMode = announceMode,
        )
        if (!playbackRuntime.radioLoading.value) {
            _activeRadioTargetKey.value = null
        }
    }

    fun startRadioForArtist(artistName: String) {
        commitActiveSearchToHistory()
        _activeRadioTargetKey.value = "artist:$artistName"
        toast("Iniciando radio de $artistName…")
        val targetKey = MetadataSplitter.artistIdentityKey(artistName)
        val indexedSongs =
            if (targetKey.isNotBlank()) libraryLookupIndex.value.songsByArtistKey[targetKey].orEmpty() else emptyList()
        if (indexedSongs.isNotEmpty()) {
            startRadio(seedSong = indexedSongs.random())
            return
        }
        val feedTrack =
            topRelatedFeed.value.topTracks.firstOrNull {
                it.artist.equals(artistName, ignoreCase = true)
            }
        if (feedTrack != null) {
            startRadioForTrack(feedTrack)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val artistSongs =
                withContext(Dispatchers.Default) {
                    songsForArtist(libraryProjection.unfilteredSongs.value, artistName)
                }
            if (artistSongs.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    startRadio(seedSong = artistSongs.random())
                }
                return@launch
            }
            val onlineTracks =
                runCatching {
                    MetadataFetcher.fetchArtistTopTracks(artistName)
                }.getOrDefault(emptyList())
            val candidate =
                onlineTracks.firstOrNull()
                    ?: runCatching { MetadataFetcher.fetchItunesArtistSongs(artistName, limit = 5) }
                        .getOrDefault(emptyList())
                        .firstOrNull()
            withContext(Dispatchers.Main) {
                if (candidate != null) {
                    val remote = PlayableItem.remoteFrom(identity = candidate.toIdentity())
                    startRadio(seedPlayable = remote)
                } else {
                    _activeRadioTargetKey.value = null
                    toast("No se encontraron canciones para $artistName")
                    selectArtistForInspection(artistName)
                }
            }
        }
    }

    fun startRadioForAlbum(album: RelatedAlbumItem) {
        commitActiveSearchToHistory()
        _activeRadioTargetKey.value = "album:${album.artist}|${album.title}"
        toast("Iniciando radio de ${album.title}…")
        viewModelScope.launch(Dispatchers.IO) {
            val allAlbumSongs =
                withContext(Dispatchers.Default) {
                    songsForAlbum(libraryProjection.unfilteredSongs.value, album.title)
                }
            val albumSongs =
                allAlbumSongs.filter { it.artist.equals(album.artist, ignoreCase = true) }.ifEmpty { allAlbumSongs }
            if (albumSongs.isNotEmpty()) {
                withContext(Dispatchers.Main) {
                    startRadio(seedSong = albumSongs.random())
                }
                return@launch
            }
            val feedTrack =
                topRelatedFeed.value.topTracks.firstOrNull {
                    it.album.equals(album.title, ignoreCase = true) ||
                        it.artist.equals(album.artist, ignoreCase = true)
                }
            if (feedTrack != null) {
                withContext(Dispatchers.Main) {
                    startRadioForTrack(feedTrack)
                }
                return@launch
            }
            val tracks =
                runCatching {
                    MetadataFetcher.fetchAlbumTrackCandidates(
                        albumId = "",
                        albumTitle = album.title,
                        artistName = album.artist,
                        albumCoverUrl = album.artworkUri,
                    )
                }.getOrDefault(emptyList())
            val candidate =
                tracks.firstOrNull {
                    it.artist.equals(album.artist, ignoreCase = true)
                } ?: tracks.firstOrNull()
            withContext(Dispatchers.Main) {
                if (candidate != null) {
                    val remote = PlayableItem.remoteFrom(identity = candidate.toIdentity())
                    startRadio(seedPlayable = remote)
                } else {
                    _activeRadioTargetKey.value = null
                    toast("No se encontraron canciones para ${album.title}")
                    selectAlbumForInspection(album)
                }
            }
        }
    }

    fun startRadioForTrack(track: RelatedTrackItem) {
        commitActiveSearchToHistory()
        _activeRadioTargetKey.value = "track:${track.artist}|${track.title}"
        toast("Iniciando radio de ${track.title}…")
        if (track.localSong != null) {
            startRadio(seedSong = track.localSong)
        } else {
            val index = libraryLookupIndex.value
            val local =
                TrackMatchKeys.lookupLocalSong(
                    index = index.allSongsByMatchKey,
                    meta = track,
                    songsByArtistKey = index.songsByArtistKey,
                )
            if (local != null) {
                startRadio(seedSong = local)
            } else {
                val remote = PlayableItem.remoteFrom(identity = track.identity)
                startRadio(seedPlayable = remote)
            }
        }
    }

    fun playNextInQueue(song: Song) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playNextInQueue(song)
    }

    fun playNextBatch(songs: List<Song>) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playNextBatch(songs)
    }

    fun playNextPlayableBatch(items: List<PlayableItem>) {
        commitActiveSearchToHistory()
        playbackExecutionCoordinator.playNextPlayableBatch(items)
    }

    fun addSongsToPlaylist(
        playlistId: Long,
        songs: List<Song>,
    ) = addSongsToPlaylist(playlistId, songs.map { it.id })

    @JvmName("addSongsToPlaylistByIds")
    fun addSongsToPlaylist(
        playlistId: Long,
        songIds: List<Long>,
        onAdded: (() -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        viewModelScope.launch {
            repository.addSongsToPlaylist(playlistId, songIds)
            onAdded?.invoke()
        }
    }

    suspend fun playlistsContainingSong(songId: Long): List<Playlist> {
        val ids = repository.getPlaylistIdsForSong(songId).toSet()
        if (ids.isEmpty()) return emptyList()
        return repository.playlistsFlow.first().filter { it.id in ids }
    }

    fun deleteSongsFromApp(songs: List<Song>) {
        libraryEditCoordinator.deleteSongsFromApp(songs)
    }

    fun updateSongMetadata(
        songId: Long,
        title: String,
        artist: String,
        album: String,
        genre: String,
        year: Int = 0,
        trackNumber: Int = 0,
    ) {
        libraryEditCoordinator.updateSongMetadata(songId, title, artist, album, genre, year, trackNumber)
    }

    fun updateSongLyrics(
        songId: Long,
        lyrics: String?,
    ) {
        lyricsCoordinator.updateSongLyrics(songId, lyrics)
    }

    suspend fun songById(id: Long): Song? = repository.getSongById(id)

    fun fetchSongLyrics(
        song: Song,
        onResult: (String?) -> Unit,
    ) {
        lyricsCoordinator.fetchSongLyrics(song, onResult)
    }

    fun deleteSongsFromDevice(songs: List<Song>) {
        libraryEditCoordinator.deleteSongsFromDevice(songs)
    }

    fun consumeDeviceDeletePrompt() = libraryEditCoordinator.consumeDeviceDeletePrompt()

    fun resolveDeviceDeleteConfirmation(granted: Boolean) {
        libraryEditCoordinator.resolveDeviceDeleteConfirmation(granted)
    }

    fun removeFromQueue(index: Int) {
        playbackRuntime.removeFromQueue(index)
    }

    fun removeFromQueue(queueEntryId: String): Boolean = playbackRuntime.removeFromQueue(queueEntryId)

    fun clearQueue() {
        playbackRuntime.clearQueue()
    }

    fun moveQueueItem(
        fromIndex: Int,
        toIndex: Int,
    ) {
        playbackRuntime.moveQueueItem(fromIndex, toIndex)
    }

    fun moveDisplayQueueItem(
        fromIndex: Int,
        toIndex: Int,
    ) {
        if (fromIndex == toIndex) return
        moveQueueItem(fromIndex, toIndex)
    }

    fun skipToQueueIndex(index: Int) {
        playbackRuntime.skipToQueueIndex(index)
    }

    // Search and Sort
    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSortOption(option: SortOption) {
        if (_sortOption.value == option) return
        _sortOption.value = option
        _sortDirection.value = SortDirection.defaultFor(option)
        viewModelScope.launch { libraryPreferences.setSortOptionName(option.name) }
    }

    fun setSortDirection(direction: SortDirection) {
        if (_sortDirection.value == direction) return
        _sortDirection.value = direction
        viewModelScope.launch {
            libraryPreferences.setSortDirectionName(direction.name, _sortOption.value.name)
        }
    }

    fun toggleSortDirection() {
        setSortDirection(
            if (_sortDirection.value == SortDirection.ASC) SortDirection.DESC else SortDirection.ASC,
        )
    }

    fun setLibraryViewMode(mode: LibraryViewMode) {
        if (_libraryViewMode.value == mode) return
        _libraryViewMode.value = mode
        viewModelScope.launch { libraryPreferences.setViewModeName(mode.name) }
    }

    fun toggleLibraryViewMode() {
        val next =
            if (_libraryViewMode.value == LibraryViewMode.ALBUM_GROUPS) {
                LibraryViewMode.FLAT
            } else {
                LibraryViewMode.ALBUM_GROUPS
            }
        setLibraryViewMode(next)
    }

    fun setSelectedNavIndex(
        index: Int,
        persist: Boolean = true,
    ) = uiNavigationCoordinator.setSelectedNavIndex(index, persist)

    fun resetHomeSubNavigation() = uiNavigationCoordinator.resetHomeSubNavigation()

    fun resetSettingsSubNavigation() = uiNavigationCoordinator.resetSettingsSubNavigation()

    fun openDownloadsTabTransient() = uiNavigationCoordinator.openDownloadsTabTransient()

    fun setLibraryBrowseFilter(filter: LibraryBrowseFilter) = uiNavigationCoordinator.setLibraryBrowseFilter(filter)

    fun openLibraryAlbum(
        name: String,
        fromNestedParent: Boolean = false,
    ) {
        commitActiveSearchToHistory()
        uiNavigationCoordinator.openLibraryAlbum(name, fromNestedParent)
    }

    fun openLibraryArtist(name: String) {
        commitActiveSearchToHistory()
        uiNavigationCoordinator.openLibraryArtist(name)
    }

    fun openLibraryGenre(name: String) {
        commitActiveSearchToHistory()
        uiNavigationCoordinator.openLibraryGenre(name)
    }

    fun closeLibraryAlbum() = uiNavigationCoordinator.closeLibraryAlbum()

    fun closeLibraryArtist() = uiNavigationCoordinator.closeLibraryArtist()

    fun closeLibraryGenre() = uiNavigationCoordinator.closeLibraryGenre()

    fun popLibraryNested() {
        val currentAlbum = navigation.value.libraryStack.albumName
        if (currentAlbum != null) {
            val cat = catalogCollection.value
            val catTitle = cat.title
            if (catTitle != null && (catTitle.equals(currentAlbum, ignoreCase = true) || albumNamesMatch(catTitle, currentAlbum))) {
                clearSelectedCollection()
            }
        }
        uiNavigationCoordinator.popLibraryNested()
    }

    fun renameRestoredLibraryAlbum(
        sourceKey: String,
        targetKey: String,
    ) = uiNavigationCoordinator.renameRestoredLibraryAlbum(sourceKey, targetKey)

    fun openLocalPlaylist(id: Long) {
        commitActiveSearchToHistory()
        uiNavigationCoordinator.openLocalPlaylist(id)
    }

    fun openListenBrainzPlaylistDetail(mbid: String) = uiNavigationCoordinator.openListenBrainzPlaylistDetail(mbid)

    fun openCfRecommendationsDetail() = uiNavigationCoordinator.openCfRecommendationsDetail()

    fun closePlaylistDetail() = uiNavigationCoordinator.closePlaylistDetail()

    fun dismissDiscoverDetails() {
        catalogInspectionCoordinator.clearAllSelectedCollections()
        uiNavigationCoordinator.dismissDiscoverDetails()
    }

    fun clearLibraryNavigation() = uiNavigationCoordinator.clearLibraryNavigation()

    fun updateNavigation(transform: (UiNavigationState) -> UiNavigationState): Boolean = uiNavigationCoordinator.updateNavigation(transform)

    private fun closeDiscoverSessionUi() {
        closeListenBrainzPlaylist()
    }

    private suspend fun hydrateUiPreferences() {
        val startedAt = System.nanoTime()
        val display = libraryPreferences.displaySettingsFlow.first()
        _sortOption.value = parseSortOption(display.sortOptionName)
        _sortDirection.value = parseSortDirection(display.sortDirectionName)
        _libraryViewMode.value = parseLibraryViewMode(display.viewModeName)

        val nav = libraryPreferences.navSnapshotFlow.first()
        uiNavigationCoordinator.applyNavSnapshot(nav)
        libraryPrefsReady.value = true
        val ms = (System.nanoTime() - startedAt) / 1_000_000L
        PlaybackDiagnostics.log(PlaybackDiagnostics.TAG_LIFECYCLE, "prefsReady in ${ms}ms")

        uiNavigationCoordinator.pruneRestoredLocalPlaylist(playlists.first())
        if (selectedNavIndex.value == NAV_PLAYLISTS) {
            uiNavigationCoordinator.maybeRestoreDiscoverDetail()
        }
    }

    private suspend fun pruneRestoredLibraryStack() {
        val songs =
            libraryProjection.unfilteredSongs.value.ifEmpty {
                repository.allSongsFlow.first()
            }
        uiNavigationCoordinator.pruneRestoredLibraryStack(songs)
    }

    private fun persistNavSnapshot(): Unit = uiNavigationCoordinator.persistNavSnapshot()

    private fun parseSortOption(name: String): SortOption = SortOption.entries.find { it.name == name } ?: SortOption.TITLE

    private fun parseSortDirection(name: String): SortDirection = SortDirection.entries.find { it.name == name } ?: SortDirection.ASC

    private fun parseLibraryViewMode(name: String): LibraryViewMode =
        LibraryViewMode.entries.find { it.name == name } ?: LibraryViewMode.ALBUM_GROUPS

    // SAF Import
    fun importFolder(treeUri: Uri) = libraryScanCoordinator.importFolder(treeUri)

    /**
     * First-install (or post-uninstall) disk import: BestiaPop folder + MediaStore.
     */
    fun ensureInitialLibraryImport(showRecoveryToast: Boolean = false) =
        libraryScanCoordinator.ensureInitialLibraryImport(showRecoveryToast)

    /**
     * Online identify: Phase 1 lookup + score, auto-apply HIGH,
     * enqueue MEDIUM/LOW/NONE. [force] always looks up (manual setup). [showReview] opens the overlay.
     * Songs already pending review are skipped (no network).
     */
    fun identifySongs(
        songs: List<Song>,
        force: Boolean = false,
        showReview: Boolean = true,
        fields: IdentifyApplyFields = IdentifyApplyFields.ALL,
        fillGapsOnly: Boolean = false,
    ) = identifyCoordinator.identifySongs(songs, force, showReview, fields, fillGapsOnly)

    /** Import/WiFi: identify only songs with missing/placeholder tags; do not open overlay. */
    fun identifyImportedGaps(songs: List<Song>) = identifyCoordinator.identifyImportedGaps(songs)

    /** Single-song identify: open existing pending item, or open setup configuration dialog. */
    fun identifySongForReview(song: Song) =
        runIfOnline {
            identifyCoordinator.identifySongForReview(song)
        }

    fun openIdentifySetup(
        songs: List<Song>,
        contextTitle: String = "",
    ) {
        commitActiveSearchToHistory()
        identifyCoordinator.openIdentifySetup(songs, contextTitle)
    }

    fun setIdentifySetupFields(fields: IdentifyApplyFields) = identifyCoordinator.setIdentifySetupFields(fields)

    fun setIdentifySetupOnlyGaps(onlyGaps: Boolean) = identifyCoordinator.setIdentifySetupOnlyGaps(onlyGaps)

    fun setIdentifyReviewApplyFields(fields: IdentifyApplyFields) = identifyCoordinator.setIdentifyReviewApplyFields(fields)

    fun dismissIdentifySetup() = identifyCoordinator.dismissIdentifySetup()

    fun confirmIdentifySetup() = identifyCoordinator.confirmIdentifySetup()

    fun cancelIdentify() = identifyCoordinator.cancelIdentify()

    fun cancelIdentifySearch() = identifyCoordinator.cancelIdentifySearch()

    fun showIdentifyReview() = identifyCoordinator.showIdentifyReview()

    fun startIdentifyItemReview(groupKey: String? = null) = identifyCoordinator.startIdentifyItemReview(groupKey)

    fun returnIdentifyReviewOverview() = identifyCoordinator.returnIdentifyReviewOverview()

    fun applyIdentifyAlbumGroup(key: String) = identifyCoordinator.applyIdentifyAlbumGroup(key)

    fun searchAlbumCandidates(
        groupKey: String,
        query: String,
    ) = identifyCoordinator.searchAlbumCandidates(groupKey, query)

    fun selectAlbumCandidate(
        groupKey: String,
        index: Int,
    ) = identifyCoordinator.selectAlbumCandidate(groupKey, index)

    private fun pruneIdentifyReview(ids: Set<Long>) = identifyCoordinator.pruneIdentifyReview(ids)

    fun selectIdentifyCandidate(index: Int) = identifyCoordinator.selectIdentifyCandidate(index)

    fun setIdentifySearchDraft(query: String) = identifyCoordinator.setIdentifySearchDraft(query)

    fun setIdentifySearchFilterArtist(value: String) = identifyCoordinator.setIdentifySearchFilterArtist(value)

    fun setIdentifySearchFilterAlbum(value: String) = identifyCoordinator.setIdentifySearchFilterAlbum(value)

    fun setIdentifySearchFilterYear(value: String) = identifyCoordinator.setIdentifySearchFilterYear(value)

    fun toggleIdentifySearchField(show: Boolean? = null) = identifyCoordinator.toggleIdentifySearchField(show)

    fun toggleIdentifySearchFilters(show: Boolean? = null) = identifyCoordinator.toggleIdentifySearchFilters(show)

    fun searchIdentifyCandidates() = identifyCoordinator.searchIdentifyCandidates()

    fun loadMoreIdentifyCandidates() = identifyCoordinator.loadMoreIdentifyCandidates()

    fun applySelectedIdentifyCandidate() = identifyCoordinator.applySelectedIdentifyCandidate()

    fun skipIdentifyReviewItem() = identifyCoordinator.skipIdentifyReviewItem()

    fun dismissIdentifyReview() = identifyCoordinator.dismissIdentifyReview()

    fun skipAllIdentifyReview() = identifyCoordinator.skipAllIdentifyReview()

    fun applyRemainingIdentifySuggestions() = identifyCoordinator.applyRemainingIdentifySuggestions()

    // Playlists
    fun getPlaylistSongsFlow(playlistId: Long): Flow<List<Song>> = playlistCoordinator.getPlaylistSongsFlow(playlistId)

    fun getPlaylistDetailsFlow(playlistId: Long): Flow<Pair<Playlist, List<Song>>?> = playlistCoordinator.getPlaylistDetailsFlow(playlistId)

    fun getPlaylistPendingTracksFlow(playlistId: Long): Flow<List<PlaylistPendingTrack>> =
        playlistCoordinator.getPlaylistPendingTracksFlow(playlistId)

    fun createPlaylist(
        name: String,
        description: String? = null,
        coverUri: String? = null,
        initialSongIds: List<Long> = emptyList(),
        onCreated: ((Long) -> Unit)? = null,
    ) = playlistCoordinator.createPlaylist(name, description, coverUri, initialSongIds, onCreated)

    fun updatePlaylist(
        id: Long,
        name: String,
        description: String? = null,
        coverUri: String? = null,
    ) = playlistCoordinator.updatePlaylist(id, name, description, coverUri)

    fun deletePlaylist(id: Long) = playlistCoordinator.deletePlaylist(id)

    fun addSongToPlaylist(
        playlistId: Long,
        song: Song,
    ) = playlistCoordinator.addSongToPlaylist(playlistId, song)

    fun addTrackToPlaylist(
        playlistId: Long,
        track: TrackMeta,
    ) = playlistCoordinator.addTrackToPlaylist(playlistId, track)

    fun createPlaylistWithPendingTrack(
        name: String,
        description: String? = null,
        coverUri: String? = null,
        track: TrackMeta,
        onCreated: ((Long) -> Unit)? = null,
    ) = playlistCoordinator.createPlaylistWithPendingTrack(name, description, coverUri, track, onCreated)

    fun removeSongFromPlaylist(
        playlistId: Long,
        songId: Long,
    ) = playlistCoordinator.removeSongFromPlaylist(playlistId, songId)

    val pendingReorderPlaylistIds: StateFlow<Set<Long>> = playlistCoordinator.pendingReorderPlaylistIds

    fun reorderPlaylistSongs(
        playlistId: Long,
        songIds: List<Long>,
    ) = playlistCoordinator.reorderPlaylistSongs(playlistId, songIds)

    fun enrichPlaylistPendingArtworks(playlistId: Long) = playlistCoordinator.enrichPlaylistPendingArtworks(playlistId)

    private fun executePlaylistAction(
        playlistId: Long,
        action: GroupPlaybackAction,
    ) {
        commitActiveSearchToHistory()
        playlistCoordinator.runWithPlaylistPlayables(playlistId) { playables ->
            playbackExecutionCoordinator.executeGroupPlaybackForPlayables(playables, action)
        }
    }

    fun playPlaylist(
        playlistId: Long,
        startShuffled: Boolean = false,
    ) = executePlaylistAction(playlistId, if (startShuffled) GroupPlaybackAction.PLAY_SHUFFLED else GroupPlaybackAction.PLAY)

    fun playPlaylistNext(playlistId: Long) = executePlaylistAction(playlistId, GroupPlaybackAction.PLAY_NEXT)

    fun enqueuePlaylist(playlistId: Long) = executePlaylistAction(playlistId, GroupPlaybackAction.ENQUEUE)

    // Theme Actions
    fun selectThemePreset(presetId: String) {
        viewModelScope.launch {
            themeRepository.selectPreset(presetId)
        }
    }

    fun enableDynamicTheme() {
        viewModelScope.launch {
            themeRepository.enableDynamicTheme()
        }
    }

    fun saveCustomTheme(colors: ColorSchemeData) {
        viewModelScope.launch {
            themeRepository.saveCustomColors(colors)
        }
    }

    // ListenBrainz Actions
    fun setListenBrainzEnabled(enabled: Boolean) = listenBrainzIntegrationCoordinator.setListenBrainzEnabled(enabled)

    fun setListenBrainzDiscoverEnabled(enabled: Boolean) = listenBrainzIntegrationCoordinator.setListenBrainzDiscoverEnabled(enabled)

    fun setListenBrainzSaveWhileListening(enabled: Boolean) = listenBrainzIntegrationCoordinator.setListenBrainzSaveWhileListening(enabled)

    fun setListenBrainzSaveWhileListeningPercent(percent: Int) =
        listenBrainzIntegrationCoordinator.setListenBrainzSaveWhileListeningPercent(percent)

    fun saveListenBrainzToken(token: String) = listenBrainzIntegrationCoordinator.saveListenBrainzToken(token)

    fun validateListenBrainzToken(token: String = listenBrainzSettings.value.userToken) =
        listenBrainzIntegrationCoordinator.validateListenBrainzToken(token)

    fun clearListenBrainz() = listenBrainzIntegrationCoordinator.clearListenBrainz()

    fun refreshListenBrainzDiscoverPlaylists() = discoverFeedCoordinator.refreshListenBrainzDiscoverPlaylists()

    fun refreshCfRecommendations() = discoverFeedCoordinator.refreshCfRecommendations()

    fun openCfRecommendations() = discoverFeedCoordinator.openCfRecommendations()

    private suspend fun loadCfRecommendationsForRestore(): Boolean = discoverFeedCoordinator.loadCfRecommendationsForRestore()

    /** Play discover-matched tracks (CF / LB) with session origin. */
    fun playMatchedTracks(
        items: List<PlayableItem>,
        origin: DiscoverPlaybackOrigin,
        startIndex: Int = 0,
    ) = playbackExecutionCoordinator.playMatchedTracks(items, origin, startIndex)

    fun shuffleMatchedTracks(
        items: List<PlayableItem>,
        origin: DiscoverPlaybackOrigin,
    ) = playbackExecutionCoordinator.shuffleMatchedTracks(items, origin)

    fun openListenBrainzPlaylist(mbid: String) = listenBrainzIntegrationCoordinator.openListenBrainzPlaylist(mbid)

    fun closeListenBrainzPlaylist(): Unit = listenBrainzIntegrationCoordinator.closeListenBrainzPlaylist()

    /** Saves matched locals + unmatched as pending metadata (cloning or reusing existing copy). */
    fun saveListenBrainzPlaylistAsLocal(onCreated: ((Long) -> Unit)? = null) =
        listenBrainzIntegrationCoordinator.saveListenBrainzPlaylistAsLocal(onCreated)

    /**
     * Checks if LB playlist is already cloned locally (or clones first), then enqueues
     * missing downloads via catalog coordinator.
     */
    fun importListenBrainzPlaylistWithDownloads(onCreated: ((Long) -> Unit)? = null) =
        listenBrainzIntegrationCoordinator.importListenBrainzPlaylistWithDownloads(onCreated)

    fun saveCfRecommendationsAsLocal(onCreated: ((Long) -> Unit)? = null) =
        listenBrainzIntegrationCoordinator.saveCfRecommendationsAsLocal(onCreated)

    fun downloadCfRecommendations(onCreated: ((Long) -> Unit)? = null) =
        listenBrainzIntegrationCoordinator.downloadCfRecommendations(onCreated)

    fun saveCatalogPlaylistAsLocal(onSaved: ((Long) -> Unit)? = null) =
        catalogDownloadCoordinator.saveCatalogPlaylistAsLocal(catalogCollection.value, onSaved)

    fun downloadMissingAlbumTracks(
        localRemoteSongs: List<Song>,
        candidates: List<CatalogTrackCandidate>,
    ) = catalogDownloadCoordinator.downloadMissingAlbumTracks(localRemoteSongs, candidates)

    /** Downloads pending metadata tracks for an already-saved local playlist. */
    fun downloadPlaylistPendingTracks(playlistId: Long) = listenBrainzIntegrationCoordinator.downloadPlaylistPendingTracks(playlistId)

    private enum class LibraryToastKind { SAVED, ADDED, ALREADY }

    fun toast(message: String) {
        Toast.makeText(getApplication(), message, Toast.LENGTH_SHORT).show()
    }

    private fun toastSongInLibrary(
        title: String,
        kind: LibraryToastKind,
    ) {
        val message =
            when (kind) {
                LibraryToastKind.SAVED -> DownloadMessages.songSaved(title)
                LibraryToastKind.ADDED -> DownloadMessages.songAdded(title)
                LibraryToastKind.ALREADY -> DownloadMessages.songAlready(title)
            }
        toast(message)
    }

    private fun toastDownloadsQueued(
        count: Int? = null,
        alreadyQueued: Boolean = false,
    ) {
        val message =
            when {
                alreadyQueued -> DownloadMessages.alreadyQueued
                count != null -> DownloadMessages.downloadsQueued(count)
                else -> DownloadMessages.downloadQueued
            }
        toast(message)
    }

    private fun toastPlaylistSaved(
        matchedCount: Int,
        pending: Int = 0,
    ) {
        toast(DownloadMessages.playlistSaved(matchedCount, pending))
    }

    private fun toastRadioNeedsSeed() {
        toast(DownloadMessages.radioNeedsSeed)
    }

    private suspend fun enqueuePendingDownloads(
        playlistId: Long,
        tracks: List<OnlineCatalogTrack>,
        toastQueued: Boolean,
    ) = catalogDownloadCoordinator.enqueuePendingDownloads(playlistId, tracks, toastQueued)

    private fun clearDiscoverState() {
        discoverFeedCoordinator.clearDiscoverState()
    }

    private fun clearCfState() {
        discoverFeedCoordinator.clearCfState()
    }

    // Online Catalog & Link Downloader Actions
    fun setCatalogCategory(category: CatalogCategory) {
        catalogSearchCoordinator.setCategory(category)
    }

    fun setCatalogSearchDraft(query: String) {
        catalogSearchCoordinator.setDraft(query)
    }

    fun setCatalogSearchFilterArtist(artist: String) {
        catalogSearchCoordinator.setFilterArtist(artist)
    }

    fun setCatalogSearchFilterAlbum(album: String) {
        catalogSearchCoordinator.setFilterAlbum(album)
    }

    fun setCatalogSearchFilterYear(year: String) {
        catalogSearchCoordinator.setFilterYear(year)
    }

    /** Level 2: Update all catalog search filters at once using [IdentifySearchFilters]. */
    fun setCatalogSearchFilters(filters: IdentifySearchFilters) {
        catalogSearchCoordinator.setFilters(filters)
    }

    fun toggleCatalogSearchFilters(show: Boolean? = null) {
        catalogSearchCoordinator.toggleFilters(show)
    }

    fun clearCatalogSearchFilters() {
        catalogSearchCoordinator.clearFilters()
    }

    fun setDiscoverSource(source: DiscoverSourcePreference) {
        viewModelScope.launch {
            libraryPreferences.setDiscoverSourcePreference(source)
            refreshDiscoverFeed()
        }
    }

    fun setFastScrollEnabled(enabled: Boolean) {
        viewModelScope.launch { libraryPreferences.setFastScrollEnabled(enabled) }
    }

    fun setFastScrollSide(side: FastScrollSide) {
        viewModelScope.launch { libraryPreferences.setFastScrollSide(side) }
    }

    fun setSubmenuSwipeBackEnabled(enabled: Boolean) {
        viewModelScope.launch { libraryPreferences.setSubmenuSwipeBackEnabled(enabled) }
    }

    fun setSubmenuSwipeLeftAction(action: SubmenuSwipeAction) {
        viewModelScope.launch { libraryPreferences.setSubmenuSwipeLeftAction(action) }
    }

    fun executeSubmenuActionForPlayables(
        action: SubmenuSwipeAction,
        items: List<PlayableItem>,
        onAddToPlaylist: ((List<PlayableItem>) -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        submenuActionCoordinator.executeForPlayables(action, items, onAddToPlaylist)
    }

    fun executeSubmenuActionForSongs(
        action: SubmenuSwipeAction,
        songs: List<Song>,
        onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        submenuActionCoordinator.executeForSongs(action, songs, onAddToPlaylist)
    }

    fun executeSubmenuActionForCandidates(
        action: SubmenuSwipeAction,
        candidates: List<CatalogTrackCandidate>,
        onAddToPlaylist: ((List<CatalogTrackCandidate>) -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        submenuActionCoordinator.executeForCandidates(action, candidates, onAddToPlaylist)
    }

    fun executeSubmenuActionForTrack(
        action: SubmenuSwipeAction,
        track: TrackMeta,
        onAddToPlaylist: ((Song) -> Unit)? = null,
        onAddPendingToPlaylist: ((TrackMeta) -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        submenuActionCoordinator.executeForTrack(action, track, onAddToPlaylist, onAddPendingToPlaylist)
    }

    /** Level 2: Execute submenu action for a [CatalogAlbum]. */
    fun executeSubmenuActionForAlbum(
        action: SubmenuSwipeAction,
        album: CatalogAlbum,
        onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        submenuActionCoordinator.executeForAlbum(action, album, onAddToPlaylist)
    }

    /** Level 2: Execute submenu action for a local [Album]. */
    fun executeSubmenuActionForAlbum(
        action: SubmenuSwipeAction,
        album: Album,
        onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        submenuActionCoordinator.executeForAlbum(action, album, onAddToPlaylist)
    }

    /** Level 1: Execute submenu action for an album with raw string parameters. */
    fun executeSubmenuActionForAlbum(
        action: SubmenuSwipeAction,
        albumTitle: String,
        artistName: String = "",
        albumId: String = "",
        coverUrl: String? = null,
        onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        submenuActionCoordinator.executeForAlbum(action, albumTitle, artistName, albumId, coverUrl, onAddToPlaylist)
    }

    fun executeSubmenuActionForArtist(
        action: SubmenuSwipeAction,
        artistName: String,
        onAddToPlaylist: ((List<Song>) -> Unit)? = null,
    ) {
        commitActiveSearchToHistory()
        submenuActionCoordinator.executeForArtist(action, artistName, onAddToPlaylist)
    }

    fun setLibraryBlobsSettings(settings: LibraryBlobsSettings) {
        viewModelScope.launch {
            libraryPreferences.setLibraryBlobsSettings(settings)
            val currentFilter = navigation.value.libraryBrowseFilter
            if (currentFilter !in settings.enabledFilters) {
                setLibraryBrowseFilter(settings.primaryFilter)
            }
        }
    }

    fun setEnqueueLibraryOnSearch(enabled: Boolean) {
        viewModelScope.launch {
            libraryPreferences.setEnqueueLibraryOnSearch(enabled)
        }
    }

    fun refreshDiscoverFeed(forceRefresh: Boolean = false) {
        discoverFeedCoordinator.refreshDiscoverFeed(forceRefresh)
    }

    fun refreshTopRelatedFeed(forceRefresh: Boolean = false) {
        discoverFeedCoordinator.refreshTopRelatedFeed(forceRefresh)
    }

    fun addRecentSearch(query: String) {
        viewModelScope.launch {
            searchHistoryPreferences.addSearchQuery(query)
        }
    }

    fun commitActiveSearchToHistory(explicitQuery: String? = null) {
        val queryToSave = explicitQuery?.trim()?.takeIf { it.isNotBlank() }
        if (queryToSave != null) {
            addRecentSearch(queryToSave)
        } else {
            catalogSearchCoordinator.recordDraftToRecent()
            val libQuery = _searchQuery.value.trim()
            if (libQuery.isNotBlank()) {
                addRecentSearch(libQuery)
            }
        }
    }

    fun removeRecentSearch(query: String) {
        viewModelScope.launch {
            searchHistoryPreferences.removeSearchQuery(query)
        }
    }

    fun clearRecentSearches() {
        viewModelScope.launch {
            searchHistoryPreferences.clearSearchHistory()
        }
    }

    /**
     * Level 1: Save album tracks to library using primitive values and optional candidates.
     */
    fun saveAlbumToLibrary(
        albumTitle: String,
        artistName: String,
        coverUrl: String? = null,
        year: Int = 0,
        genre: String = Song.UNKNOWN_GENRE,
        candidates: List<CatalogTrackCandidate> = emptyList(),
        albumId: String = "",
    ) {
        commitActiveSearchToHistory()
        libraryEditCoordinator.saveAlbumToLibrary(
            albumTitle = albumTitle,
            artistName = artistName,
            coverUrl = coverUrl,
            year = year,
            genre = genre,
            candidates = candidates,
            albumId = albumId,
        )
    }

    /**
     * Level 2: Save album tracks to library from a [CatalogAlbum].
     */
    fun saveAlbumToLibrary(
        album: CatalogAlbum,
        candidates: List<CatalogTrackCandidate> = emptyList(),
    ) {
        commitActiveSearchToHistory()
        libraryEditCoordinator.saveAlbumToLibrary(album, candidates)
    }

    fun removeSavedAlbum(
        albumName: String,
        artistName: String,
    ) {
        libraryEditCoordinator.removeSavedAlbum(albumName, artistName)
    }

    /** Level 2: Remove saved album using a [CatalogAlbum]. */
    fun removeSavedAlbum(album: CatalogAlbum) = libraryEditCoordinator.removeSavedAlbum(album)

    /** Level 2: Remove saved album using an [Album]. */
    fun removeSavedAlbum(album: Album) = libraryEditCoordinator.removeSavedAlbum(album)

    /** Level 2: Debounced search for live typing in search bars without spamming HTTP or canceling early. */
    fun searchCatalogDebounced(
        query: String = catalogSearch.value.searchQueryDraft,
        filters: IdentifySearchFilters = catalogSearch.value.searchFilters,
        debounceMs: Long = 350L,
    ) {
        catalogSearchCoordinator.searchDebounced(query, filters, debounceMs)
    }

    /** Level 2: Submits an explicit catalog search (e.g. on keyboard Enter or suggestion tap), saving to recent searches. */
    fun submitCatalogSearch(
        query: String = catalogSearch.value.searchQueryDraft,
        filters: IdentifySearchFilters = catalogSearch.value.searchFilters,
    ) {
        catalogSearchCoordinator.submitSearch(query, filters)
    }

    fun searchCatalog(
        query: String = catalogSearch.value.searchQueryDraft,
        filters: IdentifySearchFilters = catalogSearch.value.searchFilters,
        saveToRecent: Boolean = false,
    ) {
        catalogSearchCoordinator.search(query, filters, saveToRecent)
    }

    fun cancelCatalogSearch(clearResults: Boolean = true) {
        catalogSearchCoordinator.cancelSearch(clearResults)
    }

    fun searchOnlineCatalog(query: String) {
        searchCatalog(query)
    }

    /** Level 1: Low-level primitive album inspection with explicit title, artist and cover. */
    fun selectAlbumForInspection(
        title: String,
        artist: String,
        coverUrl: String? = null,
        albumId: String = "",
    ) = openAlbum(title, artist, coverUrl, albumId)

    /** Level 2: Inspect a [CatalogAlbum]. */
    fun selectAlbumForInspection(album: CatalogAlbum) = openAlbum(album)

    /** Level 2: Inspect a [RelatedAlbumItem] without converting to a dummy [CatalogAlbum]. */
    fun selectAlbumForInspection(album: RelatedAlbumItem) = openAlbum(album)

    /**
     * Level 2: Finds a matching local [Album] in the library by title and optional artist.
     */
    fun findMatchingLocalAlbum(
        title: String,
        artist: String = "",
    ): Album? =
        findMatchingAlbum(
            libraryProjection.unfilteredAlbums.value,
            libraryProjection.unfilteredSongs.value,
            title,
            artist,
        )

    /**
     * Level 2: Finds a matching local [Artist] in the library by name or normalized identity key.
     */
    fun findMatchingLocalArtist(name: String): Artist? {
        val target = name.trim()
        if (target.isEmpty()) return null
        val list = libraryProjection.unfilteredArtists.value
        list.firstOrNull { it.name.equals(target, ignoreCase = true) }?.let { return it }
        val targetKey = MetadataSplitter.artistIdentityKey(target)
        if (targetKey.isEmpty()) return null
        return list.firstOrNull { MetadataSplitter.artistIdentityKey(it.name) == targetKey }
    }

    /**
     * Level 1: Inspects an album with local library priority.
     * If the album exists in the local library, opens the local album detail view and starts
     * catalog track fetching so missing songs from the catalog can be displayed and downloaded.
     * If the album is not in the library, opens the online streaming collection view.
     */
    fun openAlbum(
        title: String,
        artist: String = "",
        coverUrl: String? = null,
        albumId: String = "",
        fromNestedParent: Boolean = false,
        sourceTrack: TrackMeta? = null,
    ) {
        commitActiveSearchToHistory()
        val localAlbum = findMatchingLocalAlbum(title, artist)
        val effectiveArtist = if (localAlbum != null) artist.ifBlank { localAlbum.artist } else artist
        val effectiveCover = if (localAlbum != null) coverUrl ?: localAlbum.artworkUri else coverUrl
        catalogInspectionCoordinator.selectAlbumForInspection(
            title = title,
            artist = effectiveArtist,
            coverUrl = effectiveCover,
            albumId = albumId,
            sourceTrack = sourceTrack,
        )
        if (localAlbum != null) {
            openLibraryAlbum(localAlbum.name, fromNestedParent = fromNestedParent)
        } else {
            uiNavigationCoordinator.setActiveDetailLayer(ActiveDetailLayer.DISCOVER)
        }
    }

    /** Level 2: Inspect a [CatalogAlbum] with local library priority. */
    fun openAlbum(
        album: CatalogAlbum,
        fromNestedParent: Boolean = false,
    ) = openAlbum(
        title = album.title,
        artist = album.artist,
        coverUrl = album.coverUrl,
        albumId = album.id,
        fromNestedParent = fromNestedParent,
    )

    /** Level 2: Inspect a [RelatedAlbumItem] with local library priority. */
    fun openAlbum(
        album: RelatedAlbumItem,
        fromNestedParent: Boolean = false,
    ) = openAlbum(
        title = album.title,
        artist = album.artist,
        coverUrl = album.artworkUri,
        albumId = "",
        fromNestedParent = fromNestedParent,
    )

    fun selectPlaylistForInspection(playlist: CatalogPlaylist) {
        commitActiveSearchToHistory()
        uiNavigationCoordinator.setActiveDetailLayer(ActiveDetailLayer.DISCOVER)
        catalogInspectionCoordinator.selectPlaylistForInspection(playlist)
    }

    fun selectGenreForInspection(genre: CatalogGenre) {
        commitActiveSearchToHistory()
        uiNavigationCoordinator.setActiveDetailLayer(ActiveDetailLayer.DISCOVER)
        catalogInspectionCoordinator.selectGenreForInspection(genre)
    }

    fun selectArtistForInspection(artistName: String) {
        commitActiveSearchToHistory()
        uiNavigationCoordinator.setActiveDetailLayer(ActiveDetailLayer.DISCOVER)
        catalogInspectionCoordinator.selectArtistForInspection(artistName)
    }

    fun toggleTrackSelection(index: Int) = catalogInspectionCoordinator.toggleTrackSelection(index)

    fun setAllTrackCandidatesSelection(selected: Boolean) = catalogInspectionCoordinator.setAllTrackCandidatesSelection(selected)

    fun toggleAllTrackCandidatesSelection() = catalogInspectionCoordinator.toggleAllTrackCandidatesSelection()

    fun clearSelectedCollection() = catalogInspectionCoordinator.clearSelectedCollection()

    fun clearAllSelectedCollections() = catalogInspectionCoordinator.clearAllSelectedCollections()

    fun searchMore() {
        catalogSearchCoordinator.searchMore()
    }

    fun resolveDownloadConflictOverwrite(applyToRemainingBatch: Boolean = false) {
        catalogDownloadCoordinator.resolveDownloadConflictOverwrite(applyToRemainingBatch)
    }

    fun resolveDownloadConflictSaveAs(
        newTitle: String,
        applyToRemainingBatch: Boolean = false,
    ) {
        catalogDownloadCoordinator.resolveDownloadConflictSaveAs(newTitle, applyToRemainingBatch)
    }

    fun cancelDownloadConflict() {
        catalogDownloadCoordinator.cancelDownloadConflict()
    }

    fun clearBatchConflictPolicy() {
        catalogDownloadCoordinator.clearBatchConflictPolicy()
    }

    private suspend fun rematchDiscoverAfterLibraryChange(extraSong: Song? = null) =
        listenBrainzIntegrationCoordinator.rematchDiscoverAfterLibraryChange(extraSong)

    fun downloadRemoteItem(remote: PlayableItem.Remote) {
        catalogDownloadCoordinator.downloadRemoteItem(remote)
    }

    fun downloadSong(song: Song) {
        val playable = song.toPlayableItem()
        if (playable is PlayableItem.Remote) {
            catalogDownloadCoordinator.downloadRemoteItem(playable)
        }
    }

    fun retryActiveDownload(id: String) {
        catalogDownloadCoordinator.retryActiveDownload(id)
    }

    fun resumeAllDownloads() {
        catalogDownloadCoordinator.resumeAllDownloads()
    }

    fun cycleActiveDownload(id: String) {
        catalogDownloadCoordinator.cycleActiveDownload(
            id = id,
            activeDownloads = activeDownloads.value,
            catalogPreviewKey = catalogPreviewKey.value,
        )
    }

    fun previewActiveDownload(id: String) {
        catalogDownloadCoordinator.previewActiveDownload(id, activeDownloads.value)
    }

    fun playActiveDownload(id: String) {
        catalogDownloadCoordinator.playActiveDownload(id, activeDownloads.value)
    }

    fun dismissActiveDownload(id: String) {
        catalogDownloadCoordinator.dismissActiveDownload(id)
    }

    fun dismissAllActiveDownloads() {
        catalogDownloadCoordinator.dismissAllActiveDownloads()
    }

    fun downloadSingleCandidate(index: Int) {
        catalogDownloadCoordinator.downloadSingleCandidate(index, catalogCollection.value)
    }

    fun downloadSelectedCandidatesBatch() {
        commitActiveSearchToHistory()
        catalogDownloadCoordinator.downloadSelectedCandidatesBatch(catalogCollection.value)
    }

    fun downloadFromUrl(url: String) {
        catalogDownloadCoordinator.downloadFromUrl(url)
    }

    /**
     * Level 1: Low-level primitive download for an online track with custom candidates and targets.
     */
    fun downloadOnlineTrack(
        track: OnlineCatalogTrack,
        source: ActiveDownloadSource = ActiveDownloadSource.CATALOG,
        targetPlaylistId: Long? = null,
        existingCandidates: List<OnlineCatalogTrack>? = null,
        currentCandidateIndex: Int = 0,
        lookupIdentity: TrackIdentity? = null,
        explicitId: String? = null,
    ) {
        commitActiveSearchToHistory()
        catalogDownloadCoordinator.downloadOnlineTrack(
            track = track,
            source = source,
            targetPlaylistId = targetPlaylistId,
            existingCandidates = existingCandidates,
            currentCandidateIndex = currentCandidateIndex,
            lookupIdentity = lookupIdentity,
            explicitId = explicitId,
        )
    }

    override fun onCleared() {
        equalizerDebounceJob?.cancel()
        pendingEqualizerSettings?.let { pending ->
            pendingEqualizerSettings = null
            getApplication<BestiaPopApplication>().launchProcessWork {
                playbackPreferences.setEqualizerSettings(pending)
            }
        }
        playbackRuntime.detachUi()
        super.onCleared()
    }

    private suspend fun awaitFirstCatalogLoaded() {
        libraryProjection.catalogLoaded.first { it }
    }

    private suspend fun awaitFirstLibraryIdle() {
        libraryProjection.songList.first { !it.isEmpty }
        delay(FIRST_LIBRARY_IDLE_MS)
    }

    companion object {
        const val RADIO_LOADING_LABEL = "Armando radio…"
        private const val FIRST_LIBRARY_IDLE_MS = 1_500L
        const val VOLUME_BOOST_STEP = 0.10f
        const val VOLUME_BOOST_HUD_DURATION_MS = 2_000L
    }
}
