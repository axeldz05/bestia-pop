package com.bestiapop.android.ui.screens.discover

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bestiapop.android.ui.MusicPlayerViewModel
import com.bestiapop.android.ui.components.LocalSubmenuGestureSettings
import com.bestiapop.android.ui.components.SongItemActions
import com.bestiapop.android.ui.components.SubmenuSwipeBox
import com.bestiapop.android.ui.components.buildUiIndex
import com.bestiapop.android.ui.components.findAlbumDownloadProgress
import com.bestiapop.android.ui.components.findTracksDownloadProgress
import com.bestiapop.android.ui.components.rememberSongQueueActions
import com.bestiapop.android.ui.screens.library.rememberSongActionDialogs
import com.bestiapop.android.ui.state.CatalogCollectionKind
import com.bestiapop.android.ui.state.ItemLibraryStatus
import com.bestiapop.android.ui.state.ListenBrainzIntegrationCoordinator
import com.bestiapop.android.ui.state.PlaylistDetailNav

/** Level 2: Host for remote/streaming drill-down details (artist, album/collection, ListenBrainz playlist/CF). */
@Composable
fun DiscoverScreen(
    viewModel: MusicPlayerViewModel,
    modifier: Modifier = Modifier,
) {
    val gestureSettings by viewModel.submenuGestureSettings.collectAsStateWithLifecycle()
    val catalogCollection by viewModel.catalogCollection.collectAsStateWithLifecycle()
    val lbPlaylistDetail by viewModel.lbPlaylistDetail.collectAsStateWithLifecycle()
    val cfRecommendationsState by viewModel.cfRecommendations.collectAsStateWithLifecycle()
    val navigation by viewModel.navigation.collectAsStateWithLifecycle()
    val playlistDetail = navigation.playlistDetail
    val selectedLbPlaylistMbid = (playlistDetail as? PlaylistDetailNav.ListenBrainz)?.mbid
    val cfDetailOpen = playlistDetail is PlaylistDetailNav.CfRecommendations

    val currentItem by viewModel.currentItem.collectAsStateWithLifecycle()
    val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()
    val libraryLookupVersion by viewModel.libraryLookupVersion.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle(emptyList())
    val songActions = rememberSongQueueActions(viewModel)
    val songDialogs = rememberSongActionDialogs(viewModel = viewModel, playlists = playlists)
    val songItemActions =
        remember(songActions, songDialogs) {
            SongItemActions.from(songActions, songDialogs)
        }

    val selectedCollectionTitle = catalogCollection.title
    val activeCandidates = catalogCollection.candidates
    val isLoadingCollection = catalogCollection.isLoading

    val hasNestedBack = selectedCollectionTitle != null || selectedLbPlaylistMbid != null || cfDetailOpen
    BackHandler(enabled = hasNestedBack) {
        if (selectedCollectionTitle != null) {
            viewModel.clearSelectedCollection()
        } else if (selectedLbPlaylistMbid != null || cfDetailOpen) {
            viewModel.closePlaylistDetail()
        }
    }

    val activeDownloadsIndex =
        remember(activeDownloads) {
            activeDownloads.buildUiIndex()
        }

    val swipeActions =
        remember(viewModel, gestureSettings.swipeLeftAction, songDialogs) {
            DiscoverSwipeActions(
                onSwipeTrack = { track ->
                    viewModel.executeSubmenuActionForTrack(
                        gestureSettings.swipeLeftAction,
                        track,
                        onAddToPlaylist = { song -> songItemActions.onAddToPlaylist?.invoke(song) },
                        onAddPendingToPlaylist = { pending -> songDialogs.onAddRemoteToPlaylist(pending) },
                    )
                },
                onSwipeAlbum = { album ->
                    viewModel.executeSubmenuActionForAlbum(
                        gestureSettings.swipeLeftAction,
                        album,
                    )
                },
                onSwipeArtist = { artistName ->
                    viewModel.executeSubmenuActionForArtist(
                        gestureSettings.swipeLeftAction,
                        artistName = artistName,
                    )
                },
            )
        }

    val discoverContext =
        remember(swipeActions, activeDownloads, activeDownloadsIndex, viewModel, libraryLookupVersion) {
            DiscoverContext(
                swipeActions = swipeActions,
                activeDownloads = activeDownloads,
                activeDownloadsIndex = activeDownloadsIndex,
                getTrackStatus = viewModel::getTrackLibraryStatus,
                getAlbumStatus = viewModel::getAlbumLibraryStatus,
                onNotifyStatus = { viewModel.toast(it) },
            )
        }

    CompositionLocalProvider(
        LocalSubmenuGestureSettings provides gestureSettings,
        LocalDiscoverContext provides discoverContext,
    ) {
        Box(modifier = modifier.fillMaxSize()) {
            if (selectedCollectionTitle != null) {
                SubmenuSwipeBox(
                    settings = gestureSettings,
                    onSwipeRight = { viewModel.clearSelectedCollection() },
                    onSwipeLeft = {
                        when (catalogCollection.kind) {
                            CatalogCollectionKind.ARTIST -> {
                                swipeActions.onSwipeArtist?.invoke(selectedCollectionTitle)
                            }

                            CatalogCollectionKind.ALBUM -> {
                                viewModel.executeSubmenuActionForAlbum(
                                    gestureSettings.swipeLeftAction,
                                    albumTitle = selectedCollectionTitle,
                                    artistName = activeCandidates.firstOrNull()?.artist.orEmpty(),
                                    albumId = catalogCollection.selectionKey.orEmpty(),
                                    coverUrl = catalogCollection.coverUrl,
                                )
                            }

                            else -> {
                                viewModel.executeSubmenuActionForCandidates(
                                    gestureSettings.swipeLeftAction,
                                    activeCandidates,
                                )
                            }
                        }
                    },
                    canSwipeBack = true,
                    canExecuteAction = activeCandidates.isNotEmpty(),
                ) {
                    val collectionKind = catalogCollection.kind ?: CatalogCollectionKind.ALBUM
                    val collectionProgress =
                        remember(activeDownloads, collectionKind, selectedCollectionTitle, activeCandidates) {
                            if (collectionKind == CatalogCollectionKind.ALBUM) {
                                activeDownloads.findAlbumDownloadProgress(
                                    albumTitle = selectedCollectionTitle,
                                    artistName = activeCandidates.firstOrNull()?.artist.orEmpty(),
                                )
                            } else {
                                activeDownloads.findTracksDownloadProgress(activeCandidates)
                            }
                        }

                    if (collectionKind == CatalogCollectionKind.ARTIST) {
                        DiscoverArtistDetailSection(
                            viewModel = viewModel,
                            artistName = selectedCollectionTitle,
                            coverUrl = catalogCollection.coverUrl,
                            candidates = activeCandidates,
                            albums = catalogCollection.albums,
                            singlesAndEps = catalogCollection.singlesAndEps,
                            appearedOn = catalogCollection.appearedOn,
                            isLoading = isLoadingCollection,
                            currentItem = currentItem,
                        )
                    } else {
                        val clonedPlaylist =
                            remember(playlists, collectionKind, selectedCollectionTitle) {
                                if (collectionKind == CatalogCollectionKind.PLAYLIST) {
                                    playlists.firstOrNull {
                                        it.name.trim().equals(selectedCollectionTitle.trim(), ignoreCase = true)
                                    }
                                } else {
                                    null
                                }
                            }
                        val allCandidatesDownloaded =
                            remember(activeCandidates, viewModel, libraryLookupVersion) {
                                activeCandidates.isNotEmpty() &&
                                    activeCandidates.all {
                                        viewModel.getTrackLibraryStatus(it.identity) == ItemLibraryStatus.DOWNLOADED
                                    }
                            }
                        val collectionStatus =
                            when (collectionKind) {
                                CatalogCollectionKind.ALBUM -> {
                                    viewModel.getAlbumLibraryStatus(
                                        albumTitle = selectedCollectionTitle,
                                        artistName = activeCandidates.firstOrNull()?.artist.orEmpty(),
                                    )
                                }

                                CatalogCollectionKind.PLAYLIST -> {
                                    when {
                                        allCandidatesDownloaded -> ItemLibraryStatus.DOWNLOADED
                                        clonedPlaylist != null -> ItemLibraryStatus.SAVED_REMOTE
                                        else -> ItemLibraryStatus.NOT_IN_LIBRARY
                                    }
                                }

                                CatalogCollectionKind.GENRE -> {
                                    if (allCandidatesDownloaded) {
                                        ItemLibraryStatus.DOWNLOADED
                                    } else {
                                        ItemLibraryStatus.NOT_IN_LIBRARY
                                    }
                                }

                                CatalogCollectionKind.ARTIST -> {
                                    ItemLibraryStatus.NOT_IN_LIBRARY
                                }
                            }

                        val collectionActions =
                            remember(
                                catalogCollection.selectionKey,
                                catalogCollection.coverUrl,
                                catalogCollection.kind,
                                activeCandidates,
                                selectedCollectionTitle,
                                collectionProgress,
                                clonedPlaylist,
                            ) {
                                DiscoverCollectionActions(
                                    onBack = { viewModel.clearSelectedCollection() },
                                    onPlayAll = {
                                        viewModel.playCatalogCandidates(activeCandidates, startIndex = 0, startShuffled = false)
                                    },
                                    onShuffle = {
                                        viewModel.playCatalogCandidates(activeCandidates, startIndex = 0, startShuffled = true)
                                    },
                                    onSaveAlbum = {
                                        if (collectionKind == CatalogCollectionKind.PLAYLIST) {
                                            viewModel.saveCatalogPlaylistAsLocal()
                                        } else {
                                            viewModel.saveAlbumToLibrary(
                                                albumTitle = selectedCollectionTitle,
                                                artistName = activeCandidates.firstOrNull()?.artist.orEmpty(),
                                                coverUrl = catalogCollection.coverUrl,
                                                candidates = activeCandidates,
                                                albumId = catalogCollection.selectionKey.orEmpty(),
                                            )
                                        }
                                    },
                                    onDownloadAll = {
                                        viewModel.downloadSelectedCandidatesBatch()
                                    },
                                    onPlayCandidate = { candidate ->
                                        viewModel.playCatalogCandidate(candidate, activeCandidates)
                                    },
                                    onDownloadCandidate = { candidate ->
                                        viewModel.downloadCatalogCandidate(candidate)
                                    },
                                    onSelectArtist = { artistName ->
                                        viewModel.selectArtistForInspection(artistName)
                                    },
                                    onOpenSavedPlaylist =
                                        clonedPlaylist?.let { saved ->
                                            { viewModel.openLocalPlaylist(saved.id) }
                                        },
                                    isPlaylistSaved = clonedPlaylist != null,
                                    albumDownloadProgress = collectionProgress,
                                )
                            }

                        // Collection Drill-down view (Album / Playlist / Genre)
                        DiscoverCollectionDetailView(
                            title = selectedCollectionTitle,
                            kind = collectionKind,
                            coverUrl = catalogCollection.coverUrl,
                            candidates = activeCandidates,
                            isLoading = isLoadingCollection,
                            albumStatus = collectionStatus,
                            currentItem = currentItem,
                            actions = collectionActions,
                            artist = catalogCollection.artist,
                        )
                    }
                }
            } else if (selectedLbPlaylistMbid != null || cfDetailOpen) {
                val lbItems = lbPlaylistDetail.data?.toPlayableItems() ?: emptyList()
                val cfItems = cfRecommendationsState.data?.toPlayableItems() ?: emptyList()
                val currentItems = if (selectedLbPlaylistMbid != null) lbItems else cfItems
                val lbTitle =
                    lbPlaylistDetail.data
                        ?.detail
                        ?.summary
                        ?.title
                        ?.ifBlank { "Para Ti" }
                val isLbSaved =
                    remember(playlists, lbTitle) {
                        lbTitle != null && playlists.any { it.name.trim().equals(lbTitle.trim(), ignoreCase = true) }
                    }
                val isCfSaved =
                    remember(playlists) {
                        playlists.any {
                            it.name.trim().equals(
                                ListenBrainzIntegrationCoordinator.CF_RECOMMENDATIONS_PLAYLIST_TITLE,
                                ignoreCase = true,
                            )
                        }
                    }
                SubmenuSwipeBox(
                    settings = gestureSettings,
                    onSwipeRight = { viewModel.closePlaylistDetail() },
                    onSwipeLeft = { viewModel.executeSubmenuActionForPlayables(gestureSettings.swipeLeftAction, currentItems) },
                    canSwipeBack = true,
                    canExecuteAction = currentItems.isNotEmpty(),
                ) {
                    DiscoverPlaylistDetailHost(
                        selectedLbPlaylistMbid = selectedLbPlaylistMbid,
                        cfDetailOpen = cfDetailOpen,
                        lbPlaylistDetail = lbPlaylistDetail,
                        cfRecommendationsState = cfRecommendationsState,
                        currentItem = currentItem,
                        activeDownloads = activeDownloads,
                        songActions = songActions,
                        onEditLyrics = songDialogs.onEditLyrics,
                        onBack = { viewModel.closePlaylistDetail() },
                        onDownloadRemote = { viewModel.downloadRemoteItem(it) },
                        onRetryDownload = viewModel::retryActiveDownload,
                        onCancelDownload = viewModel::dismissActiveDownload,
                        onPlayMatched = { items, origin, startIndex ->
                            viewModel.playMatchedTracks(items, origin, startIndex = startIndex)
                        },
                        onShuffleMatched = { items, origin ->
                            viewModel.shuffleMatchedTracks(items, origin)
                        },
                        onSaveLbAsLocal = { onComplete ->
                            viewModel.saveListenBrainzPlaylistAsLocal(onComplete)
                        },
                        onOpenLocalPlaylist = { newId ->
                            viewModel.openLocalPlaylist(newId)
                        },
                        onImportLbWithDownloads = {
                            viewModel.importListenBrainzPlaylistWithDownloads()
                        },
                        songItemActions = songItemActions,
                        onSwipeRemote = { remote ->
                            viewModel.executeSubmenuActionForPlayables(gestureSettings.swipeLeftAction, listOf(remote))
                        },
                        isLbSaved = isLbSaved,
                        isCfSaved = isCfSaved,
                        onSaveCfAsLocal = { onComplete ->
                            viewModel.saveCfRecommendationsAsLocal(onComplete)
                        },
                        onDownloadCfAll = {
                            viewModel.downloadCfRecommendations()
                        },
                    )
                }
            }
        }
    }
}
