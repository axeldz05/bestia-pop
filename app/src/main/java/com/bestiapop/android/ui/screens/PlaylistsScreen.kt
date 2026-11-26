package com.bestiapop.android.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bestiapop.android.data.model.ActiveDownload
import com.bestiapop.android.data.model.DownloadMessages
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.PlaylistMessages
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.data.model.toPlayableItem
import com.bestiapop.android.data.preferences.SubmenuSwipeAction
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.candidateMatchKeys
import com.bestiapop.android.ui.MusicPlayerViewModel
import com.bestiapop.android.ui.components.AlbumDownloadStateButton
import com.bestiapop.android.ui.components.ArtworkHero
import com.bestiapop.android.ui.components.ArtworkThumbnail
import com.bestiapop.android.ui.components.CollectionDetailHero
import com.bestiapop.android.ui.components.DownloadMissingTracksButton
import com.bestiapop.android.ui.components.EmptyListHint
import com.bestiapop.android.ui.components.LocalReorderListState
import com.bestiapop.android.ui.components.LocalSubmenuGestureSettings
import com.bestiapop.android.ui.components.PlayShuffleIconPair
import com.bestiapop.android.ui.components.PlaylistFormDialog
import com.bestiapop.android.ui.components.PlaylistHeader
import com.bestiapop.android.ui.components.PlaylistHeaderActions
import com.bestiapop.android.ui.components.RemoteTrackPlaceholderRow
import com.bestiapop.android.ui.components.ScreenBackHeader
import com.bestiapop.android.ui.components.SingleLineText
import com.bestiapop.android.ui.components.SongItemActions
import com.bestiapop.android.ui.components.SongListItem
import com.bestiapop.android.ui.components.SongQueueActions
import com.bestiapop.android.ui.components.SubmenuSwipeBox
import com.bestiapop.android.ui.components.buildUiIndex
import com.bestiapop.android.ui.components.findTracksDownloadProgress
import com.bestiapop.android.ui.components.isCurrentPlaying
import com.bestiapop.android.ui.components.rememberReorderListState
import com.bestiapop.android.ui.components.rememberSongQueueActions
import com.bestiapop.android.ui.components.reorderListContainer
import com.bestiapop.android.ui.screens.library.SongActionDialogsController
import com.bestiapop.android.ui.screens.library.rememberSongActionDialogs
import com.bestiapop.android.ui.state.PlaylistDetailNav
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
fun PlaylistsScreen(
    viewModel: MusicPlayerViewModel,
    searchQuery: String = "",
    listState: LazyListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() },
    onAddSongsRequest: (Playlist) -> Unit = {},
) {
    val playlists by viewModel.playlists.collectAsStateWithLifecycle(initialValue = emptyList())
    val visiblePlaylists =
        remember(playlists, searchQuery) {
            if (searchQuery.isBlank()) {
                playlists
            } else {
                val normalizedQuery = TrackMatchKeys.normalize(searchQuery.trim())
                playlists.filter {
                    TrackMatchKeys.matchesQuery(it.name, normalizedQuery)
                }
            }
        }
    val navigation by viewModel.navigation.collectAsStateWithLifecycle()
    val playlistDetail = navigation.playlistDetail

    var showCreateDialog by remember { mutableStateOf(false) }
    var playlistToDelete by remember { mutableStateOf<Playlist?>(null) }
    var playlistToEdit by remember { mutableStateOf<Playlist?>(null) }

    val songActions = rememberSongQueueActions(viewModel)
    val songDialogs = rememberSongActionDialogs(viewModel = viewModel, playlists = playlists)

    val selectedPlaylistId = (playlistDetail as? PlaylistDetailNav.Local)?.id

    val hasNestedBack = selectedPlaylistId != null
    BackHandler(enabled = hasNestedBack) {
        viewModel.closePlaylistDetail()
    }

    val gestureSettings by viewModel.submenuGestureSettings.collectAsStateWithLifecycle()

    val playlistActions =
        remember(viewModel) {
            PlaylistHeaderActions(
                onPlay = {
                    viewModel.playPlaylist(it.id, startShuffled = false)
                },
                onShuffle = {
                    viewModel.playPlaylist(it.id, startShuffled = true)
                },
                onOpen = {
                    viewModel.openLocalPlaylist(it.id)
                },
                onEdit = { playlistToEdit = it },
                onDelete = { playlistToDelete = it },
                onPlayNext = {
                    viewModel.playPlaylistNext(it.id)
                },
                onAddToQueue = {
                    viewModel.enqueuePlaylist(it.id)
                },
            )
        }

    CompositionLocalProvider(LocalSubmenuGestureSettings provides gestureSettings) {
        Box(modifier = Modifier.fillMaxSize()) {
            // Same pattern as LibraryScreen: FAB overlays content. Scaffold FAB slot would add
            // bottom content padding (~72dp) on top of MainScreen's bottomChromePadding → gap bar.
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(top = 16.dp),
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    item(key = "mis-playlists-header") {
                        Text(
                            text = "Mis Playlists",
                            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }

                    if (visiblePlaylists.isEmpty()) {
                        item(key = "local-empty") {
                            EmptyListHint(
                                text =
                                    if (searchQuery.isBlank()) {
                                        "No tenés playlists creadas"
                                    } else {
                                        "No se encontraron playlists"
                                    },
                                subtitle =
                                    if (searchQuery.isBlank()) {
                                        "Creá tu primera lista personalizada."
                                    } else {
                                        "Probá con otro término de búsqueda."
                                    },
                                icon = Icons.AutoMirrored.Filled.QueueMusic,
                                iconSize = 64.dp,
                                actionLabel = if (searchQuery.isBlank()) "Crear playlist" else null,
                                onAction = { showCreateDialog = true },
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 32.dp),
                            )
                        }
                    } else {
                        items(visiblePlaylists, key = { it.id }) { playlist ->
                            PlaylistHeader(
                                playlist = playlist,
                                actions = playlistActions,
                            )
                        }
                    }
                }
            }

            if (selectedPlaylistId == null) {
                FloatingActionButton(
                    onClick = { showCreateDialog = true },
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(16.dp),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ) {
                    Icon(imageVector = Icons.Default.Add, contentDescription = "Crear Playlist")
                }
            }

            // Selected local Playlist Detail View Screen
            if (selectedPlaylistId != null) {
                val playlistId = selectedPlaylistId!!
                val detailsState by viewModel.getPlaylistDetailsFlow(playlistId).collectAsStateWithLifecycle(initialValue = null)

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    detailsState?.let { pair ->
                        val playlist = pair.first
                        val songsInPlaylist = pair.second
                        val pendingTracks by viewModel
                            .getPlaylistPendingTracksFlow(playlistId)
                            .collectAsStateWithLifecycle(initialValue = emptyList())
                        SubmenuSwipeBox(
                            settings = gestureSettings,
                            onSwipeRight = { viewModel.closePlaylistDetail() },
                            canSwipeBack = true,
                        ) {
                            PlaylistDetailScreen(
                                playlist = playlist,
                                songs = songsInPlaylist,
                                pendingTracks = pendingTracks,
                                onBack = { viewModel.closePlaylistDetail() },
                                viewModel = viewModel,
                                onAddSongsRequest = { onAddSongsRequest(it) },
                                onDeletePlaylist = { playlistToDelete = playlist },
                                onDownloadPending = { viewModel.downloadPlaylistPendingTracks(playlistId) },
                                dialogs = songDialogs,
                            )
                        }
                    } ?: Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }
            }

            // Create Playlist Dialog
            if (showCreateDialog) {
                PlaylistFormDialog(
                    title = PlaylistMessages.newPlaylist,
                    initialName = "",
                    initialDescription = "",
                    initialCoverUri = null,
                    confirmText = "Crear",
                    confirmAndOpenText = PlaylistMessages.createAndOpen,
                    onDismiss = { showCreateDialog = false },
                    onSave = { name, desc, coverUri ->
                        viewModel.createPlaylist(name, desc, coverUri)
                        showCreateDialog = false
                    },
                    onSaveAndOpen = { name, desc, coverUri ->
                        viewModel.createPlaylist(name, desc, coverUri) { newId ->
                            viewModel.openLocalPlaylist(newId)
                        }
                        showCreateDialog = false
                    },
                )
            }

            // Edit Playlist Dialog from List
            if (playlistToEdit != null) {
                val target = playlistToEdit!!
                PlaylistFormDialog(
                    title = PlaylistMessages.editPlaylist,
                    initialName = target.name,
                    initialDescription = target.description ?: "",
                    initialCoverUri = target.coverUri,
                    confirmText = "Guardar",
                    onDismiss = { playlistToEdit = null },
                    onSave = { newName, newDesc, newCoverUri ->
                        viewModel.updatePlaylist(target.id, newName, newDesc, newCoverUri)
                        playlistToEdit = null
                    },
                )
            }

            // Delete Playlist Confirmation Dialog
            if (playlistToDelete != null) {
                val target = playlistToDelete!!
                AlertDialog(
                    onDismissRequest = { playlistToDelete = null },
                    title = { Text(PlaylistMessages.deletePlaylist, fontWeight = FontWeight.Bold) },
                    text = { Text(PlaylistMessages.deletePlaylistConfirm(target.name)) },
                    confirmButton = {
                        Button(
                            onClick = {
                                viewModel.deletePlaylist(target.id)
                                playlistToDelete = null
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        ) {
                            SingleLineText("Eliminar")
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { playlistToDelete = null }) {
                            SingleLineText("Cancelar")
                        }
                    },
                )
            }
        }
    }
}

private data class DisplayPlaylistTrack(
    val entryId: String,
    val song: Song,
)

private sealed interface DisplayPlaylistItem {
    val position: Int

    data class Local(
        override val position: Int,
        val localIndex: Int,
        val item: DisplayPlaylistTrack,
    ) : DisplayPlaylistItem

    data class Pending(
        override val position: Int,
        val pending: PlaylistPendingTrack,
    ) : DisplayPlaylistItem
}

/**
 * Level 2: Playlist detail screen accepting bundled dialog actions.
 */
@Composable
private fun PlaylistDetailScreen(
    playlist: Playlist,
    songs: List<Song>,
    pendingTracks: List<PlaylistPendingTrack>,
    onBack: () -> Unit,
    viewModel: MusicPlayerViewModel,
    onAddSongsRequest: (Playlist) -> Unit,
    onDeletePlaylist: () -> Unit,
    onDownloadPending: () -> Unit,
    dialogs: SongActionDialogsController,
) = PlaylistDetailScreen(
    playlist = playlist,
    songs = songs,
    pendingTracks = pendingTracks,
    onBack = onBack,
    viewModel = viewModel,
    onAddSongsRequest = onAddSongsRequest,
    onDeletePlaylist = onDeletePlaylist,
    onDownloadPending = onDownloadPending,
    onEditLyrics = dialogs.onEditLyrics,
    onAddToPlaylist = dialogs.onAddToPlaylist,
    onEditMetadata = dialogs.onEdit,
    onIdentify = dialogs.onIdentify,
)

/**
 * Level 1: Playlist detail screen with individual primitive callbacks.
 */
@Composable
private fun PlaylistDetailScreen(
    playlist: Playlist,
    songs: List<Song>,
    pendingTracks: List<PlaylistPendingTrack>,
    onBack: () -> Unit,
    viewModel: MusicPlayerViewModel,
    onAddSongsRequest: (Playlist) -> Unit,
    onDeletePlaylist: () -> Unit,
    onDownloadPending: () -> Unit,
    onEditLyrics: (Song) -> Unit,
    onAddToPlaylist: ((Song) -> Unit)? = null,
    onEditMetadata: ((Song) -> Unit)? = null,
    onIdentify: ((Song) -> Unit)? = null,
) {
    var showEditDialog by remember { mutableStateOf(false) }
    var isReorderMode by remember { mutableStateOf(false) }
    var localSongs by remember {
        mutableStateOf(songs.mapIndexed { idx, s -> DisplayPlaylistTrack("${s.id}_$idx", s) })
    }

    LaunchedEffect(songs) {
        if (localSongs.map { it.song } != songs) {
            localSongs = songs.mapIndexed { idx, s -> DisplayPlaylistTrack("${s.id}_$idx", s) }
        }
    }

    BackHandler(enabled = isReorderMode) {
        isReorderMode = false
    }

    val onReorder: (Int, Int) -> Unit = { from, to ->
        if (from in localSongs.indices && to in localSongs.indices && from != to) {
            val updated = localSongs.toMutableList()
            val moved = updated.removeAt(from)
            updated.add(to, moved)
            localSongs = updated
            viewModel.reorderPlaylistSongs(playlist.id, updated.map { it.song.id })
        }
    }

    val displayItems =
        remember(localSongs, pendingTracks, isReorderMode) {
            if (isReorderMode || pendingTracks.isEmpty()) {
                localSongs.mapIndexed { idx, it -> DisplayPlaylistItem.Local(idx, idx, it) }
            } else if (localSongs.isEmpty()) {
                pendingTracks.sortedBy { it.position }.map { DisplayPlaylistItem.Pending(it.position, it) }
            } else {
                val pendingQueue = ArrayDeque(pendingTracks.sortedBy { it.position })
                val localQueue = ArrayDeque(localSongs.mapIndexed { idx, it -> idx to it })
                val result = ArrayList<DisplayPlaylistItem>(localSongs.size + pendingTracks.size)
                var pos = 0
                while (pendingQueue.isNotEmpty() || localQueue.isNotEmpty()) {
                    val nextPending = pendingQueue.firstOrNull()
                    if (nextPending != null && (localQueue.isEmpty() || nextPending.position <= pos)) {
                        result.add(DisplayPlaylistItem.Pending(pos, pendingQueue.removeFirst()))
                    } else if (localQueue.isNotEmpty()) {
                        val (localIdx, item) = localQueue.removeFirst()
                        result.add(DisplayPlaylistItem.Local(pos, localIdx, item))
                    }
                    pos++
                }
                result
            }
        }

    val allPlayables =
        remember(displayItems) {
            displayItems.map { entry ->
                when (entry) {
                    is DisplayPlaylistItem.Local -> {
                        val song = entry.item.song
                        song.toPlayableItem(artworkUri = viewModel.resolveAlbumArtwork(song))
                    }

                    is DisplayPlaylistItem.Pending -> {
                        val local = viewModel.findLocalSongFor(entry.pending.identity)
                        entry.pending.toPlayableItem(local)
                    }
                }
            }
        }
    val totalCount = localSongs.size + pendingTracks.size
    val gestureSettings by viewModel.submenuGestureSettings.collectAsStateWithLifecycle()
    val songActions = rememberSongQueueActions(viewModel)
    val playlistSongActions =
        remember(songActions, onAddToPlaylist, onEditMetadata, onIdentify, onEditLyrics, playlist.id) {
            SongItemActions.from(
                queueActions = songActions,
                onAddToPlaylist = onAddToPlaylist,
                onEditMetadata = onEditMetadata,
                onEditLyrics = onEditLyrics,
                onIdentify = onIdentify,
                onDelete = { viewModel.removeSongFromPlaylist(playlist.id, it.id) },
                deleteLabel = PlaylistMessages.removeFromPlaylist,
            )
        }
    val currentSong by viewModel.currentSong.collectAsStateWithLifecycle()
    val currentItem by viewModel.currentItem.collectAsStateWithLifecycle()
    val detailListState = rememberSaveable(playlist.id, saver = LazyListState.Saver) { LazyListState() }

    LaunchedEffect(playlist.id) {
        viewModel.enrichPlaylistPendingArtworks(playlist.id)
    }

    CompositionLocalProvider(LocalSubmenuGestureSettings provides gestureSettings) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
            ) {
                ScreenBackHeader(
                    title = playlist.name,
                    onBack = {
                        if (isReorderMode) {
                            isReorderMode = false
                        } else {
                            onBack()
                        }
                    },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    if (localSongs.size > 1) {
                        IconButton(onClick = { isReorderMode = !isReorderMode }) {
                            Icon(
                                imageVector = if (isReorderMode) Icons.Default.Check else Icons.Default.SwapVert,
                                contentDescription = if (isReorderMode) "Listo" else "Mover canciones",
                                tint = if (isReorderMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    IconButton(onClick = { showEditDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "Editar playlist",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(
                        onClick = onDeletePlaylist,
                        modifier = Modifier.testTag("playlist-detail-delete"),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Eliminar playlist",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                val activeDownloads by viewModel.activeDownloads.collectAsStateWithLifecycle()
                val downloadIndex = remember(activeDownloads) { activeDownloads.buildUiIndex() }
                val remoteSongs = remember(localSongs) { localSongs.map { it.song }.filter { it.isRemote } }
                val hasUndownloaded = remoteSongs.isNotEmpty() || pendingTracks.isNotEmpty()
                val undownloadedMetas: List<TrackMeta> =
                    remember(remoteSongs, pendingTracks) {
                        remoteSongs + pendingTracks
                    }
                val undownloadedMatchKeys: Set<String> =
                    remember(undownloadedMetas) {
                        undownloadedMetas.candidateMatchKeys()
                    }
                val playlistDownloadProgress =
                    remember(activeDownloads, undownloadedMatchKeys) {
                        activeDownloads.findTracksDownloadProgress(undownloadedMatchKeys)
                    }
                val onDownloadAllAction: () -> Unit = {
                    if (pendingTracks.isNotEmpty()) {
                        onDownloadPending()
                    }
                    remoteSongs.forEach { viewModel.downloadSong(it) }
                }

                val metadataLabel =
                    if (pendingTracks.isEmpty()) {
                        "${localSongs.size} canciones"
                    } else {
                        DownloadMessages.playlistCounts(localSongs.size, pendingTracks.size)
                    }

                val reorderListState = rememberReorderListState(detailListState)
                CompositionLocalProvider(LocalReorderListState provides reorderListState) {
                    LazyColumn(
                        state = detailListState,
                        modifier = Modifier.fillMaxSize().reorderListContainer(reorderListState),
                        contentPadding = PaddingValues(bottom = 96.dp),
                    ) {
                        item(key = "playlist-hero-header") {
                            CollectionDetailHero(
                                title = playlist.name,
                                subtitle = playlist.description,
                                metadata = metadataLabel,
                                artworkUri = playlist.coverUri,
                                fallbackIcon = Icons.AutoMirrored.Filled.QueueMusic,
                                artworkCornerRadius = 14.dp,
                                playEnabled = allPlayables.isNotEmpty(),
                                shuffleEnabled = allPlayables.isNotEmpty(),
                                onPlay = {
                                    if (allPlayables.isNotEmpty()) viewModel.playPlaylist(playlist.id, startShuffled = false)
                                },
                                onShuffle = {
                                    if (allPlayables.isNotEmpty()) viewModel.playPlaylist(playlist.id, startShuffled = true)
                                },
                                actionButtons = {
                                    FilledTonalButton(
                                        onClick = { onAddSongsRequest(playlist) },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Icon(imageVector = Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Añadir", maxLines = 1, softWrap = false)
                                    }
                                    if (hasUndownloaded) {
                                        Spacer(modifier = Modifier.width(8.dp))
                                        AlbumDownloadStateButton(
                                            progress = playlistDownloadProgress,
                                            onDownload = onDownloadAllAction,
                                        )
                                    }
                                },
                                bannerContent =
                                    if (hasUndownloaded) {
                                        {
                                            DownloadMissingTracksButton(
                                                onClick = onDownloadAllAction,
                                                count = undownloadedMetas.size,
                                                modifier = Modifier.fillMaxWidth(),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                            )
                        }

                        if (totalCount == 0) {
                            item(key = "playlist-empty-state") {
                                Box(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 48.dp, horizontal = 16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = PlaylistMessages.emptyPlaylist,
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                        )
                                        Spacer(modifier = Modifier.height(8.dp))
                                        OutlinedButton(onClick = { onAddSongsRequest(playlist) }) {
                                            Icon(imageVector = Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null)
                                            Spacer(modifier = Modifier.width(6.dp))
                                            SingleLineText("Añadir canciones ahora")
                                        }
                                    }
                                }
                            }
                        } else {
                            itemsIndexed(
                                items = displayItems,
                                key = { _, entry ->
                                    when (entry) {
                                        is DisplayPlaylistItem.Local -> entry.item.entryId
                                        is DisplayPlaylistItem.Pending -> "pending-${entry.pending.id}"
                                    }
                                },
                                contentType = { _, entry ->
                                    when (entry) {
                                        is DisplayPlaylistItem.Local -> "song"
                                        is DisplayPlaylistItem.Pending -> "pending"
                                    }
                                },
                            ) { visualIndex, entry ->
                                when (entry) {
                                    is DisplayPlaylistItem.Local -> {
                                        val song = entry.item.song
                                        SongListItem(
                                            song = song,
                                            actions = playlistSongActions,
                                            artworkUri = viewModel.resolveAlbumArtwork(song),
                                            isCurrentPlaying = isCurrentPlaying(currentItem ?: currentSong?.toPlayableItem(), song),
                                            isReorderMode = isReorderMode,
                                            index = entry.localIndex,
                                            reorderCount = localSongs.size,
                                            onReorder = onReorder,
                                            onClick = { viewModel.playPlayableCollection(allPlayables, startIndex = visualIndex) },
                                        )
                                    }

                                    is DisplayPlaylistItem.Pending -> {
                                        val pending = entry.pending
                                        PlaylistPendingTrackItem(
                                            pending = pending,
                                            download = downloadIndex[pending],
                                            highlighted =
                                                isCurrentPlaying(
                                                    currentItem ?: currentSong?.toPlayableItem(),
                                                    pending.artist,
                                                    pending.title,
                                                ),
                                            onClick = {
                                                viewModel.playPlayableCollection(allPlayables, startIndex = visualIndex)
                                            },
                                            onDownload = {
                                                val playable = pending.toPlayableItem()
                                                if (playable is PlayableItem.Remote) {
                                                    viewModel.downloadRemoteItem(playable)
                                                }
                                            },
                                            onSwipeAction = {
                                                viewModel.executeSubmenuActionForPlayables(
                                                    gestureSettings.swipeLeftAction,
                                                    listOf(pending.toPlayableItem()),
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Edit Playlist Dialog
            if (showEditDialog) {
                PlaylistFormDialog(
                    title = "Editar Playlist",
                    initialName = playlist.name,
                    initialDescription = playlist.description ?: "",
                    initialCoverUri = playlist.coverUri,
                    confirmText = "Guardar",
                    onDismiss = { showEditDialog = false },
                    onSave = { newName, newDesc, newCoverUri ->
                        viewModel.updatePlaylist(playlist.id, newName, newDesc, newCoverUri)
                        showEditDialog = false
                    },
                )
            }
        }
    }
}

@Composable
private fun PlaylistPendingTrackItem(
    pending: PlaylistPendingTrack,
    download: ActiveDownload? = null,
    highlighted: Boolean = false,
    onClick: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    swipeAction: SubmenuSwipeAction = LocalSubmenuGestureSettings.current.swipeLeftAction,
    onSwipeAction: (() -> Unit)? = null,
) {
    RemoteTrackPlaceholderRow(
        title = pending.title,
        artist = pending.artist,
        badge = DownloadMessages.pendingDownloadBadge,
        leadingIcon = Icons.Default.Download,
        highlighted = highlighted,
        artworkUri = pending.artworkUri,
        onClick = onClick,
        onDownload = onDownload,
        download = download,
        swipeAction = swipeAction,
        onSwipeAction = onSwipeAction,
    )
}
