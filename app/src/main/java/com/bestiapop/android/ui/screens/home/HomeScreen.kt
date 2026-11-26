package com.bestiapop.android.ui.screens.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bestiapop.android.data.model.Album
import com.bestiapop.android.data.model.Artist
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.data.preferences.DiscoverSourcePreference
import com.bestiapop.android.domain.util.MetadataSplitter
import com.bestiapop.android.domain.util.PhoneticMatchHelper
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.ui.MusicPlayerViewModel
import com.bestiapop.android.ui.components.SearchHistorySheet
import com.bestiapop.android.ui.components.SongItemActions
import com.bestiapop.android.ui.components.rememberSongQueueActions
import com.bestiapop.android.ui.screens.LibraryScreen
import com.bestiapop.android.ui.screens.discover.DiscoverCatalogActions
import com.bestiapop.android.ui.screens.discover.DiscoverHomeFeedView
import com.bestiapop.android.ui.screens.discover.DiscoverListenBrainzActions
import com.bestiapop.android.ui.screens.discover.DiscoverScreen
import com.bestiapop.android.ui.screens.discover.DiscoverTopRelatedActions
import com.bestiapop.android.ui.screens.library.rememberSongActionDialogs
import com.bestiapop.android.ui.state.ItemLibraryStatus
import com.bestiapop.android.ui.state.LibraryBrowseFilter
import com.bestiapop.android.ui.state.PlaylistDetailNav
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
private data class HomeLocalResult(
    val songs: List<Song> = emptyList(),
    val albums: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
) {
    companion object {
        val EMPTY = HomeLocalResult()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: MusicPlayerViewModel,
    modifier: Modifier = Modifier,
) {
    val isOfflineMode by viewModel.isOfflineMode.collectAsStateWithLifecycle()
    val navigation by viewModel.navigation.collectAsStateWithLifecycle()
    val catalogCollection by viewModel.catalogCollection.collectAsStateWithLifecycle()
    val catalogSearch by viewModel.catalogSearch.collectAsStateWithLifecycle()

    var searchQuery by rememberSaveable { mutableStateOf(catalogSearch.searchQueryDraft) }
    var isSearchActive by rememberSaveable { mutableStateOf(catalogSearch.searchQueryDraft.isNotBlank()) }
    val searchListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() }
    val feedScrollState = rememberScrollState()
    var isLibraryBrowseOpen by rememberSaveable { mutableStateOf(false) }
    var showSearchHistorySheet by rememberSaveable { mutableStateOf(false) }

    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val homeTabReselectedTrigger by viewModel.homeTabReselectedTrigger.collectAsStateWithLifecycle()

    LaunchedEffect(catalogSearch.searchQueryDraft) {
        if (catalogSearch.searchQueryDraft != searchQuery) {
            searchQuery = catalogSearch.searchQueryDraft
            isSearchActive = catalogSearch.searchQueryDraft.isNotBlank()
        }
    }

    LaunchedEffect(homeTabReselectedTrigger) {
        if (homeTabReselectedTrigger > 0L) {
            isLibraryBrowseOpen = false
            isSearchActive = false
            searchQuery = ""
            showSearchHistorySheet = false
            focusManager.clearFocus(force = true)
            keyboardController?.hide()
            searchListState.scrollToItem(0)
            if (feedScrollState.value > 0) {
                feedScrollState.animateScrollTo(0)
            }
        }
    }

    // Inspecting a local album/artist/genre or local playlist -> delegate directly to LibraryScreen
    val hasLocalDetail =
        navigation.libraryStack.albumName != null ||
            navigation.libraryStack.artistName != null ||
            navigation.libraryStack.genreName != null ||
            (navigation.playlistDetail is PlaylistDetailNav.Local)

    // Inspecting an online album/artist collection or ListenBrainz/CF detail -> delegate to DiscoverScreen
    val hasRemoteDetail =
        catalogCollection.title != null ||
            navigation.playlistDetail is PlaylistDetailNav.ListenBrainz ||
            navigation.playlistDetail is PlaylistDetailNav.CfRecommendations

    if (hasLocalDetail || isLibraryBrowseOpen) {
        LibraryScreen(
            viewModel = viewModel,
            onBackToHome = {
                isLibraryBrowseOpen = false
                viewModel.clearSelectedCollection()
                viewModel.popLibraryNested()
                viewModel.closePlaylistDetail()
                viewModel.setSearchQuery("")
                viewModel.setLibraryBrowseFilter(LibraryBrowseFilter.SONGS)
            },
        )
        return
    }

    if (hasRemoteDetail) {
        DiscoverScreen(viewModel = viewModel)
        return
    }

    // --- HOME FEED & SEARCH ---
    val allSongs by viewModel.libraryProjection.catalogSongs.collectAsStateWithLifecycle(emptyList())
    val albums by viewModel.libraryProjection.unfilteredAlbums.collectAsStateWithLifecycle()
    val artists by viewModel.libraryProjection.unfilteredArtists.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle(emptyList())
    val frequentSongs by viewModel.frequentSongs.collectAsStateWithLifecycle()
    val recentSongs by viewModel.libraryProjection.unfilteredRecentSongs.collectAsStateWithLifecycle()
    val currentItem by viewModel.currentItem.collectAsStateWithLifecycle()
    val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()
    val libraryBlobsSettings by viewModel.libraryBlobsSettings.collectAsStateWithLifecycle()

    // Streaming discovery feeds
    val discoverFeed by viewModel.discoverFeed.collectAsStateWithLifecycle()
    val isLoadingDiscoverFeed by viewModel.isLoadingDiscoverFeed.collectAsStateWithLifecycle()
    val discoverSource by viewModel.discoverSource.collectAsStateWithLifecycle()
    val topRelatedFeed by viewModel.topRelatedFeed.collectAsStateWithLifecycle()
    val isLoadingTopRelated by viewModel.isLoadingTopRelatedFeed.collectAsStateWithLifecycle()
    val lbDiscover by viewModel.lbDiscover.collectAsStateWithLifecycle()
    val cfRecommendationsState by viewModel.cfRecommendations.collectAsStateWithLifecycle()
    val cfRecommendations = cfRecommendationsState.data
    val lbSettings by viewModel.listenBrainzSettings.collectAsStateWithLifecycle()
    val activeRadioTargetKey by viewModel.activeRadioTargetKey.collectAsStateWithLifecycle()

    val recentSearches by viewModel.recentSearches.collectAsStateWithLifecycle()

    val songActions = rememberSongQueueActions(viewModel)
    val songDialogs = rememberSongActionDialogs(viewModel = viewModel, playlists = playlists)
    val songItemActions =
        remember(songActions, songDialogs) {
            SongItemActions.from(songActions, songDialogs)
        }

    val localResult by produceState(
        initialValue = HomeLocalResult.EMPTY,
        isSearchActive,
        searchQuery,
        allSongs,
        albums,
        artists,
        playlists,
    ) {
        if (!isSearchActive || searchQuery.isBlank()) {
            value = HomeLocalResult.EMPTY
            return@produceState
        }
        value =
            withContext(Dispatchers.Default) {
                val cleanQuery = searchQuery.trim()
                val normQuery = TrackMatchKeys.normalize(cleanQuery)
                val tokens = normQuery.split(' ').filter { it.isNotEmpty() }
                val foldedNormQuery = if (normQuery.length >= 3) PhoneticMatchHelper.fold(normQuery) else ""
                val foldedTokens =
                    if (foldedNormQuery.isNotEmpty()) {
                        foldedNormQuery.split(' ').filter { it.length >= 2 }
                    } else {
                        emptyList()
                    }

                val matchingSongs = viewModel.filterLocalSongs(allSongs, cleanQuery)

                val directAlbums =
                    if (normQuery.isEmpty()) {
                        emptyList()
                    } else {
                        albums.filter { album ->
                            TrackMatchKeys.matchesQuery(
                                "${album.displayName} ${album.name} ${album.artist} ${album.genre ?: ""}",
                                normQuery,
                                tokens,
                            )
                        }
                    }
                val matchingAlbums =
                    if (directAlbums.isNotEmpty()) {
                        directAlbums
                    } else if (tokens.isNotEmpty()) {
                        albums.filter { album ->
                            val haystack = "${album.displayName} ${album.name} ${album.artist} ${album.genre ?: ""}"
                            val words = TrackMatchKeys.normalize(haystack).split(' ').filter { it.isNotEmpty() }
                            tokens.all { qToken -> words.any { word -> PhoneticMatchHelper.matchesFuzzyToken(qToken, word) } } ||
                                (
                                    foldedNormQuery.isNotEmpty() &&
                                        (
                                            PhoneticMatchHelper.matchesPhoneticallyFolded(
                                                foldedNormQuery,
                                                "${album.name} ${album.artist}",
                                                queryTokens = foldedTokens,
                                            ) ||
                                                PhoneticMatchHelper.matchesPhoneticallyFolded(
                                                    foldedNormQuery,
                                                    album.name,
                                                    queryTokens = foldedTokens,
                                                )
                                        )
                                )
                        }
                    } else {
                        emptyList()
                    }

                val directArtists =
                    if (normQuery.isEmpty()) {
                        emptyList()
                    } else {
                        artists.filter { artist ->
                            TrackMatchKeys.matchesQuery(artist.name, normQuery, tokens) ||
                                MetadataSplitter.artistAliases(artist.name).any { alias ->
                                    TrackMatchKeys.matchesQuery(alias, normQuery, tokens)
                                }
                        }
                    }
                val matchingArtists =
                    if (directArtists.isNotEmpty()) {
                        directArtists
                    } else if (tokens.isNotEmpty()) {
                        artists.filter { artist ->
                            val words = TrackMatchKeys.normalize(artist.name).split(' ').filter { it.isNotEmpty() }
                            tokens.all { qToken -> words.any { word -> PhoneticMatchHelper.matchesFuzzyToken(qToken, word) } } ||
                                (
                                    foldedNormQuery.isNotEmpty() &&
                                        PhoneticMatchHelper.matchesPhoneticallyFolded(
                                            foldedNormQuery,
                                            artist.name,
                                            queryTokens = foldedTokens,
                                        )
                                )
                        }
                    } else {
                        emptyList()
                    }

                val directPlaylists =
                    if (normQuery.isEmpty()) {
                        emptyList()
                    } else {
                        playlists.filter { playlist ->
                            TrackMatchKeys.matchesQuery(
                                playlist.name,
                                normQuery,
                                tokens,
                            )
                        }
                    }
                val matchingPlaylists =
                    if (directPlaylists.isNotEmpty()) {
                        directPlaylists
                    } else if (tokens.isNotEmpty()) {
                        playlists.filter { playlist ->
                            val words = TrackMatchKeys.normalize(playlist.name).split(' ').filter { it.isNotEmpty() }
                            tokens.all { qToken -> words.any { word -> PhoneticMatchHelper.matchesFuzzyToken(qToken, word) } } ||
                                (
                                    foldedNormQuery.isNotEmpty() &&
                                        PhoneticMatchHelper.matchesPhoneticallyFolded(
                                            foldedNormQuery,
                                            playlist.name,
                                            queryTokens = foldedTokens,
                                        )
                                )
                        }
                    } else {
                        emptyList()
                    }

                HomeLocalResult(
                    songs = matchingSongs,
                    albums = matchingAlbums,
                    artists = matchingArtists,
                    playlists = matchingPlaylists,
                )
            }
    }

    val unifiedArtists =
        remember(isSearchActive, localResult.artists, catalogSearch.artists) {
            if (!isSearchActive) {
                emptyList()
            } else {
                MetadataSplitter.deduplicateArtists(localResult.artists + catalogSearch.artists)
            }
        }

    val deduplicatedTracks by produceState(
        initialValue = emptyList<OnlineCatalogTrack>(),
        isSearchActive,
        catalogSearch.tracks,
        localResult.songs,
    ) {
        if (!isSearchActive || catalogSearch.tracks.isEmpty()) {
            value = emptyList()
            return@produceState
        }
        value =
            withContext(Dispatchers.Default) {
                catalogSearch.tracks.filterNot { remote ->
                    viewModel.findLocalSongFor(remote.identity) != null
                }
            }
    }

    val deduplicatedAlbums by produceState(
        initialValue = emptyList<CatalogAlbum>(),
        isSearchActive,
        catalogSearch.albums,
        albums,
    ) {
        if (!isSearchActive || catalogSearch.albums.isEmpty()) {
            value = emptyList()
            return@produceState
        }
        value =
            withContext(Dispatchers.Default) {
                catalogSearch.albums.filterNot { catAlb ->
                    viewModel.getAlbumLibraryStatus(catAlb.title, catAlb.artist) == ItemLibraryStatus.DOWNLOADED
                }
            }
    }

    // Prepare Speed Dial items
    val speedDialItems =
        remember(playlists, albums, lbDiscover, isOfflineMode) {
            buildHomeSpeedDialItems(
                playlists = playlists,
                albums = albums,
                onlinePlaylists = lbDiscover.data ?: emptyList(),
                isOfflineMode = isOfflineMode,
                onOpenPlaylist = { pl ->
                    viewModel.openLocalPlaylist(pl.id)
                    isLibraryBrowseOpen = true
                },
                onPlayAlbum = { alb ->
                    viewModel.playAlbum(alb)
                },
                onOpenOnlinePlaylist = { lbPl ->
                    viewModel.openListenBrainzPlaylistDetail(lbPl.mbid)
                },
            )
        }

    // Refresh feeds if empty
    LaunchedEffect(Unit) {
        if (!isOfflineMode) {
            if (discoverFeed.recommendedTracks.isEmpty() && discoverFeed.recommendedAlbums.isEmpty()) {
                viewModel.refreshDiscoverFeed()
            }
            if (topRelatedFeed.topArtists.isEmpty() && topRelatedFeed.topAlbums.isEmpty()) {
                viewModel.refreshTopRelatedFeed()
            }
        }
    }

    BackHandler(enabled = isSearchActive) {
        searchQuery = ""
        isSearchActive = false
        viewModel.setCatalogSearchDraft("")
        viewModel.cancelCatalogSearch()
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    Column(modifier = modifier.fillMaxSize()) {
        // --- TOP SEARCH BAR ---
        HomeTopSearchBar(
            query = searchQuery,
            onQueryChange = { newQuery ->
                if (searchQuery != newQuery) {
                    searchQuery = newQuery
                    if (newQuery.isBlank()) {
                        viewModel.setCatalogSearchDraft("")
                        viewModel.cancelCatalogSearch()
                    } else {
                        viewModel.setCatalogSearchDraft(newQuery)
                    }
                }
            },
            onQueryDebounced = { debouncedQuery ->
                if (!isOfflineMode && debouncedQuery.isNotBlank()) {
                    viewModel.searchCatalog(query = debouncedQuery, saveToRecent = false)
                } else if (debouncedQuery.isBlank()) {
                    viewModel.cancelCatalogSearch()
                }
            },
            onActiveChanged = { active ->
                if (isSearchActive != active) {
                    isSearchActive = active
                    if (!active) {
                        searchQuery = ""
                        viewModel.setCatalogSearchDraft("")
                        viewModel.cancelCatalogSearch()
                    }
                }
            },
            onSearchSubmit = { query ->
                searchQuery = query
                viewModel.setCatalogSearchDraft(query)
                viewModel.commitActiveSearchToHistory(query)
                focusManager.clearFocus(force = true)
                keyboardController?.hide()
                if (!isOfflineMode && query.isNotBlank()) {
                    viewModel.submitCatalogSearch(query)
                }
            },
            onClear = {
                searchQuery = ""
                isSearchActive = false
                viewModel.setCatalogSearchDraft("")
                viewModel.cancelCatalogSearch()
            },
            onOpenHistory = { showSearchHistorySheet = true },
        )

        // --- TU BIBLIOTECA SHORTCUTS ROW ---
        if (!isSearchActive) {
            LibraryCollectionsRow(
                songCount = allSongs.size,
                albumCount = albums.size,
                artistCount = artists.size,
                playlistCount = playlists.size,
                onSelectFilter = { filter ->
                    viewModel.setLibraryBrowseFilter(filter)
                    isLibraryBrowseOpen = true
                },
                filters = libraryBlobsSettings.enabledFilters,
                showTitle = false,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }

        // --- CONTENT: UNIFIED SEARCH OR HOME FEED ---
        if (isSearchActive) {
            UnifiedSearchSection(
                searchQuery = searchQuery,
                lazyListState = searchListState,
                localSongs = localResult.songs,
                localAlbums = localResult.albums,
                localPlaylists = localResult.playlists,
                catalogTracks = deduplicatedTracks,
                catalogAlbums = deduplicatedAlbums,
                catalogPlaylists = catalogSearch.playlists,
                isSearchingOnline = catalogSearch.isSearching,
                currentSongUri = currentItem?.mediaId,
                songItemActions = songItemActions,
                onPlayLocalSong =
                    remember(viewModel, localResult.songs, allSongs) {
                        { song ->
                            viewModel.playSearchedSong(
                                song = song,
                                filteredCollection = localResult.songs,
                                fullCollection = allSongs,
                            )
                        }
                    },
                onSelectLocalAlbum =
                    remember(viewModel) {
                        { album -> viewModel.openLibraryAlbum(album.name) }
                    },
                onSelectLocalPlaylist =
                    remember(viewModel) {
                        { playlist -> viewModel.openLocalPlaylist(playlist.id) }
                    },
                onPlayCatalogTrack =
                    remember(viewModel) {
                        { track -> viewModel.playCatalogOrLocalTrack(track) }
                    },
                onDownloadCatalogTrack =
                    remember(viewModel) {
                        { track -> viewModel.downloadOnlineTrack(track) }
                    },
                onSelectCatalogAlbum =
                    remember(viewModel) {
                        { album -> viewModel.openAlbum(album) }
                    },
                onSelectCatalogPlaylist =
                    remember(viewModel) {
                        { playlist -> viewModel.selectPlaylistForInspection(playlist) }
                    },
                onSearchMoreOnline =
                    remember(viewModel) {
                        { viewModel.searchMore() }
                    },
                activeDownloads = activeDownloads,
                canLoadMoreOnline = catalogSearch.canLoadMore,
                isLoadingMoreOnline = catalogSearch.isLoadingMore,
                artists = unifiedArtists,
                onSelectArtist =
                    remember(viewModel, localResult.artists, isOfflineMode) {
                        { artist ->
                            val isLocal = localResult.artists.any { it.name.equals(artist.name, ignoreCase = true) }
                            if (isLocal || isOfflineMode) {
                                viewModel.openLibraryArtist(artist.name)
                            } else {
                                viewModel.selectArtistForInspection(artist.name)
                            }
                        }
                    },
                onEnqueueCatalogTrack =
                    remember(viewModel) {
                        { track -> viewModel.enqueueCatalogOrLocalTrack(track) }
                    },
                modifier = Modifier.weight(1f),
            )
        } else {
            HomeFeedContent(
                speedDialItems = speedDialItems,
                recentSongs = recentSongs,
                frequentSongs = frequentSongs,
                onPlayRecentSong = { song -> viewModel.playCollection(recentSongs, song) },
                onPlayFrequentSong = { song -> viewModel.playCollection(frequentSongs, song) },
                modifier = Modifier.weight(1f),
                scrollState = feedScrollState,
                discoveryContent = {
                    if (!isOfflineMode) {
                        val catalogActions =
                            remember(viewModel, catalogSearch.isLoadingMore, catalogSearch.canLoadMore) {
                                DiscoverCatalogActions(
                                    onPlayTrack = viewModel::playCatalogOrLocalTrack,
                                    onDownloadTrack = viewModel::downloadOnlineTrack,
                                    onSelectAlbum = viewModel::openAlbum,
                                    onSaveAlbum = { album -> viewModel.saveAlbumToLibrary(album) },
                                    onSelectPlaylist = viewModel::selectPlaylistForInspection,
                                    onSelectGenre = viewModel::selectGenreForInspection,
                                    onSearchMore = viewModel::searchMore,
                                    onSelectArtist = viewModel::selectArtistForInspection,
                                    isLoadingMore = catalogSearch.isLoadingMore,
                                    canLoadMore = catalogSearch.canLoadMore,
                                    onPlayTrackInCollection = viewModel::playCatalogOrLocalTrack,
                                )
                            }

                        val topRelatedActions =
                            remember(viewModel) {
                                DiscoverTopRelatedActions(
                                    onSelectArtist = viewModel::selectArtistForInspection,
                                    onStartRadioForArtist = viewModel::startRadioForArtist,
                                    onSelectAlbum = viewModel::openAlbum,
                                    onStartRadioForAlbum = viewModel::startRadioForAlbum,
                                    onPlayTrack = { item ->
                                        if (item.localSong != null) {
                                            viewModel.playSong(item.localSong)
                                        } else {
                                            searchQuery = item.title
                                            viewModel.setCatalogSearchDraft(item.title)
                                            viewModel.submitCatalogSearch(item.title)
                                        }
                                    },
                                    onStartRadioForTrack = viewModel::startRadioForTrack,
                                    onRefresh = { viewModel.refreshTopRelatedFeed(forceRefresh = true) },
                                )
                            }

                        val lbActions =
                            remember(viewModel) {
                                DiscoverListenBrainzActions(
                                    onOpenPlaylist = { viewModel.openListenBrainzPlaylistDetail(it) },
                                    onOpenCfRecommendations = { viewModel.openCfRecommendationsDetail() },
                                )
                            }

                        DiscoverHomeFeedView(
                            feed = discoverFeed,
                            isLoading = isLoadingDiscoverFeed,
                            onRefresh = { viewModel.refreshDiscoverFeed(forceRefresh = true) },
                            source = discoverSource,
                            onSourceChange = { src -> viewModel.setDiscoverSource(src) },
                            topRelatedFeed = topRelatedFeed,
                            isLoadingTopRelated = isLoadingTopRelated,
                            topRelatedActions = topRelatedActions,
                            activeRadioTargetKey = activeRadioTargetKey,
                            lbDiscoverPlaylists = lbDiscover.data ?: emptyList(),
                            cfRecommendations = cfRecommendations,
                            lbActions = lbActions,
                            showLbSections = discoverSource != DiscoverSourcePreference.DEEZER && lbSettings.enabled,
                            actions = catalogActions,
                            scrollState = null,
                        )
                    }
                },
            )
        }
    }

    if (showSearchHistorySheet) {
        SearchHistorySheet(
            recentSearches = recentSearches,
            onSelectQuery = { query ->
                searchQuery = query
                isSearchActive = query.isNotBlank()
                viewModel.setCatalogSearchDraft(query)
                viewModel.addRecentSearch(query)
                if (!isOfflineMode) {
                    viewModel.submitCatalogSearch(query)
                }
                showSearchHistorySheet = false
            },
            onRemoveQuery = { viewModel.removeRecentSearch(it) },
            onClearAll = { viewModel.clearRecentSearches() },
            onDismiss = { showSearchHistorySheet = false },
        )
    }
}
