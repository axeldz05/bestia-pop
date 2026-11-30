package com.bestiapop.android.ui.state

import com.bestiapop.android.data.listenbrainz.LbApiResult
import com.bestiapop.android.data.listenbrainz.MatchedLbPlaylist
import com.bestiapop.android.data.listenbrainz.rematchLocals
import com.bestiapop.android.data.listenbrainz.unmatchedCatalogTracks
import com.bestiapop.android.data.listenbrainz.withArtwork
import com.bestiapop.android.data.model.DownloadMessages
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.data.model.toIdentity
import com.bestiapop.android.data.network.ListenBrainzClient
import com.bestiapop.android.data.network.MetadataFetcher
import com.bestiapop.android.data.preferences.ListenBrainzPreferencesRepository
import com.bestiapop.android.domain.repository.IMusicRepository
import com.bestiapop.android.domain.usecase.ClonePlaylistUseCase
import com.bestiapop.android.domain.usecase.ClonedPlaylistOutcome
import com.bestiapop.android.domain.usecase.ImportListenBrainzPlaylistUseCase
import com.bestiapop.android.domain.usecase.MatchListenBrainzTracksUseCase
import com.bestiapop.android.service.PlaybackRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Coordinates ListenBrainz account actions, token validation, settings mutations,
 * remote playlist fetching, local library import, and library change rematching.
 */
class ListenBrainzIntegrationCoordinator(
    private val scope: CoroutineScope,
    private val repository: IMusicRepository,
    private val listenBrainzPreferences: ListenBrainzPreferencesRepository,
    private val playbackRuntime: PlaybackRuntime,
    private val discoverFeedCoordinator: DiscoverFeedCoordinator,
    private val enqueuePendingDownloads: suspend (Long, List<OnlineCatalogTrack>, Boolean) -> Unit,
    private val getCurrentPlaylistDetail: () -> PlaylistDetailNav,
    private val toast: (String) -> Unit,
    private val toastPlaylistSaved: (Int, Int) -> Unit,
) {
    private val _tokenValidation = MutableStateFlow(LoadableUiState<String?>(null))
    val tokenValidation: StateFlow<LoadableUiState<String?>> = _tokenValidation.asStateFlow()

    private val matchListenBrainzTracksUseCase = MatchListenBrainzTracksUseCase()
    private val clonePlaylistUseCase = ClonePlaylistUseCase(repository)
    private val importListenBrainzPlaylistUseCase = ImportListenBrainzPlaylistUseCase(repository)

    private val _lbPlaylistDetail = MutableStateFlow(LoadableUiState<MatchedLbPlaylist?>(null))
    val lbPlaylistDetail: StateFlow<LoadableUiState<MatchedLbPlaylist?>> = _lbPlaylistDetail.asStateFlow()

    /** Held so opening another Discover playlist cancels the previous fetch. */
    private var lbDetailJob: Job? = null

    fun setListenBrainzEnabled(enabled: Boolean) {
        scope.launch {
            listenBrainzPreferences.setEnabled(enabled)
            if (enabled) playbackRuntime.requestListenSync()
            if (!enabled) discoverFeedCoordinator.clearDiscoverState()
        }
    }

    fun setListenBrainzDiscoverEnabled(enabled: Boolean) {
        scope.launch {
            listenBrainzPreferences.setDiscoverEnabled(enabled)
            if (enabled) {
                discoverFeedCoordinator.refreshListenBrainzDiscoverPlaylists()
            } else {
                discoverFeedCoordinator.clearDiscoverState()
            }
        }
    }

    fun setListenBrainzSaveWhileListening(enabled: Boolean) {
        scope.launch {
            listenBrainzPreferences.setSaveWhileListening(enabled)
        }
    }

    fun setListenBrainzSaveWhileListeningPercent(percent: Int) {
        scope.launch {
            listenBrainzPreferences.setSaveWhileListeningPercent(percent)
        }
    }

    fun saveListenBrainzToken(token: String) {
        scope.launch {
            listenBrainzPreferences.setToken(token)
            _tokenValidation.value = _tokenValidation.value.idle(data = null)
        }
    }

    fun validateListenBrainzToken(token: String) {
        scope.launch {
            val trimmed = token.trim()
            if (trimmed.isBlank()) {
                _tokenValidation.value = _tokenValidation.value.failure("Token vacío", data = null)
                return@launch
            }
            _tokenValidation.value = _tokenValidation.value.loading(data = null)
            listenBrainzPreferences.setToken(trimmed)
            val result = ListenBrainzClient.validateToken(trimmed)
            if (result.valid && !result.username.isNullOrBlank()) {
                listenBrainzPreferences.setUsername(result.username)
                listenBrainzPreferences.setEnabled(true)
                _tokenValidation.value = _tokenValidation.value.success(result.username)
                playbackRuntime.requestListenSync()
                val settings = listenBrainzPreferences.settingsFlow.first()
                if (settings.discoverEnabled) {
                    discoverFeedCoordinator.refreshListenBrainzDiscoverPlaylists()
                }
            } else {
                listenBrainzPreferences.setUsername(null)
                _tokenValidation.value =
                    _tokenValidation.value.failure(
                        message = result.message ?: "Token inválido",
                        data = null,
                    )
            }
        }
    }

    fun clearListenBrainz() {
        scope.launch {
            listenBrainzPreferences.clear()
            _tokenValidation.value = _tokenValidation.value.idle(data = null)
            discoverFeedCoordinator.clearDiscoverState()
        }
    }

    fun openListenBrainzPlaylist(mbid: String) {
        // Tracked so opening A then B cannot leave A's late response rendered under B's route.
        lbDetailJob?.cancel()
        lbDetailJob =
            scope.launch {
                loadListenBrainzPlaylist(mbid, forRestore = false)
            }
    }

    private fun isListenBrainzDetailCurrent(mbid: String): Boolean = getCurrentPlaylistDetail().lbMbidOrNull() == mbid

    suspend fun loadListenBrainzPlaylist(
        mbid: String,
        forRestore: Boolean,
    ): Boolean {
        val settings = listenBrainzPreferences.settingsFlow.first()
        if (!settings.showDiscoverPlaylists || mbid.isBlank()) {
            if (!forRestore) {
                _lbPlaylistDetail.update {
                    it.failure("ListenBrainz no disponible", data = null)
                }
            }
            return false
        }
        _lbPlaylistDetail.update { it.loading(data = null) }
        return when (
            val result =
                ListenBrainzClient.fetchPlaylist(
                    playlistMbid = mbid,
                    token = settings.userToken,
                )
        ) {
            is LbApiResult.Success -> {
                val library = repository.allSongsFlow.first()
                val matched = matchListenBrainzTracksUseCase.execute(result.data, library)
                // Only publish if this mbid is still the one on screen.
                if (!forRestore && !isListenBrainzDetailCurrent(mbid)) return false
                _lbPlaylistDetail.update { it.success(matched) }
                enrichLbPlaylistDetailArtwork(mbid, matched)
                true
            }

            is LbApiResult.Failure -> {
                if (forRestore) {
                    _lbPlaylistDetail.update { it.idle(data = null) }
                } else {
                    _lbPlaylistDetail.update { it.failure(result.message, data = null) }
                }
                false
            }
        }
    }

    private fun enrichLbPlaylistDetailArtwork(
        mbid: String,
        matched: MatchedLbPlaylist,
    ) {
        val tracksMissingArt = matched.matches.filter { it.localSong == null && it.identity.artworkUri.isNullOrBlank() }
        val coverMissing =
            matched.detail.summary.coverUrl
                .isNullOrBlank()
        if (tracksMissingArt.isEmpty() && !coverMissing) return

        scope.launch(Dispatchers.IO) {
            val semaphore = Semaphore(4)
            for (batch in tracksMissingArt.chunked(6)) {
                val updates =
                    coroutineScope {
                        batch
                            .map { track ->
                                async {
                                    semaphore.withPermit {
                                        val art = MetadataFetcher.fetchTrackArtwork(track.identity)
                                        if (!art.isNullOrBlank()) track.identity to art else null
                                    }
                                }
                            }.awaitAll()
                            .filterNotNull()
                    }
                if (updates.isNotEmpty()) {
                    _lbPlaylistDetail.update { state ->
                        val cur = state.data ?: return@update state
                        if (cur.detail.summary.mbid != mbid) return@update state
                        var updatedMatches = cur.matches
                        var updatedCover = cur.detail.summary.coverUrl
                        for ((identity, art) in updates) {
                            updatedMatches = updatedMatches.withArtwork(identity.artist, identity.title, art)
                            if (updatedCover.isNullOrBlank()) updatedCover = art
                        }
                        state.copy(
                            data =
                                cur.copy(
                                    detail = cur.detail.copy(summary = cur.detail.summary.copy(coverUrl = updatedCover)),
                                    matches = updatedMatches,
                                ),
                        )
                    }
                }
            }
        }
    }

    fun closeListenBrainzPlaylist() {
        _lbPlaylistDetail.update { it.idle(data = null) }
    }

    /** Saves matched locals + unmatched as pending metadata (cloning or reusing existing local copy). */
    fun saveListenBrainzPlaylistAsLocal(onCreated: ((Long) -> Unit)? = null) {
        val matched = _lbPlaylistDetail.value.data ?: return
        if (matched.matchedCount == 0 && matched.streamCount == 0) return
        launchSaveClonedPlaylist(onCreated) {
            importListenBrainzPlaylistUseCase.cloneOrReuseFromMatched(matched)
        }
    }

    /**
     * Checks whether this LB playlist is already cloned locally (or clones it first),
     * then enqueues any missing/pending downloads into that local playlist.
     */
    fun importListenBrainzPlaylistWithDownloads(onCreated: ((Long) -> Unit)? = null) {
        val matched = _lbPlaylistDetail.value.data ?: return
        val unmatched = importListenBrainzPlaylistUseCase.unmatchedCatalogTracks(matched)
        if (unmatched.isEmpty() && matched.matchedCount == 0) return
        launchCloneAndDownloadPlaylist(unmatched = unmatched, onCreated = onCreated) {
            importListenBrainzPlaylistUseCase.cloneOrReuseFromMatched(
                matched = matched,
                allowEmpty = unmatched.isNotEmpty(),
            )
        }
    }

    /** Clones (or reuses existing) CF recommendations as a local playlist. */
    fun saveCfRecommendationsAsLocal(onCreated: ((Long) -> Unit)? = null) {
        val matched = discoverFeedCoordinator.cfRecommendations.value.data ?: return
        if (matched.matchedCount == 0 && matched.streamCount == 0) return
        val cover = matched.matches.firstArtworkUri()
        launchSaveClonedPlaylist(onCreated) {
            clonePlaylistUseCase.cloneOrReusePlayables(
                name = CF_RECOMMENDATIONS_PLAYLIST_TITLE,
                items = matched.toPlayableItems(),
                description = "Recomendaciones ListenBrainz CF",
                coverUri = cover,
                mergeMissingItems = true,
            )
        }
    }

    /** Clones or reuses CF recommendations playlist and downloads pending tracks in a tracked batch. */
    fun downloadCfRecommendations(onCreated: ((Long) -> Unit)? = null) {
        val matched = discoverFeedCoordinator.cfRecommendations.value.data ?: return
        val unmatched = matched.matches.unmatchedCatalogTracks()
        if (unmatched.isEmpty() && matched.matchedCount == 0) return
        val cover = matched.matches.firstArtworkUri()
        launchCloneAndDownloadPlaylist(unmatched = unmatched, onCreated = onCreated) {
            clonePlaylistUseCase.cloneOrReusePlayables(
                name = CF_RECOMMENDATIONS_PLAYLIST_TITLE,
                items = matched.toPlayableItems(),
                description = "Recomendaciones ListenBrainz CF",
                coverUri = cover,
                allowEmpty = unmatched.isNotEmpty(),
                mergeMissingItems = true,
            )
        }
    }

    private fun launchSaveClonedPlaylist(
        onCreated: ((Long) -> Unit)?,
        clone: suspend () -> ClonedPlaylistOutcome?,
    ) {
        scope.launch {
            val outcome = clone() ?: return@launch
            if (outcome.alreadyExisted) {
                toast("Playlist ya guardada en biblioteca")
            } else {
                toastPlaylistSaved(outcome.matchedLocalCount, outcome.pendingCount)
                if (outcome.pendingCount > 0) {
                    launch(Dispatchers.IO) {
                        repository.enrichPlaylistPendingArtworks(outcome.playlistId)
                    }
                }
            }
            onCreated?.invoke(outcome.playlistId)
        }
    }

    private fun launchCloneAndDownloadPlaylist(
        unmatched: List<OnlineCatalogTrack>,
        onCreated: ((Long) -> Unit)?,
        clone: suspend () -> ClonedPlaylistOutcome?,
    ) {
        scope.launch {
            val outcome = clone() ?: return@launch
            if (!outcome.alreadyExisted && outcome.pendingCount > 0) {
                launch(Dispatchers.IO) {
                    repository.enrichPlaylistPendingArtworks(outcome.playlistId)
                }
            }

            val tracksToDownload =
                if (outcome.alreadyExisted) {
                    val pending = repository.getPlaylistPendingTracks(outcome.playlistId)
                    if (pending.isNotEmpty()) {
                        pending.map { it.toOnlineCatalogTrack() }
                    } else if (outcome.matchedLocalCount > 0) {
                        emptyList()
                    } else {
                        unmatched
                    }
                } else {
                    unmatched
                }

            onCreated?.invoke(outcome.playlistId)

            if (tracksToDownload.isEmpty()) {
                if (outcome.alreadyExisted) {
                    toast(DownloadMessages.noPendingTracks)
                } else {
                    toastPlaylistSaved(outcome.matchedLocalCount, 0)
                }
                return@launch
            }

            enqueuePendingDownloads(
                outcome.playlistId,
                tracksToDownload,
                true,
            )
        }
    }

    /** Downloads pending metadata tracks (and remote songs) for an already-saved local playlist. */
    fun downloadPlaylistPendingTracks(playlistId: Long) {
        if (playlistId <= 0L) return
        scope.launch {
            repository.rematchPlaylistPendingTracks(playlistId)
            val pending = repository.getPlaylistPendingTracks(playlistId)
            val remoteSongs =
                repository
                    .getPlaylistSongsOrdered(playlistId)
                    .filter { it.isRemote }
            val tracks =
                pending.map { it.toOnlineCatalogTrack() } +
                    remoteSongs.map { song ->
                        OnlineCatalogTrack(
                            identity = song.toIdentity(),
                            id = song.uriString,
                            audioUrl = song.uriString,
                            provider = "YouTube",
                        )
                    }
            if (tracks.isEmpty()) {
                toast(DownloadMessages.noPendingTracks)
                return@launch
            }
            enqueuePendingDownloads(
                playlistId,
                tracks,
                true,
            )
        }
    }

    companion object {
        const val CF_RECOMMENDATIONS_PLAYLIST_TITLE = "Recomendados para vos"
    }

    suspend fun rematchDiscoverAfterLibraryChange(extraSong: Song? = null) {
        val library = libraryWithExtra(extraSong)
        _lbPlaylistDetail.value.data?.let { current ->
            _lbPlaylistDetail.update {
                it.copy(data = current.copy(matches = current.matches.rematchLocals(library)))
            }
        }
        discoverFeedCoordinator.rematchCfRecommendations(library)
    }

    private suspend fun libraryWithExtra(extraSong: Song?): List<Song> =
        repository.allSongsFlow.first().let { list ->
            if (extraSong == null || list.any { it.id == extraSong.id }) {
                list
            } else {
                list + extraSong
            }
        }
}
