package com.bestiapop.android.ui.screens.home

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestiapop.android.data.model.ActiveDownload
import com.bestiapop.android.data.model.Album
import com.bestiapop.android.data.model.Artist
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.CatalogPlaylist
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.domain.util.filterNotMatchingAlbums
import com.bestiapop.android.domain.util.filterNotMatchingSongs
import com.bestiapop.android.ui.components.ArtworkThumbnail
import com.bestiapop.android.ui.components.SongItemActions
import com.bestiapop.android.ui.components.SongListItem
import com.bestiapop.android.ui.components.buildUiIndex
import com.bestiapop.android.ui.screens.discover.DiscoverTrackListItem

@Composable
fun UnifiedSearchSection(
    searchQuery: String,
    localSongs: List<Song>,
    catalogTracks: List<OnlineCatalogTrack>,
    catalogAlbums: List<CatalogAlbum>,
    isSearchingOnline: Boolean,
    currentSongUri: String?,
    songItemActions: SongItemActions,
    onPlayLocalSong: (Song) -> Unit,
    onPlayCatalogTrack: (OnlineCatalogTrack) -> Unit,
    onDownloadCatalogTrack: (OnlineCatalogTrack) -> Unit,
    onSelectCatalogAlbum: (CatalogAlbum) -> Unit,
    onSearchMoreOnline: () -> Unit,
    activeDownloads: List<ActiveDownload>,
    canLoadMoreOnline: Boolean,
    isLoadingMoreOnline: Boolean,
    modifier: Modifier = Modifier,
    localAlbums: List<Album> = emptyList(),
    localPlaylists: List<Playlist> = emptyList(),
    artists: List<Artist> = emptyList(),
    catalogPlaylists: List<CatalogPlaylist> = emptyList(),
    isSongInLibrary: ((TrackMeta) -> Boolean)? = null,
    isAlbumInLibrary: ((artist: String, title: String) -> Boolean)? = null,
    onSelectLocalAlbum: (Album) -> Unit = {},
    onSelectLocalPlaylist: (Playlist) -> Unit = {},
    onSelectArtist: (Artist) -> Unit = {},
    onSelectCatalogPlaylist: (CatalogPlaylist) -> Unit = {},
    onEnqueueCatalogTrack: (OnlineCatalogTrack) -> Unit = {},
    lazyListState: LazyListState = rememberLazyListState(),
) {
    val deduplicatedCatalogTracks =
        remember(catalogTracks, isSongInLibrary) {
            val predicate = isSongInLibrary
            if (predicate != null) {
                catalogTracks.filterNotMatchingSongs(predicate)
            } else {
                catalogTracks
            }
        }

    val deduplicatedCatalogAlbums =
        remember(catalogAlbums, isAlbumInLibrary) {
            val predicate = isAlbumInLibrary
            if (predicate != null) {
                catalogAlbums.filterNot { predicate(it.artist, it.title) }
            } else {
                catalogAlbums
            }
        }

    var isArtistsExpanded by rememberSaveable { mutableStateOf(true) }
    var isLocalExpanded by rememberSaveable { mutableStateOf(true) }
    var isStreamingExpanded by rememberSaveable { mutableStateOf(true) }
    var showAllLocalSongs by rememberSaveable(searchQuery) { mutableStateOf(false) }

    val downloadIndex = remember(activeDownloads) { activeDownloads.buildUiIndex() }

    LazyColumn(
        state = lazyListState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 80.dp),
    ) {
        // --- 1. ARTISTAS (ENTIDAD GLOBAL MÁS ALLÁ DE LOCAL O STREAMING) ---
        if (artists.isNotEmpty()) {
            item {
                SearchSectionHeader(
                    title = "Artistas",
                    icon = Icons.Default.Person,
                    count = artists.size,
                    isExpanded = isArtistsExpanded,
                    onToggleExpand = { isArtistsExpanded = !isArtistsExpanded },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }

            if (isArtistsExpanded) {
                item {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    ) {
                        itemsIndexed(
                            artists,
                            key = { index, artist -> "search-artist-${artist.name}-$index" },
                        ) { _, artist ->
                            SearchArtistMiniCard(
                                artist = artist,
                                onClick = { onSelectArtist(artist) },
                            )
                        }
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(if (isArtistsExpanded) 12.dp else 4.dp))
            }
        }

        // --- 2. LOCAL RESULTS ---
        val localCount = localSongs.size + localAlbums.size + localPlaylists.size
        item {
            SearchSectionHeader(
                title = "En tu dispositivo",
                icon = Icons.Default.Smartphone,
                count = localCount,
                isExpanded = isLocalExpanded,
                onToggleExpand = { isLocalExpanded = !isLocalExpanded },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        if (isLocalExpanded) {
            if (localPlaylists.isNotEmpty()) {
                item {
                    Text(
                        text = "Playlists en tu dispositivo",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    ) {
                        items(localPlaylists, key = { "local-playlist-${it.id}" }) { playlist ->
                            SearchPlaylistMiniCard(
                                playlist = playlist,
                                onClick = { onSelectLocalPlaylist(playlist) },
                            )
                        }
                    }
                }
            }

            if (localAlbums.isNotEmpty()) {
                item {
                    Text(
                        text = "Álbumes en tu dispositivo",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    ) {
                        items(localAlbums, key = { "local-album-${it.groupingKey.ifBlank { it.name }}" }) { album ->
                            SearchAlbumMiniCard(
                                album = album,
                                onClick = { onSelectLocalAlbum(album) },
                            )
                        }
                    }
                }
            }

            if (localSongs.isEmpty() && localAlbums.isEmpty() && localPlaylists.isEmpty()) {
                item {
                    val emptyMessage =
                        if (searchQuery.isBlank()) {
                            "Escribe para buscar canciones, álbumes o artistas"
                        } else {
                            "Sin resultados locales que coincidan con \"$searchQuery\""
                        }
                    Text(
                        text = emptyMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            } else if (localSongs.isNotEmpty()) {
                val displayedSongs = if (showAllLocalSongs) localSongs else localSongs.take(20)
                items(
                    items = displayedSongs,
                    key = { "local-search-${it.id}" },
                ) { song ->
                    SongListItem(
                        song = song,
                        actions = songItemActions,
                        isCurrentPlaying = currentSongUri == song.uriString,
                        onClick = { onPlayLocalSong(song) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (localSongs.size > 20) {
                    item {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            OutlinedButton(
                                onClick = { showAllLocalSongs = !showAllLocalSongs },
                            ) {
                                Text(
                                    text =
                                        if (showAllLocalSongs) {
                                            "Mostrar menos"
                                        } else {
                                            "Ver todas las ${localSongs.size} canciones locales"
                                        },
                                )
                            }
                        }
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(if (isLocalExpanded) 16.dp else 8.dp))
        }

        // --- 2. STREAMING SUGGESTIONS ---
        val streamingCount = deduplicatedCatalogTracks.size + deduplicatedCatalogAlbums.size + catalogPlaylists.size
        item {
            SearchSectionHeader(
                title = "En streaming (Sugerencias)",
                icon = Icons.Default.Cloud,
                count = streamingCount,
                isExpanded = isStreamingExpanded,
                onToggleExpand = { isStreamingExpanded = !isStreamingExpanded },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        if (isStreamingExpanded) {
            if (isSearchingOnline && deduplicatedCatalogTracks.isEmpty() && deduplicatedCatalogAlbums.isEmpty() &&
                catalogPlaylists.isEmpty()
            ) {
                item {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(
                                text = "Buscando sugerencias en catálogo online…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else if (deduplicatedCatalogTracks.isEmpty() && deduplicatedCatalogAlbums.isEmpty() && catalogPlaylists.isEmpty()) {
                item {
                    val message =
                        when {
                            isSearchingOnline -> {
                                "Buscando…"
                            }

                            catalogTracks.isNotEmpty() || catalogAlbums.isNotEmpty() || catalogPlaylists.isNotEmpty() -> {
                                "Las sugerencias encontradas ya están en tu dispositivo"
                            }

                            searchQuery.isBlank() -> {
                                "Las sugerencias de streaming aparecerán aquí"
                            }

                            else -> {
                                "Sin resultados en streaming"
                            }
                        }
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
            } else {
                if (catalogPlaylists.isNotEmpty()) {
                    item {
                        Text(
                            text = "Playlists en streaming",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        ) {
                            itemsIndexed(
                                catalogPlaylists,
                                key = { index, playlist -> "stream-playlist-${playlist.id}-$index" },
                            ) { _, playlist ->
                                SearchPlaylistMiniCard(
                                    playlist = playlist,
                                    onClick = { onSelectCatalogPlaylist(playlist) },
                                )
                            }
                        }
                    }
                }

                if (deduplicatedCatalogAlbums.isNotEmpty()) {
                    item {
                        Text(
                            text = "Álbumes en streaming",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        ) {
                            itemsIndexed(
                                deduplicatedCatalogAlbums,
                                key = { index, album -> "album-${album.id}-$index" },
                            ) { _, album ->
                                SearchAlbumMiniCard(
                                    album = album,
                                    onClick = { onSelectCatalogAlbum(album) },
                                )
                            }
                        }
                    }
                }

                itemsIndexed(
                    items = deduplicatedCatalogTracks,
                    key = { index, track -> "stream-search-${track.id}-$index" },
                ) { _, track ->
                    val activeDownload = downloadIndex[track]
                    DiscoverTrackListItem(
                        track = track,
                        onPlay = { onPlayCatalogTrack(track) },
                        onEnqueue = { onEnqueueCatalogTrack(track) },
                        onDownload = { onDownloadCatalogTrack(track) },
                        activeDownload = activeDownload,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }

            if (canLoadMoreOnline) {
                item {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        OutlinedButton(
                            onClick = onSearchMoreOnline,
                            enabled = !isLoadingMoreOnline,
                        ) {
                            if (isLoadingMoreOnline) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Cargando más…")
                            } else {
                                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Buscar más en streaming")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchSectionHeader(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    count: Int,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onToggleExpand)
                .padding(vertical = 4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.primary,
        )
        if (count > 0) {
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = "($count)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        IconButton(
            onClick = onToggleExpand,
            modifier = Modifier.size(32.dp),
        ) {
            Icon(
                imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (isExpanded) "Contraer $title" else "Expandir $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun SearchAlbumMiniCard(
    album: CatalogAlbum,
    onClick: () -> Unit,
) {
    SearchAlbumMiniCard(
        title = album.title,
        artist = album.artist,
        coverUrl = album.coverUrl,
        onClick = onClick,
    )
}

@Composable
private fun SearchPlaylistMiniCard(
    playlist: Playlist,
    onClick: () -> Unit,
) {
    val subtitle = if (playlist.songCount == 1) "1 canción" else "${playlist.songCount} canciones"
    SearchPlaylistMiniCard(
        title = playlist.name,
        subtitle = subtitle,
        coverUrl = playlist.coverUri,
        onClick = onClick,
    )
}

@Composable
private fun SearchPlaylistMiniCard(
    playlist: CatalogPlaylist,
    onClick: () -> Unit,
) {
    val countPart =
        if (playlist.trackCount > 0) {
            if (playlist.trackCount == 1) "1 canc. • " else "${playlist.trackCount} canc. • "
        } else {
            ""
        }
    val providerOrCreator = playlist.creator.ifBlank { playlist.provider }
    SearchPlaylistMiniCard(
        title = playlist.title,
        subtitle = "$countPart$providerOrCreator",
        coverUrl = playlist.coverUrl,
        onClick = onClick,
    )
}

@Composable
private fun SearchPlaylistMiniCard(
    title: String,
    subtitle: String,
    coverUrl: String?,
    onClick: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
        modifier =
            Modifier
                .width(110.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(6.dp)) {
            ArtworkThumbnail(
                artworkUri = coverUrl,
                size = 98.dp,
                cornerRadius = 6.dp,
                fallbackIcon = Icons.AutoMirrored.Filled.QueueMusic,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SearchAlbumMiniCard(
    album: Album,
    onClick: () -> Unit,
) {
    SearchAlbumMiniCard(
        title = album.displayName,
        artist = album.artist,
        coverUrl = album.artworkUri,
        onClick = onClick,
    )
}

@Composable
private fun SearchAlbumMiniCard(
    title: String,
    artist: String,
    coverUrl: String?,
    onClick: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
        modifier =
            Modifier
                .width(110.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(6.dp)) {
            ArtworkThumbnail(
                artworkUri = coverUrl,
                size = 98.dp,
                cornerRadius = 6.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = artist,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SearchArtistMiniCard(
    artist: Artist,
    onClick: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
        modifier =
            Modifier
                .width(100.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
        ) {
            ArtworkThumbnail(
                artworkUri = artist.photoUri,
                size = 72.dp,
                cornerRadius = 36.dp,
                fallbackIcon = Icons.Default.Person,
                contentDescription = artist.name,
                modifier = Modifier.size(72.dp),
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = artist.name,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            val subtitle =
                when {
                    artist.albumCount > 0 && artist.songCount > 0 -> "${artist.albumCount} alb. • ${artist.songCount} can."
                    artist.albumCount > 0 -> "${artist.albumCount} alb."
                    artist.songCount > 0 -> "${artist.songCount} can."
                    else -> "Artista"
                }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}
