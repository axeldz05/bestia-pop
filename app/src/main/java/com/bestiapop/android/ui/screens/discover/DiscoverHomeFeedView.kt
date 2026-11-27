package com.bestiapop.android.ui.screens.discover

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import com.bestiapop.android.data.listenbrainz.LbPlaylistSummary
import com.bestiapop.android.data.listenbrainz.MatchedCfRecommendations
import com.bestiapop.android.data.model.ActiveDownload
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.preferences.DiscoverSourcePreference
import com.bestiapop.android.domain.usecase.DiscoverFeed
import com.bestiapop.android.domain.usecase.RelatedAlbumItem
import com.bestiapop.android.domain.usecase.RelatedArtistItem
import com.bestiapop.android.domain.usecase.RelatedTrackItem
import com.bestiapop.android.domain.usecase.TopRelatedFeed
import com.bestiapop.android.ui.components.ArtworkThumbnail
import com.bestiapop.android.ui.components.EmptyListHint
import com.bestiapop.android.ui.components.ItemSwipeBox
import com.bestiapop.android.ui.components.MediaCardDownloadSpinner
import com.bestiapop.android.ui.components.ResponsiveActionRow
import com.bestiapop.android.ui.components.ResponsiveFilterChip
import com.bestiapop.android.ui.components.artistAlbumLabel
import com.bestiapop.android.ui.components.isAlbumDownloading

/**
 * Level 2: Actions for the top related section (artists, albums, tracks).
 */
@Immutable
data class DiscoverTopRelatedActions(
    val onSelectArtist: (String) -> Unit = {},
    val onStartRadioForArtist: (String) -> Unit = {},
    val onSelectAlbum: (RelatedAlbumItem) -> Unit = {},
    val onStartRadioForAlbum: (RelatedAlbumItem) -> Unit = {},
    val onPlayTrack: (RelatedTrackItem) -> Unit = {},
    val onStartRadioForTrack: (RelatedTrackItem) -> Unit = {},
    val onRefresh: () -> Unit = {},
)

/**
 * Level 2: Actions for ListenBrainz discover playlists and CF recommendations.
 */
@Immutable
data class DiscoverListenBrainzActions(
    val onOpenPlaylist: (String) -> Unit = {},
    val onOpenCfRecommendations: () -> Unit = {},
)

/** Level 2: Home feed view using bundled actions. */
@Composable
fun DiscoverHomeFeedView(
    feed: DiscoverFeed,
    isLoading: Boolean,
    onRefresh: () -> Unit,
    source: DiscoverSourcePreference = DiscoverSourcePreference.BOTH,
    onSourceChange: (DiscoverSourcePreference) -> Unit = {},
    topRelatedFeed: TopRelatedFeed = TopRelatedFeed(),
    isLoadingTopRelated: Boolean = false,
    topRelatedActions: DiscoverTopRelatedActions = DiscoverTopRelatedActions(),
    activeRadioTargetKey: String? = null,
    lbDiscoverPlaylists: List<LbPlaylistSummary> = emptyList(),
    cfRecommendations: MatchedCfRecommendations? = null,
    lbActions: DiscoverListenBrainzActions = DiscoverListenBrainzActions(),
    showLbSections: Boolean = false,
    actions: DiscoverCatalogActions,
    listState: LazyListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() },
    modifier: Modifier = Modifier,
) {
    DiscoverHomeFeedView(
        feed = feed,
        isLoading = isLoading,
        onRefresh = onRefresh,
        source = source,
        onSourceChange = onSourceChange,
        topRelatedFeed = topRelatedFeed,
        isLoadingTopRelated = isLoadingTopRelated,
        topRelatedActions = topRelatedActions,
        activeRadioTargetKey = activeRadioTargetKey,
        lbDiscoverPlaylists = lbDiscoverPlaylists,
        cfRecommendations = cfRecommendations,
        lbActions = lbActions,
        showLbSections = showLbSections,
        onPlayTrack = actions.onPlayTrack,
        onPlayTrackInCollection = actions.onPlayTrackInCollection,
        onDownloadTrack = actions.onDownloadTrack,
        onSelectAlbum = actions.onSelectAlbum,
        onSaveAlbum = actions.onSaveAlbum,
        listState = listState,
        modifier = modifier,
    )
}

/** Level 1: Low-level primitive home feed view with individual callbacks. */
@Composable
fun DiscoverHomeFeedView(
    feed: DiscoverFeed,
    isLoading: Boolean,
    onRefresh: () -> Unit,
    source: DiscoverSourcePreference = DiscoverSourcePreference.BOTH,
    onSourceChange: (DiscoverSourcePreference) -> Unit = {},
    topRelatedFeed: TopRelatedFeed = TopRelatedFeed(),
    isLoadingTopRelated: Boolean = false,
    topRelatedActions: DiscoverTopRelatedActions = DiscoverTopRelatedActions(),
    activeRadioTargetKey: String? = null,
    lbDiscoverPlaylists: List<LbPlaylistSummary> = emptyList(),
    cfRecommendations: MatchedCfRecommendations? = null,
    lbActions: DiscoverListenBrainzActions = DiscoverListenBrainzActions(),
    showLbSections: Boolean = false,
    onPlayTrack: (OnlineCatalogTrack) -> Unit,
    onPlayTrackInCollection: (OnlineCatalogTrack, List<OnlineCatalogTrack>) -> Unit = { track, _ -> onPlayTrack(track) },
    onDownloadTrack: (OnlineCatalogTrack) -> Unit,
    onSelectAlbum: (CatalogAlbum) -> Unit,
    onSaveAlbum: (CatalogAlbum) -> Unit,
    listState: LazyListState = rememberSaveable(saver = LazyListState.Saver) { LazyListState() },
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 80.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        discoverHomeFeedItems(
            feed = feed,
            isLoading = isLoading,
            onRefresh = onRefresh,
            source = source,
            onSourceChange = onSourceChange,
            topRelatedFeed = topRelatedFeed,
            isLoadingTopRelated = isLoadingTopRelated,
            topRelatedActions = topRelatedActions,
            activeRadioTargetKey = activeRadioTargetKey,
            lbDiscoverPlaylists = lbDiscoverPlaylists,
            cfRecommendations = cfRecommendations,
            lbActions = lbActions,
            showLbSections = showLbSections,
            onPlayTrackInCollection = onPlayTrackInCollection,
            onDownloadTrack = onDownloadTrack,
            onSelectAlbum = onSelectAlbum,
            onSaveAlbum = onSaveAlbum,
        )
    }
}

/** Level 1: Lazy items builder for Discover Home feed sections (embeddable inside an outer [LazyColumn]). */
fun LazyListScope.discoverHomeFeedItems(
    feed: DiscoverFeed,
    isLoading: Boolean,
    onRefresh: () -> Unit,
    source: DiscoverSourcePreference = DiscoverSourcePreference.BOTH,
    onSourceChange: (DiscoverSourcePreference) -> Unit = {},
    topRelatedFeed: TopRelatedFeed = TopRelatedFeed(),
    isLoadingTopRelated: Boolean = false,
    topRelatedActions: DiscoverTopRelatedActions = DiscoverTopRelatedActions(),
    activeRadioTargetKey: String? = null,
    lbDiscoverPlaylists: List<LbPlaylistSummary> = emptyList(),
    cfRecommendations: MatchedCfRecommendations? = null,
    lbActions: DiscoverListenBrainzActions = DiscoverListenBrainzActions(),
    showLbSections: Boolean = false,
    onPlayTrackInCollection: (OnlineCatalogTrack, List<OnlineCatalogTrack>) -> Unit,
    onDownloadTrack: (OnlineCatalogTrack) -> Unit,
    onSelectAlbum: (CatalogAlbum) -> Unit,
    onSaveAlbum: (CatalogAlbum) -> Unit,
) {
    val isFeedEmpty = feed.recommendedTracks.isEmpty() && feed.recommendedAlbums.isEmpty() && feed.chartTracks.isEmpty()

    // Section: Fuente del catálogo (Ambos / Deezer / ListenBrainz)
    item(key = "discover-source-row") {
        Spacer(modifier = Modifier.height(12.dp))
        ResponsiveActionRow(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
        ) {
            Text(
                text = "Fuente:",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ResponsiveFilterChip(
                selected = source == DiscoverSourcePreference.BOTH,
                onClick = { onSourceChange(DiscoverSourcePreference.BOTH) },
                label = "Ambos",
            )
            ResponsiveFilterChip(
                selected = source == DiscoverSourcePreference.DEEZER,
                onClick = { onSourceChange(DiscoverSourcePreference.DEEZER) },
                label = "Deezer",
            )
            ResponsiveFilterChip(
                selected = source == DiscoverSourcePreference.LISTENBRAINZ,
                onClick = { onSourceChange(DiscoverSourcePreference.LISTENBRAINZ) },
                label = "ListenBrainz",
            )
        }
    }

    // Section: Buscar más relacionados (Local + ListenBrainz)
    item(key = "discover-top-related") {
        Spacer(modifier = Modifier.height(16.dp))
        DiscoverTopRelatedSection(
            feed = topRelatedFeed,
            isLoading = isLoadingTopRelated,
            actions = topRelatedActions,
            activeRadioTargetKey = activeRadioTargetKey,
        )
    }

    // Section: Recomendados para vos (CF)
    if (showLbSections && cfRecommendations != null && cfRecommendations.matches.isNotEmpty()) {
        item(key = "discover-cf-section") {
            Spacer(modifier = Modifier.height(16.dp))
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
            ) {
                DiscoverSectionHeader(
                    title = "Recomendados",
                    badgeText = "ListenBrainz CF",
                    badgeColor = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(horizontal = 0.dp),
                )
                Spacer(modifier = Modifier.height(4.dp))
                CfRecommendationsCardItem(
                    matched = cfRecommendations,
                    onClick = lbActions.onOpenCfRecommendations,
                )
            }
        }
    }

    // Section: Playlists Para Ti (ListenBrainz Discover playlists)
    if (showLbSections && lbDiscoverPlaylists.isNotEmpty()) {
        item(key = "discover-lb-playlists") {
            Spacer(modifier = Modifier.height(16.dp))
            DiscoverFeedHorizontalSection(
                title = "Playlists Para Ti",
                badgeText = "ListenBrainz",
                badgeColor = MaterialTheme.colorScheme.tertiary,
            ) {
                itemsIndexed(
                    items = lbDiscoverPlaylists,
                    key = { index, playlist -> "feed-lb-${playlist.mbid}-$index" },
                    contentType = { _, _ -> "feed-lb-playlist-card" },
                ) { _, playlist ->
                    Box(modifier = Modifier.width(280.dp)) {
                        LbPlaylistCardItem(
                            playlist = playlist,
                            onClick = { lbActions.onOpenPlaylist(playlist.mbid) },
                        )
                    }
                }
            }
        }
    }

    // Section: Canciones recomendadas (Deezer flow/recommendations)
    if (feed.recommendedTracks.isNotEmpty()) {
        item(key = "discover-recommended-tracks") {
            Spacer(modifier = Modifier.height(16.dp))
            DiscoverFeedHorizontalSection(
                title = "Canciones recomendadas",
            ) {
                itemsIndexed(
                    items = feed.recommendedTracks,
                    key = { index, track -> "rec-track-${track.id.ifEmpty { "${track.artist}|${track.title}" }}-$index" },
                    contentType = { _, _ -> "rec-track-card" },
                ) { _, track ->
                    DiscoverTrackCard(
                        track = track,
                        onPlay = { onPlayTrackInCollection(track, feed.recommendedTracks) },
                        onDownload = { onDownloadTrack(track) },
                    )
                }
            }
        }
    }

    // Section: Recommended Albums
    if (feed.recommendedAlbums.isNotEmpty()) {
        item(key = "discover-recommended-albums") {
            Spacer(modifier = Modifier.height(16.dp))
            DiscoverFeedHorizontalSection(
                title = "Álbumes recomendados",
            ) {
                itemsIndexed(
                    items = feed.recommendedAlbums,
                    key = { index, album -> "rec-album-${album.id.ifEmpty { "${album.artist}|${album.title}" }}-$index" },
                    contentType = { _, _ -> "rec-album-card" },
                ) { _, album ->
                    DiscoverAlbumCard(
                        album = album,
                        onClick = { onSelectAlbum(album) },
                        onSave = { onSaveAlbum(album) },
                    )
                }
            }
        }
    }

    // Section: Top Charts
    if (feed.chartTracks.isNotEmpty()) {
        item(key = "discover-charts-header") {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "Tendencias y Charts",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        val visibleChartTracks = feed.chartTracks.take(8)
        itemsIndexed(
            items = visibleChartTracks,
            key = { index, track -> "chart-track-${track.id}-$index" },
            contentType = { _, _ -> "chart-track-row" },
        ) { _, track ->
            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)) {
                DiscoverTrackListItem(
                    track = track,
                    onPlay = { onPlayTrackInCollection(track, feed.chartTracks) },
                    onDownload = { onDownloadTrack(track) },
                )
            }
        }
    }

    if (isLoading && isFeedEmpty) {
        item(key = "discover-loading-indicator") {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                    Text(
                        text = "Buscando recomendaciones…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Level 2: Top related section using bundled [DiscoverTopRelatedActions]. */
@Composable
fun DiscoverTopRelatedSection(
    feed: TopRelatedFeed,
    isLoading: Boolean,
    actions: DiscoverTopRelatedActions,
    activeRadioTargetKey: String? = null,
    modifier: Modifier = Modifier,
) {
    DiscoverTopRelatedSection(
        feed = feed,
        isLoading = isLoading,
        onRefresh = actions.onRefresh,
        onSelectArtist = actions.onSelectArtist,
        onStartRadioForArtist = actions.onStartRadioForArtist,
        onSelectAlbum = actions.onSelectAlbum,
        onStartRadioForAlbum = actions.onStartRadioForAlbum,
        onPlayTrack = actions.onPlayTrack,
        onStartRadioForTrack = actions.onStartRadioForTrack,
        activeRadioTargetKey = activeRadioTargetKey,
        modifier = modifier,
    )
}

/** Level 1: Primitive top related section with individual callbacks. */
@Composable
fun DiscoverTopRelatedSection(
    feed: TopRelatedFeed,
    isLoading: Boolean,
    onRefresh: () -> Unit,
    onSelectArtist: (String) -> Unit,
    onStartRadioForArtist: (String) -> Unit,
    onSelectAlbum: (RelatedAlbumItem) -> Unit,
    onStartRadioForAlbum: (RelatedAlbumItem) -> Unit = {},
    onPlayTrack: (RelatedTrackItem) -> Unit,
    onStartRadioForTrack: (RelatedTrackItem) -> Unit = {},
    activeRadioTargetKey: String? = null,
    modifier: Modifier = Modifier,
) {
    var selectedTabIndex by remember { mutableIntStateOf(0) }
    val isAnyRadioLoading = activeRadioTargetKey != null

    Card(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(16.dp),
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            ),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp),
                    )
                    Column {
                        Text(
                            text = "Buscar más relacionados",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Lo más escuchado localmente y en ListenBrainz",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    IconButton(onClick = onRefresh, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Actualizar relacionados",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Tabs
            ResponsiveActionRow(
                modifier = Modifier.fillMaxWidth(),
            ) {
                ResponsiveFilterChip(
                    selected = selectedTabIndex == 0,
                    onClick = { selectedTabIndex = 0 },
                    label = "Artistas (${feed.topArtists.size})",
                )
                ResponsiveFilterChip(
                    selected = selectedTabIndex == 1,
                    onClick = { selectedTabIndex = 1 },
                    label = "Álbumes (${feed.topAlbums.size})",
                )
                ResponsiveFilterChip(
                    selected = selectedTabIndex == 2,
                    onClick = { selectedTabIndex = 2 },
                    label = "Canciones (${feed.topTracks.size})",
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            when (selectedTabIndex) {
                0 -> {
                    if (feed.topArtists.isEmpty()) {
                        EmptyListHint(
                            text = if (isLoading) "Cargando artistas más escuchados..." else "Sin estadísticas de artistas aún.",
                            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        )
                    } else {
                        DiscoverCarouselRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(
                                items = feed.topArtists,
                                key = { index, artist -> "rel-artist-${artist.name}-$index" },
                                contentType = { _, _ -> "rel-artist-card" },
                            ) { _, artist ->
                                RelatedArtistCard(
                                    artist = artist,
                                    onSelect = { onSelectArtist(artist.name) },
                                    onRadio = { onStartRadioForArtist(artist.name) },
                                    isRadioLoading = activeRadioTargetKey == "artist:${artist.name}",
                                    isAnyRadioLoading = isAnyRadioLoading,
                                )
                            }
                        }
                    }
                }

                1 -> {
                    if (feed.topAlbums.isEmpty()) {
                        EmptyListHint(
                            text = if (isLoading) "Cargando álbumes más escuchados..." else "Sin estadísticas de álbumes aún.",
                            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        )
                    } else {
                        DiscoverCarouselRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            itemsIndexed(
                                items = feed.topAlbums,
                                key = { index, album -> "rel-album-${album.artist}|${album.title}-$index" },
                                contentType = { _, _ -> "rel-album-card" },
                            ) { _, album ->
                                RelatedAlbumCard(
                                    album = album,
                                    onSelect = { onSelectAlbum(album) },
                                    onRadio = { onStartRadioForAlbum(album) },
                                    isRadioLoading = activeRadioTargetKey == "album:${album.artist}|${album.title}",
                                    isAnyRadioLoading = isAnyRadioLoading,
                                )
                            }
                        }
                    }
                }

                2 -> {
                    if (feed.topTracks.isEmpty()) {
                        EmptyListHint(
                            text = if (isLoading) "Cargando canciones más escuchadas..." else "Sin estadísticas de canciones aún.",
                            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            feed.topTracks.take(8).forEach { track ->
                                RelatedTrackRow(
                                    track = track,
                                    onPlay = { onPlayTrack(track) },
                                    onRadio = { onStartRadioForTrack(track) },
                                    isRadioLoading = activeRadioTargetKey == "track:${track.artist}|${track.title}",
                                    isAnyRadioLoading = isAnyRadioLoading,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SourceBadge(
    source: String,
    modifier: Modifier = Modifier,
) {
    val (bgColor, textColor) =
        when {
            source.contains("+") -> {
                MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
            }

            source.contains("ListenBrainz", ignoreCase = true) -> {
                MaterialTheme.colorScheme.tertiaryContainer to
                    MaterialTheme.colorScheme.onTertiaryContainer
            }

            else -> {
                MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
            }
        }
    Surface(
        color = bgColor,
        shape = RoundedCornerShape(4.dp),
        modifier = modifier,
    ) {
        Text(
            text = source,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            color = textColor,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
            maxLines = 1,
        )
    }
}

/** Level 1: Unified radio creation button for top related candidates. */
@Composable
internal fun CandidateRadioButton(
    onClick: () -> Unit,
    isLoading: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled && !isLoading,
        modifier = modifier.height(30.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        shape = RoundedCornerShape(8.dp),
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(13.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "Iniciando…",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            )
        } else {
            Icon(
                imageVector = Icons.Default.Radio,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "Radio",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
            )
        }
    }
}

/** Level 2: Related artist card for discovery sections. */
@Composable
internal fun RelatedArtistCard(
    artist: RelatedArtistItem,
    onSelect: () -> Unit,
    onRadio: () -> Unit,
    isRadioLoading: Boolean = false,
    isAnyRadioLoading: Boolean = false,
    onSwipeAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val cardContent = @Composable {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier =
                Modifier
                    .width(136.dp)
                    .clickable(onClick = onSelect),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!artist.artworkUri.isNullOrBlank()) {
                        ArtworkThumbnail(
                            artworkUri = artist.artworkUri,
                            contentDescription = artist.name,
                            size = 64.dp,
                            cornerRadius = 32.dp,
                            modifier = Modifier.clip(CircleShape),
                        )
                    } else {
                        Text(
                            text =
                                artist.name
                                    .firstOrNull()
                                    ?.uppercase()
                                    .orEmpty(),
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = artist.name,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(2.dp))
                SourceBadge(source = artist.source)
                Spacer(modifier = Modifier.height(8.dp))
                CandidateRadioButton(
                    onClick = onRadio,
                    isLoading = isRadioLoading,
                    enabled = !isAnyRadioLoading || isRadioLoading,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    val resolvedSwipeAction =
        onSwipeAction ?: LocalDiscoverContext.current.swipeActions.onSwipeArtist
            ?.let { cb -> { cb(artist.name) } }
    if (resolvedSwipeAction != null) {
        ItemSwipeBox(
            onSwipeAction = resolvedSwipeAction,
            shape = RoundedCornerShape(12.dp),
            modifier = modifier.width(136.dp),
        ) {
            cardContent()
        }
    } else {
        Box(modifier = modifier.width(136.dp)) {
            cardContent()
        }
    }
}

/** Level 2: Related album card with cover, metadata, and radio creation button. */
@Composable
internal fun RelatedAlbumCard(
    album: RelatedAlbumItem,
    onSelect: () -> Unit,
    onRadio: () -> Unit,
    isRadioLoading: Boolean = false,
    isAnyRadioLoading: Boolean = false,
    activeDownloads: List<ActiveDownload>? = LocalDiscoverContext.current.activeDownloads,
    isDownloading: Boolean =
        if (!LocalDiscoverContext.current.activeDownloadsIndex.isEmpty) {
            LocalDiscoverContext.current.activeDownloadsIndex.isAlbumDownloading(album)
        } else {
            activeDownloads?.isAlbumDownloading(album) ?: false
        },
    onSwipeAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val resolvedSwipeAction =
        onSwipeAction ?: LocalDiscoverContext.current.swipeActions.onSwipeAlbum?.let { cb ->
            {
                cb(
                    CatalogAlbum(
                        id = "",
                        title = album.title,
                        artist = album.artist,
                        coverUrl = album.artworkUri,
                    ),
                )
            }
        }
    val cardContent = @Composable {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier =
                Modifier
                    .width(136.dp)
                    .clickable(onClick = onSelect),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    modifier = Modifier.size(116.dp),
                ) {
                    ArtworkThumbnail(
                        artworkUri = album.artworkUri,
                        size = 116.dp,
                        cornerRadius = 8.dp,
                        modifier = Modifier.fillMaxSize(),
                    )
                    SourceBadge(
                        source = album.source,
                        modifier =
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp),
                    )
                    if (isDownloading) {
                        MediaCardDownloadSpinner(
                            size = 28.dp,
                            indicatorSize = 14.dp,
                            modifier =
                                Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(4.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = album.title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = album.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(8.dp))
                CandidateRadioButton(
                    onClick = onRadio,
                    isLoading = isRadioLoading,
                    enabled = !isAnyRadioLoading || isRadioLoading,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (resolvedSwipeAction != null) {
        ItemSwipeBox(
            onSwipeAction = resolvedSwipeAction,
            shape = RoundedCornerShape(12.dp),
            modifier = modifier.width(136.dp),
        ) {
            cardContent()
        }
    } else {
        Box(modifier = modifier.width(136.dp)) {
            cardContent()
        }
    }
}

/** Level 2: Related track row composing [DiscoverTrackListItem]. */
@Composable
internal fun RelatedTrackRow(
    track: RelatedTrackItem,
    onPlay: () -> Unit,
    onRadio: () -> Unit,
    isRadioLoading: Boolean = false,
    isAnyRadioLoading: Boolean = false,
    onSwipeAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    DiscoverTrackListItem(
        track = track,
        onPlay = onPlay,
        subtitle = track.artistAlbumLabel(" · "),
        onSwipeAction = onSwipeAction,
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SourceBadge(source = track.source)
                CandidateRadioButton(
                    onClick = onRadio,
                    isLoading = isRadioLoading,
                    enabled = !isAnyRadioLoading || isRadioLoading,
                )
            }
        },
        modifier = modifier,
    )
}
