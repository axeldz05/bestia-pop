package com.bestiapop.android.ui.screens.library

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bestiapop.android.data.model.Album
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.data.network.MetadataFetcher
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.MetadataSplitter
import com.bestiapop.android.domain.util.albumGroupingKey
import com.bestiapop.android.domain.util.studioAlbumKeysByArtist
import com.bestiapop.android.ui.MusicPlayerViewModel
import com.bestiapop.android.ui.components.ArtistDetailActions
import com.bestiapop.android.ui.components.ArtistDetailLayout
import com.bestiapop.android.ui.components.SongItemActions
import com.bestiapop.android.ui.components.rememberSongQueueActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class LocalArtistSections(
    val songs: List<Song> = emptyList(),
    val albums: List<Album> = emptyList(),
    val appearedOn: List<Album> = emptyList(),
)

/**
 * Dedicated Artist Detail Submenu in Library and Discover.
 * Loads local artist information and local albums asynchronously off the main thread,
 * followed by an asynchronous background fetch of artist discography and top tracks
 * when offline mode is disabled. Also supports displaying preloaded catalog data.
 */
@Composable
fun LibraryArtistDetailView(
    artistName: String,
    viewModel: MusicPlayerViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    initialCoverUrl: String? = null,
    initialAlbums: List<CatalogAlbum> = emptyList(),
    initialSinglesAndEps: List<CatalogAlbum> = emptyList(),
    initialAppearedOn: List<CatalogAlbum> = emptyList(),
    initialTopTracks: List<CatalogTrackCandidate> = emptyList(),
    isLoading: Boolean = false,
    fetchOnlineWhenEmpty: Boolean = true,
) {
    val allSongs by viewModel.libraryProjection.unfilteredSongs.collectAsStateWithLifecycle()
    val allAlbums by viewModel.libraryProjection.unfilteredAlbums.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle(emptyList())
    val currentSongId by viewModel.currentSongId.collectAsStateWithLifecycle()
    val currentItem by viewModel.currentItem.collectAsStateWithLifecycle()
    val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()
    val isOfflineMode by viewModel.isOfflineMode.collectAsStateWithLifecycle()

    val localSections by produceState(
        initialValue = LocalArtistSections(),
        allSongs,
        allAlbums,
        artistName,
    ) {
        value =
            withContext(Dispatchers.Default) {
                val targetKey = MetadataSplitter.artistIdentityKey(artistName)
                val artistSongs = viewModel.songsForArtist(allSongs, artistName)
                val candidateArtists =
                    MetadataSplitter.buildCandidateArtists(
                        allSongs,
                        { it.artist },
                        IdentifyRanking::isPlaceholderArtist,
                    )
                val primaryAlbums = mutableListOf<Album>()
                val candidateAppearedOn = mutableListOf<Album>()
                for (album in allAlbums) {
                    val isPrimary =
                        MetadataSplitter.artistIdentityKey(album.artist) == targetKey ||
                            MetadataSplitter.splitArtists(album.artist, candidateArtists).any {
                                MetadataSplitter.artistIdentityKey(it) == targetKey
                            }
                    if (isPrimary) {
                        primaryAlbums.add(album)
                    } else if (!IdentifyRanking.isGenericAlbum(album.name)) {
                        candidateAppearedOn.add(album)
                    }
                }
                val studioKeys = studioAlbumKeysByArtist(allSongs, IdentifyRanking::isGenericAlbum)
                val artistSongByGroupingKey = HashMap<String, MutableList<Song>>(artistSongs.size * 2)
                for (song in artistSongs) {
                    val gKey =
                        albumGroupingKey(
                            album = song.album,
                            artist = song.artist,
                            studioKeysByArtist = studioKeys,
                            isGeneric = IdentifyRanking::isGenericAlbum,
                        )
                    artistSongByGroupingKey.getOrPut(gKey) { ArrayList(2) }.add(song)
                }
                val appearedOnAlbums =
                    candidateAppearedOn.filter { album ->
                        val songsInBucket = artistSongByGroupingKey[album.groupingKey].orEmpty()
                        if (songsInBucket.isEmpty()) return@filter false
                        val albumArtistKeys =
                            MetadataSplitter
                                .splitArtists(album.artist, candidateArtists)
                                .mapTo(HashSet()) { MetadataSplitter.artistIdentityKey(it) }
                        val isCompilationAlbum =
                            album.artist.equals("Various Artists", ignoreCase = true) ||
                                album.artist.equals("Varios Artistas", ignoreCase = true)
                        isCompilationAlbum ||
                            songsInBucket.any { song ->
                                MetadataSplitter.splitArtists(song.artist, candidateArtists).any {
                                    MetadataSplitter.artistIdentityKey(it) in albumArtistKeys
                                }
                            }
                    }
                LocalArtistSections(
                    songs = artistSongs,
                    albums = primaryAlbums,
                    appearedOn = appearedOnAlbums,
                )
            }
    }
    val localSongs = localSections.songs
    val localAlbums = localSections.albums
    val localAppearedOn = localSections.appearedOn

    var showArtistMenu by remember { mutableStateOf(false) }

    // Online catalog data (reset when artistName changes; initialize from cache immediately when present)
    val cachedInitial =
        remember(artistName) {
            if (initialAlbums.isNotEmpty() ||
                initialSinglesAndEps.isNotEmpty() ||
                initialAppearedOn.isNotEmpty() ||
                initialTopTracks.isNotEmpty()
            ) {
                null
            } else {
                MetadataFetcher.getCachedArtistDiscography(artistName)
            }
        }
    var onlineCoverUrl by remember(artistName) {
        mutableStateOf(
            initialCoverUrl
                ?: cachedInitial?.artistHit?.pictureUrl
                ?: cachedInitial?.albums?.firstOrNull()?.coverUrl
                ?: cachedInitial?.singlesAndEps?.firstOrNull()?.coverUrl
                ?: cachedInitial?.appearedOn?.firstOrNull()?.coverUrl,
        )
    }
    var onlineAlbums by remember(artistName) {
        mutableStateOf(initialAlbums.ifEmpty { cachedInitial?.albums.orEmpty() })
    }
    var onlineSinglesAndEps by remember(artistName) {
        mutableStateOf(initialSinglesAndEps.ifEmpty { cachedInitial?.singlesAndEps.orEmpty() })
    }
    var onlineAppearedOn by remember(artistName) {
        mutableStateOf(initialAppearedOn.ifEmpty { cachedInitial?.appearedOn.orEmpty() })
    }
    var onlineTopTracks by remember(artistName) {
        mutableStateOf(
            initialTopTracks.ifEmpty {
                cachedInitial?.topTracks?.map { MetadataFetcher.toCatalogCandidate(it) }.orEmpty()
            },
        )
    }
    var isFetchingOnline by remember(artistName) { mutableStateOf(false) }

    LaunchedEffect(
        artistName,
        isOfflineMode,
        isLoading,
        fetchOnlineWhenEmpty,
        initialAlbums,
        initialSinglesAndEps,
        initialAppearedOn,
        initialTopTracks,
        initialCoverUrl,
    ) {
        if (initialAlbums.isNotEmpty() || initialSinglesAndEps.isNotEmpty() || initialAppearedOn.isNotEmpty() ||
            initialTopTracks.isNotEmpty()
        ) {
            onlineAlbums = initialAlbums
            onlineSinglesAndEps = initialSinglesAndEps
            onlineAppearedOn = initialAppearedOn
            onlineTopTracks = initialTopTracks
            onlineCoverUrl =
                initialCoverUrl
                    ?: initialAlbums.firstOrNull()?.coverUrl
                    ?: initialSinglesAndEps.firstOrNull()?.coverUrl
                    ?: initialAppearedOn.firstOrNull()?.coverUrl
            isFetchingOnline = false
            return@LaunchedEffect
        }
        // When an upstream coordinator owns this fetch (isLoading == true or fetchOnlineWhenEmpty == false),
        // avoid triggering a duplicate request.
        if (isLoading || !fetchOnlineWhenEmpty) {
            isFetchingOnline = false
            return@LaunchedEffect
        }
        if (isOfflineMode || artistName.isBlank()) {
            onlineCoverUrl = null
            onlineAlbums = emptyList()
            onlineSinglesAndEps = emptyList()
            onlineAppearedOn = emptyList()
            onlineTopTracks = emptyList()
            isFetchingOnline = false
            return@LaunchedEffect
        }
        val cached = MetadataFetcher.getCachedArtistDiscography(artistName)
        if (cached != null) {
            onlineCoverUrl =
                cached.artistHit?.pictureUrl
                    ?: cached.albums.firstOrNull()?.coverUrl
                    ?: cached.singlesAndEps.firstOrNull()?.coverUrl
                    ?: cached.appearedOn.firstOrNull()?.coverUrl
            onlineAlbums = cached.albums
            onlineSinglesAndEps = cached.singlesAndEps
            onlineAppearedOn = cached.appearedOn
            onlineTopTracks = cached.topTracks.map { MetadataFetcher.toCatalogCandidate(it) }
            isFetchingOnline = false
            return@LaunchedEffect
        }
        val hasLocalTracks =
            withContext(Dispatchers.Default) {
                viewModel.songsForArtist(allSongs, artistName).isNotEmpty()
            }
        if (hasLocalTracks && viewModel.isNetworkMetered()) {
            isFetchingOnline = false
            return@LaunchedEffect
        }
        isFetchingOnline = true
        try {
            val discography =
                withContext(Dispatchers.IO) {
                    MetadataFetcher.fetchArtistDiscography(artistName)
                }
            onlineCoverUrl =
                discography.artistHit?.pictureUrl
                    ?: discography.albums.firstOrNull()?.coverUrl
                    ?: discography.singlesAndEps.firstOrNull()?.coverUrl
                    ?: discography.appearedOn.firstOrNull()?.coverUrl
            onlineAlbums = discography.albums
            onlineSinglesAndEps = discography.singlesAndEps
            onlineAppearedOn = discography.appearedOn
            onlineTopTracks = discography.topTracks.map { MetadataFetcher.toCatalogCandidate(it) }
        } catch (_: Exception) {
            // Ignore network errors gracefully
        } finally {
            isFetchingOnline = false
        }
    }

    val effectiveLoading = isLoading || isFetchingOnline
    val songQueueActions = rememberSongQueueActions(viewModel)
    val songDialogs = rememberSongActionDialogs(viewModel = viewModel, playlists = playlists)
    val songItemActions =
        remember(songQueueActions, songDialogs) {
            SongItemActions.from(songQueueActions, songDialogs)
        }

    val displayCoverUrl =
        onlineCoverUrl
            ?: localAlbums.firstNotNullOfOrNull { it.artworkUri?.takeIf(String::isNotBlank) }
            ?: localSongs.firstArtworkUri()

    val summaryText =
        buildString {
            if (localSongs.isNotEmpty()) append("${localSongs.size} en biblioteca • ")
            val totalReleases =
                if (onlineAlbums.isNotEmpty() || onlineSinglesAndEps.isNotEmpty()) {
                    onlineAlbums.size + onlineSinglesAndEps.size
                } else {
                    localAlbums.size
                }
            append("$totalReleases lanzamientos")
        }

    val onStartRadio: () -> Unit = {
        val seed = localSongs.randomOrNull()
        if (seed != null) {
            viewModel.startRadio(seedSong = seed)
        } else {
            viewModel.startRadio()
        }
    }

    val artistActions =
        remember(
            viewModel,
            localSongs,
            onlineTopTracks,
            artistName,
            onBack,
            onStartRadio,
        ) {
            ArtistDetailActions(
                onBack = onBack,
                onPlayAll = {
                    if (localSongs.isNotEmpty()) {
                        viewModel.playArtist(artistName, startShuffled = false)
                    } else if (onlineTopTracks.isNotEmpty()) {
                        viewModel.playCatalogCandidates(onlineTopTracks, startIndex = 0, startShuffled = false)
                    }
                },
                onShuffle = {
                    if (localSongs.isNotEmpty()) {
                        viewModel.playArtist(artistName, startShuffled = true)
                    } else if (onlineTopTracks.isNotEmpty()) {
                        viewModel.playCatalogCandidates(onlineTopTracks, startIndex = 0, startShuffled = true)
                    }
                },
                onStartRadio = onStartRadio,
                onSelectLocalAlbum = { album ->
                    viewModel.openLibraryAlbum(album.name, fromNestedParent = true)
                },
                onSelectOnlineAlbum = { album ->
                    viewModel.openAlbum(album, fromNestedParent = true)
                },
                onSaveOnlineAlbum = { album ->
                    viewModel.saveAlbumToLibrary(album)
                },
                onPlayTrack = { candidate ->
                    viewModel.playCatalogCandidate(candidate, onlineTopTracks)
                },
                onDownloadTrack = { candidate ->
                    viewModel.downloadCatalogCandidate(candidate)
                },
                onPlayLocalSong = { song ->
                    viewModel.playCollection(localSongs, song)
                },
                getAlbumStatus = { album -> viewModel.getAlbumLibraryStatus(album) },
                getTrackStatus = { candidate -> viewModel.getTrackLibraryStatus(candidate.identity) },
            )
        }

    ArtistDetailLayout(
        artistName = artistName,
        actions = artistActions,
        summary = summaryText,
        displayCoverUrl = displayCoverUrl,
        localAlbums = localAlbums,
        onlineAlbums = onlineAlbums,
        onlineSinglesAndEps = onlineSinglesAndEps,
        localAppearedOn = localAppearedOn,
        onlineAppearedOn = onlineAppearedOn,
        onlineTopTracks = onlineTopTracks,
        localSongs = localSongs,
        currentSongId = currentSongId,
        songActions = songItemActions,
        currentItem = currentItem,
        activeDownloads = activeDownloads,
        isLoading = effectiveLoading,
        playEnabled = localSongs.isNotEmpty() || localAlbums.isNotEmpty() || onlineTopTracks.isNotEmpty(),
        modifier = modifier,
        headerTrailing = {
            Box {
                IconButton(onClick = { showArtistMenu = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Opciones del artista",
                    )
                }
                DropdownMenu(
                    expanded = showArtistMenu,
                    onDismissRequest = { showArtistMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Reproducir siguiente") },
                        onClick = {
                            showArtistMenu = false
                            viewModel.playArtistNext(artistName)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Añadir a la cola") },
                        onClick = {
                            showArtistMenu = false
                            viewModel.enqueueArtist(artistName)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Iniciar radio") },
                        onClick = {
                            showArtistMenu = false
                            onStartRadio()
                        },
                    )
                }
            }
        },
    )
}
