package com.bestiapop.android.ui.screens.discover

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.BookmarkAdded
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.ui.components.ActiveAlbumDownloadProgress
import com.bestiapop.android.ui.components.AlbumDetailActions
import com.bestiapop.android.ui.components.AlbumDetailLayout
import com.bestiapop.android.ui.components.AlbumDownloadStateButton
import com.bestiapop.android.ui.components.CollectionDetailHero
import com.bestiapop.android.ui.components.DownloadMissingTracksButton
import com.bestiapop.android.ui.components.ScreenBackHeader
import com.bestiapop.android.ui.components.buildUiIndex
import com.bestiapop.android.ui.components.isCurrentPlaying
import com.bestiapop.android.ui.state.CatalogCollectionKind
import com.bestiapop.android.ui.state.ItemLibraryStatus

/**
 * Level 2: Shared stack frame bundling user interaction callbacks for collection detail views.
 */
@Immutable
data class DiscoverCollectionActions(
    val onBack: () -> Unit,
    val onPlayAll: () -> Unit,
    val onShuffle: () -> Unit,
    val onSaveAlbum: () -> Unit,
    val onDownloadAll: () -> Unit,
    val onPlayCandidate: (CatalogTrackCandidate) -> Unit,
    val onDownloadCandidate: (CatalogTrackCandidate) -> Unit,
    val onSelectArtist: (String) -> Unit = {},
    val onOpenSavedPlaylist: (() -> Unit)? = null,
    val isPlaylistSaved: Boolean = false,
    val albumDownloadProgress: ActiveAlbumDownloadProgress = ActiveAlbumDownloadProgress(),
)

/** Level 2: Collection drill-down view using bundled [DiscoverCollectionActions]. */
@Composable
fun DiscoverCollectionDetailView(
    title: String,
    kind: CatalogCollectionKind,
    coverUrl: String?,
    candidates: List<CatalogTrackCandidate>,
    isLoading: Boolean,
    albumStatus: ItemLibraryStatus = ItemLibraryStatus.NOT_IN_LIBRARY,
    currentItem: PlayableItem? = null,
    actions: DiscoverCollectionActions,
    artist: String? = null,
    modifier: Modifier = Modifier,
) {
    DiscoverCollectionDetailView(
        title = title,
        kind = kind,
        coverUrl = coverUrl,
        candidates = candidates,
        isLoading = isLoading,
        albumStatus = albumStatus,
        albumDownloadProgress = actions.albumDownloadProgress,
        currentItem = currentItem,
        onBack = actions.onBack,
        onPlayAll = actions.onPlayAll,
        onShuffle = actions.onShuffle,
        onSaveAlbum = actions.onSaveAlbum,
        onDownloadAll = actions.onDownloadAll,
        onPlayCandidate = actions.onPlayCandidate,
        onDownloadCandidate = actions.onDownloadCandidate,
        onSelectArtist = actions.onSelectArtist,
        onOpenSavedPlaylist = actions.onOpenSavedPlaylist,
        isPlaylistSaved = actions.isPlaylistSaved,
        artist = artist,
        modifier = modifier,
    )
}

/** Level 1: Collection drill-down view with individual callbacks (continuous granularity). */
@Composable
fun DiscoverCollectionDetailView(
    title: String,
    kind: CatalogCollectionKind,
    coverUrl: String?,
    candidates: List<CatalogTrackCandidate>,
    isLoading: Boolean,
    onBack: () -> Unit,
    onPlayAll: () -> Unit,
    onShuffle: () -> Unit,
    onSaveAlbum: () -> Unit,
    onDownloadAll: () -> Unit,
    onPlayCandidate: (CatalogTrackCandidate) -> Unit,
    onDownloadCandidate: (CatalogTrackCandidate) -> Unit,
    onSelectArtist: (String) -> Unit = {},
    onOpenSavedPlaylist: (() -> Unit)? = null,
    isPlaylistSaved: Boolean = false,
    albumStatus: ItemLibraryStatus = ItemLibraryStatus.NOT_IN_LIBRARY,
    albumDownloadProgress: ActiveAlbumDownloadProgress = ActiveAlbumDownloadProgress(),
    currentItem: PlayableItem? = null,
    artist: String? = null,
    modifier: Modifier = Modifier,
) {
    if (kind == CatalogCollectionKind.ALBUM) {
        val discoverContext = LocalDiscoverContext.current
        val albumActions =
            remember(
                onBack,
                onPlayAll,
                onShuffle,
                onPlayCandidate,
                onDownloadCandidate,
                onDownloadAll,
                onSaveAlbum,
                onSelectArtist,
                albumDownloadProgress,
                albumStatus,
                discoverContext,
            ) {
                AlbumDetailActions(
                    onBack = onBack,
                    onPlayAll = onPlayAll,
                    onShuffleAll = onShuffle,
                    onPlayCandidate = onPlayCandidate,
                    onDownloadCandidate = onDownloadCandidate,
                    onDownloadAll = onDownloadAll,
                    onSaveAlbum = onSaveAlbum,
                    onSelectArtist = onSelectArtist,
                    albumDownloadProgress = albumDownloadProgress,
                    albumStatus = albumStatus,
                    getTrackStatus = { discoverContext.getTrackStatus(it.identity) },
                )
            }

        AlbumDetailLayout(
            title = title,
            actions = albumActions,
            artist =
                candidates
                    .firstOrNull()
                    ?.artist
                    .orEmpty()
                    .takeIf { it.isNotBlank() }
                    ?: artist?.takeIf { it.isNotBlank() },
            artworkUri = coverUrl,
            catalogCandidates = candidates,
            currentItem = currentItem,
            activeDownloads = discoverContext.activeDownloads,
            isLoading = isLoading,
            modifier = modifier,
        )
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        ScreenBackHeader(
            title = title,
            onBack = onBack,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        )

        if (isLoading) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            return
        }

        val discoverContext = LocalDiscoverContext.current
        val activeDownloads = discoverContext.activeDownloads
        val downloadIndex =
            if (!discoverContext.activeDownloadsIndex.isEmpty) {
                discoverContext.activeDownloadsIndex
            } else {
                remember(activeDownloads) { activeDownloads.buildUiIndex() }
            }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 96.dp),
        ) {
            item(key = "collection-hero-header") {
                val subtitleText =
                    if (kind == CatalogCollectionKind.PLAYLIST) {
                        artist?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                val fallback =
                    when (kind) {
                        CatalogCollectionKind.PLAYLIST -> Icons.AutoMirrored.Filled.QueueMusic
                        CatalogCollectionKind.GENRE -> Icons.Default.Album
                        else -> Icons.Default.MusicNote
                    }
                val canDownload = albumStatus != ItemLibraryStatus.DOWNLOADED && candidates.isNotEmpty()
                CollectionDetailHero(
                    title = title,
                    subtitle = subtitleText,
                    metadata = "${candidates.size} canciones",
                    artworkUri = coverUrl,
                    fallbackIcon = fallback,
                    onSubtitleClick = null,
                    onPlay = onPlayAll,
                    onShuffle = onShuffle,
                    playEnabled = candidates.isNotEmpty(),
                    shuffleEnabled = candidates.isNotEmpty(),
                    actionButtons = {
                        if (canDownload) {
                            AlbumDownloadStateButton(
                                progress = albumDownloadProgress,
                                onDownload = onDownloadAll,
                            )
                        }
                    },
                    bannerContent =
                        if (kind == CatalogCollectionKind.PLAYLIST && candidates.isNotEmpty()) {
                            {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            if (isPlaylistSaved && onOpenSavedPlaylist != null) {
                                                onOpenSavedPlaylist()
                                            } else {
                                                onSaveAlbum()
                                            }
                                        },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            imageVector =
                                                if (isPlaylistSaved) {
                                                    Icons.Default.BookmarkAdded
                                                } else {
                                                    Icons.AutoMirrored.Filled.PlaylistAdd
                                                },
                                            contentDescription = null,
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = if (isPlaylistSaved) "En biblioteca" else "Guardar",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (canDownload) {
                                        DownloadMissingTracksButton(
                                            onClick = onDownloadAll,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        } else {
                            null
                        },
                )
            }

            itemsIndexed(
                items = candidates,
                key = { index, it -> "candidate-${it.trackNumber}-${it.identity.artist}-${it.identity.title}-$index" },
                contentType = { _, _ -> "candidate-track-item" },
            ) { _, candidate ->
                val activeDownload = downloadIndex[candidate]
                val isPlaying = isCurrentPlaying(currentItem, candidate.identity.artist, candidate.identity.title)
                Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                    DiscoverTrackListItem(
                        track = candidate,
                        onPlay = { onPlayCandidate(candidate) },
                        onDownload = { onDownloadCandidate(candidate) },
                        activeDownload = activeDownload,
                        highlighted = isPlaying,
                        leading = {
                            val num = candidate.trackNumber.takeIf { it > 0 }
                            if (num != null) {
                                Text(
                                    text = "$num",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(28.dp),
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}
