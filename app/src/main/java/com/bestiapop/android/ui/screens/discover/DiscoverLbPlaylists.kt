package com.bestiapop.android.ui.screens.discover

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.BookmarkAdded
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Recommend
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestiapop.android.data.listenbrainz.LbPlaylistSummary
import com.bestiapop.android.data.listenbrainz.MatchedCfRecommendations
import com.bestiapop.android.data.listenbrainz.MatchedLbPlaylist
import com.bestiapop.android.data.listenbrainz.MatchedRemoteTrack
import com.bestiapop.android.data.model.ActiveDownload
import com.bestiapop.android.data.model.DiscoverPlaybackOrigin
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.data.model.toDiscoverOrigin
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.candidateMatchKeys
import com.bestiapop.android.ui.components.AlbumDownloadStateButton
import com.bestiapop.android.ui.components.ArtworkThumbnail
import com.bestiapop.android.ui.components.CollectionDetailHero
import com.bestiapop.android.ui.components.DiscoverMatchedTrackActions
import com.bestiapop.android.ui.components.DownloadMissingTracksButton
import com.bestiapop.android.ui.components.MatchedTrackLazyColumn
import com.bestiapop.android.ui.components.ScreenBackHeader
import com.bestiapop.android.ui.components.SongItemActions
import com.bestiapop.android.ui.components.SongQueueActions
import com.bestiapop.android.ui.components.findTracksDownloadProgress
import com.bestiapop.android.ui.components.toListItem
import com.bestiapop.android.ui.state.LoadPhase
import com.bestiapop.android.ui.state.LoadableUiState
import java.text.DateFormat
import java.util.Date
import java.util.Locale

fun matchedStreamCountLabel(
    matched: Int,
    stream: Int,
): String =
    when {
        matched > 0 && stream > 0 -> "$matched en biblioteca · $stream para escuchar online"
        matched > 0 -> "$matched en tu biblioteca"
        stream > 0 -> "$stream canciones para escuchar online"
        else -> "Sin canciones"
    }

@Composable
internal fun MatchedPlaylistDetailScaffold(
    title: String,
    onBack: () -> Unit,
    loading: Boolean,
    errorMessage: String?,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
        ) {
            ScreenBackHeader(
                title = title,
                onBack = onBack,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
            when {
                loading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }

                errorMessage != null -> {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = errorMessage,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                else -> {
                    content()
                }
            }
        }
    }
}

@Composable
fun PlaylistSurfaceCard(
    title: String,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
    lines: @Composable ColumnScope.() -> Unit,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leading()
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                lines()
            }
            trailing()
        }
    }
}

@Composable
internal fun CfRecommendationsCardItem(
    matched: MatchedCfRecommendations,
    onClick: () -> Unit,
) {
    val lastUpdatedLabel =
        matched.payload.lastUpdatedEpochSec
            ?.let { epochSec ->
                val formatter = DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault())
                " · actualizado ${formatter.format(Date(epochSec * 1000L))}"
            }.orEmpty()

    val coverUri =
        remember(matched.matches) {
            matched.matches.firstArtworkUri()
        }

    PlaylistSurfaceCard(
        title = "Recomendados para vos",
        onClick = onClick,
        leading = {
            ArtworkThumbnail(
                artworkUri = coverUri,
                size = 60.dp,
                cornerRadius = 10.dp,
                fallbackIcon = Icons.Default.Recommend,
                contentDescription = "Recomendados para vos",
            )
        },
        lines = {
            Text(
                text = matchedStreamCountLabel(matched.matchedCount, matched.streamCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${matched.totalCount} tracks · CF$lastUpdatedLabel",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.9f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

/**
 * Level 2: Shared content layout for matched playlist and CF recommendation detail screens.
 */
@Composable
internal fun MatchedPlaylistContent(
    title: String,
    subtitle: String?,
    coverUri: String?,
    fallbackIcon: ImageVector,
    matchedCount: Int,
    streamCount: Int,
    matches: List<MatchedRemoteTrack>,
    remoteBadge: String,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    actions: DiscoverMatchedTrackActions,
    emptyMessage: String,
    modifier: Modifier = Modifier,
    actionButtons: (@Composable RowScope.() -> Unit)? = null,
    bannerContent: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val listItems =
        remember(matches) {
            matches.mapIndexed { index, match -> match.toListItem(index) }
        }

    val headerComposable: @Composable () -> Unit = {
        CollectionDetailHero(
            title = title,
            subtitle = subtitle,
            metadata = matchedStreamCountLabel(matchedCount, streamCount),
            artworkUri = coverUri,
            fallbackIcon = fallbackIcon,
            onPlay = onPlay,
            onShuffle = onShuffle,
            playEnabled = matches.isNotEmpty(),
            shuffleEnabled = matches.isNotEmpty(),
            actionButtons = actionButtons ?: {},
            bannerContent = bannerContent,
        )
    }

    if (matches.isEmpty()) {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 96.dp),
        ) {
            item(key = "matched-playlist-header") {
                headerComposable()
            }
            item(key = "matched-playlist-empty") {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp, horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = emptyMessage,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        return
    }

    MatchedTrackLazyColumn(
        matches = listItems,
        remoteBadge = remoteBadge,
        actions = actions,
        modifier = modifier,
        headerContent = headerComposable,
    )
}

/** Level 2: CF recommendations detail screen with bundled actions. */
@Composable
internal fun CfRecommendationsDetailScreen(
    state: LoadableUiState<MatchedCfRecommendations?>,
    onBack: () -> Unit,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    actions: DiscoverMatchedTrackActions,
    onSaveAsLocal: () -> Unit = {},
    onDownloadAll: () -> Unit = {},
    isSavedInLibrary: Boolean = false,
) {
    val matched = state.data
    val coverUri =
        remember(matched?.matches) {
            matched?.matches?.firstArtworkUri()
        }

    val subtitle =
        remember(matched?.payload?.lastUpdatedEpochSec) {
            matched?.payload?.lastUpdatedEpochSec?.let { epochSec ->
                val formatter = DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault())
                "Actualizado ${formatter.format(Date(epochSec * 1000L))}"
            }
        }

    MatchedPlaylistDetailScaffold(
        title = "Recomendados",
        onBack = onBack,
        loading = matched == null && (state.phase is LoadPhase.Loading || state.phase is LoadPhase.Idle),
        errorMessage = state.errorMessage,
    ) {
        val remoteMatches: List<PlayableItem.Remote> =
            remember(matched?.matches) {
                matched
                    ?.matches
                    ?.mapNotNull { match ->
                        if (match.localSong == null) {
                            match.toPlayableItem() as? PlayableItem.Remote
                        } else {
                            null
                        }
                    }.orEmpty()
            }
        val remoteMatchKeys: Set<String> =
            remember(remoteMatches) {
                remoteMatches.map { it.identity }.candidateMatchKeys()
            }
        val cfDownloadProgress =
            remember(actions.activeDownloads, remoteMatchKeys) {
                actions.activeDownloads.findTracksDownloadProgress(remoteMatchKeys)
            }
        val hasMatched = (matched?.matchedCount ?: 0) > 0
        val hasUnmatched = remoteMatches.isNotEmpty()

        MatchedPlaylistContent(
            title = "Recomendados para vos",
            subtitle = subtitle,
            coverUri = coverUri,
            fallbackIcon = Icons.Default.Recommend,
            matchedCount = matched?.matchedCount ?: 0,
            streamCount = matched?.streamCount ?: 0,
            matches = matched?.matches.orEmpty(),
            remoteBadge = "Stream",
            onPlay = onPlay,
            onShuffle = onShuffle,
            actions = actions,
            emptyMessage = "Aún no hay recomendaciones CF para tu cuenta.",
            actionButtons =
                if (hasUnmatched) {
                    {
                        AlbumDownloadStateButton(
                            progress = cfDownloadProgress,
                            onDownload = onDownloadAll,
                        )
                    }
                } else {
                    null
                },
            bannerContent =
                if (hasMatched || hasUnmatched) {
                    {
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = onSaveAsLocal,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    imageVector =
                                        if (isSavedInLibrary) {
                                            Icons.Default.BookmarkAdded
                                        } else {
                                            Icons.AutoMirrored.Filled.PlaylistAdd
                                        },
                                    contentDescription = null,
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (isSavedInLibrary) "En biblioteca" else "Guardar",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (hasUnmatched) {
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
}

/** Level 1: CF recommendations detail screen with individual callbacks (continuous granularity). */
@Composable
internal fun CfRecommendationsDetailScreen(
    state: LoadableUiState<MatchedCfRecommendations?>,
    onBack: () -> Unit,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onPlayAt: (Int) -> Unit,
    currentItem: PlayableItem?,
    activeDownloads: List<ActiveDownload>,
    onDownloadRemote: (PlayableItem.Remote) -> Unit,
    onRetryDownload: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    queueActions: SongQueueActions,
    onEditLyrics: (Song) -> Unit,
    songItemActions: SongItemActions? = null,
    onSaveAsLocal: () -> Unit = {},
    onDownloadAll: () -> Unit = {},
    isSavedInLibrary: Boolean = false,
) = CfRecommendationsDetailScreen(
    state = state,
    onBack = onBack,
    onPlay = onPlay,
    onShuffle = onShuffle,
    actions =
        DiscoverMatchedTrackActions(
            currentItem = currentItem,
            activeDownloads = activeDownloads,
            onPlayAt = onPlayAt,
            onDownloadRemote = onDownloadRemote,
            onRetryDownload = onRetryDownload,
            onCancelDownload = onCancelDownload,
            queueActions = queueActions,
            onEditLyrics = onEditLyrics,
            songActions =
                songItemActions ?: SongItemActions.from(
                    queueActions = queueActions,
                    onEditLyrics = onEditLyrics,
                ),
        ),
    onSaveAsLocal = onSaveAsLocal,
    onDownloadAll = onDownloadAll,
    isSavedInLibrary = isSavedInLibrary,
)

@Composable
internal fun LbPlaylistCardItem(
    playlist: LbPlaylistSummary,
    onClick: () -> Unit,
) {
    PlaylistSurfaceCard(
        title = playlist.title,
        onClick = onClick,
        leading = {
            ArtworkThumbnail(
                artworkUri = playlist.coverUrl,
                size = 60.dp,
                cornerRadius = 10.dp,
                fallbackIcon = Icons.AutoMirrored.Filled.QueueMusic,
                contentDescription = playlist.title,
            )
        },
        lines = {
            if (!playlist.description.isNullOrBlank()) {
                Text(
                    text = playlist.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text =
                    if (playlist.trackCount > 0) {
                        "${playlist.trackCount} tracks · ListenBrainz"
                    } else {
                        "ListenBrainz"
                    },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.9f),
            )
        },
    )
}

/** Level 2: ListenBrainz playlist detail screen with bundled actions. */
@Composable
internal fun LbPlaylistDetailScreen(
    state: LoadableUiState<MatchedLbPlaylist?>,
    onBack: () -> Unit,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onSaveAsLocal: () -> Unit,
    onImportWithDownloads: () -> Unit,
    actions: DiscoverMatchedTrackActions,
    isSavedInLibrary: Boolean = false,
) {
    val matchedPlaylist = state.data
    MatchedPlaylistDetailScaffold(
        title = matchedPlaylist?.detail?.summary?.title ?: "Para Ti",
        onBack = onBack,
        loading = state.phase is LoadPhase.Loading || state.phase is LoadPhase.Idle,
        errorMessage = state.errorMessage,
    ) {
        val matched = matchedPlaylist
        if (matched == null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "No se pudo cargar la playlist",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@MatchedPlaylistDetailScaffold
        }

        val description = matched.detail.summary.description
        val hasMatched = matched.matchedCount > 0
        val hasUnmatched = matched.streamCount > 0

        val coverUri =
            remember(matched) {
                matched.detail.summary.coverUrl ?: matched.matches.firstArtworkUri()
            }
        val remoteMatches: List<PlayableItem.Remote> =
            remember(matched.matches) {
                matched.matches.mapNotNull { match ->
                    if (match.localSong == null) {
                        match.toPlayableItem() as? PlayableItem.Remote
                    } else {
                        null
                    }
                }
            }
        val remoteMatchKeys: Set<String> =
            remember(remoteMatches) {
                remoteMatches.map { it.identity }.candidateMatchKeys()
            }
        val lbDownloadProgress =
            remember(actions.activeDownloads, remoteMatchKeys) {
                actions.activeDownloads.findTracksDownloadProgress(remoteMatchKeys)
            }

        MatchedPlaylistContent(
            title = matched.detail.summary.title,
            subtitle = description,
            coverUri = coverUri,
            fallbackIcon = Icons.AutoMirrored.Filled.QueueMusic,
            matchedCount = matched.matchedCount,
            streamCount = matched.streamCount,
            matches = matched.matches,
            remoteBadge = "No en biblioteca · stream",
            onPlay = onPlay,
            onShuffle = onShuffle,
            actions = actions,
            emptyMessage = "Esta playlist no tiene tracks",
            actionButtons =
                if (hasUnmatched) {
                    {
                        AlbumDownloadStateButton(
                            progress = lbDownloadProgress,
                            onDownload = onImportWithDownloads,
                        )
                    }
                } else {
                    null
                },
            bannerContent = {
                if (hasMatched || hasUnmatched) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onSaveAsLocal,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector =
                                    if (isSavedInLibrary) {
                                        Icons.Default.BookmarkAdded
                                    } else {
                                        Icons.AutoMirrored.Filled.PlaylistAdd
                                    },
                                contentDescription = null,
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (isSavedInLibrary) "En biblioteca" else "Guardar",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (hasUnmatched) {
                            DownloadMissingTracksButton(
                                onClick = onImportWithDownloads,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            },
        )
    }
}

/** Level 1: ListenBrainz playlist detail screen with individual callbacks (continuous granularity). */
@Composable
internal fun LbPlaylistDetailScreen(
    state: LoadableUiState<MatchedLbPlaylist?>,
    onBack: () -> Unit,
    onPlay: () -> Unit,
    onShuffle: () -> Unit,
    onPlayAt: (Int) -> Unit,
    onSaveAsLocal: () -> Unit,
    onImportWithDownloads: () -> Unit,
    currentItem: PlayableItem?,
    activeDownloads: List<ActiveDownload>,
    onDownloadRemote: (PlayableItem.Remote) -> Unit,
    onRetryDownload: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    queueActions: SongQueueActions,
    onEditLyrics: (Song) -> Unit,
    songItemActions: SongItemActions? = null,
    isSavedInLibrary: Boolean = false,
) = LbPlaylistDetailScreen(
    state = state,
    onBack = onBack,
    onPlay = onPlay,
    onShuffle = onShuffle,
    onSaveAsLocal = onSaveAsLocal,
    onImportWithDownloads = onImportWithDownloads,
    actions =
        DiscoverMatchedTrackActions(
            currentItem = currentItem,
            activeDownloads = activeDownloads,
            onPlayAt = onPlayAt,
            onDownloadRemote = onDownloadRemote,
            onRetryDownload = onRetryDownload,
            onCancelDownload = onCancelDownload,
            queueActions = queueActions,
            onEditLyrics = onEditLyrics,
            songActions =
                songItemActions ?: SongItemActions.from(
                    queueActions = queueActions,
                    onEditLyrics = onEditLyrics,
                ),
        ),
    isSavedInLibrary = isSavedInLibrary,
)

/**
 * Level 2: Host for displaying either ListenBrainz Discover or CF Recommendations detail screen,
 * collapsing duplicate parameter plumbing while keeping underlying detail screens accessible.
 */
@Composable
fun DiscoverPlaylistDetailHost(
    selectedLbPlaylistMbid: String?,
    cfDetailOpen: Boolean,
    lbPlaylistDetail: LoadableUiState<MatchedLbPlaylist?>,
    cfRecommendationsState: LoadableUiState<MatchedCfRecommendations?>,
    currentItem: PlayableItem?,
    activeDownloads: List<ActiveDownload>,
    songActions: SongQueueActions,
    onEditLyrics: (Song) -> Unit,
    onBack: () -> Unit,
    onDownloadRemote: (PlayableItem.Remote) -> Unit,
    onRetryDownload: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    onPlayMatched: (List<PlayableItem>, DiscoverPlaybackOrigin, Int) -> Unit,
    onShuffleMatched: (List<PlayableItem>, DiscoverPlaybackOrigin) -> Unit,
    onSaveLbAsLocal: ((Long) -> Unit) -> Unit,
    onOpenLocalPlaylist: (Long) -> Unit,
    onImportLbWithDownloads: () -> Unit,
    songItemActions: SongItemActions? = null,
    onSwipeRemote: ((PlayableItem.Remote) -> Unit)? = null,
    isLbSaved: Boolean = false,
    isCfSaved: Boolean = false,
    onSaveCfAsLocal: ((Long) -> Unit) -> Unit = {},
    onDownloadCfAll: () -> Unit = {},
) {
    val makeActions: ((Int) -> Unit) -> DiscoverMatchedTrackActions = { onPlayAt ->
        DiscoverMatchedTrackActions(
            currentItem = currentItem,
            activeDownloads = activeDownloads,
            onPlayAt = onPlayAt,
            onDownloadRemote = onDownloadRemote,
            onRetryDownload = onRetryDownload,
            onCancelDownload = onCancelDownload,
            queueActions = songActions,
            onEditLyrics = onEditLyrics,
            songActions =
                songItemActions ?: SongItemActions.from(
                    queueActions = songActions,
                    onEditLyrics = onEditLyrics,
                ),
            onSwipeRemote = onSwipeRemote,
        )
    }

    if (selectedLbPlaylistMbid != null) {
        val matched = lbPlaylistDetail.data
        LbPlaylistDetailScreen(
            state = lbPlaylistDetail,
            onBack = onBack,
            onPlay = {
                if (matched != null) {
                    onPlayMatched(matched.toPlayableItems(), matched.toDiscoverOrigin(), 0)
                }
            },
            onShuffle = {
                if (matched != null) {
                    onShuffleMatched(matched.toPlayableItems(), matched.toDiscoverOrigin())
                }
            },
            onSaveAsLocal = { onSaveLbAsLocal(onOpenLocalPlaylist) },
            onImportWithDownloads = onImportLbWithDownloads,
            actions =
                makeActions { index ->
                    if (matched != null) {
                        onPlayMatched(matched.toPlayableItems(), matched.toDiscoverOrigin(), index)
                    }
                },
            isSavedInLibrary = isLbSaved,
        )
    } else if (cfDetailOpen) {
        val matched = cfRecommendationsState.data
        CfRecommendationsDetailScreen(
            state = cfRecommendationsState,
            onBack = onBack,
            onPlay = {
                if (matched != null) {
                    onPlayMatched(matched.toPlayableItems(), DiscoverPlaybackOrigin.CfRecommendations, 0)
                }
            },
            onShuffle = {
                if (matched != null) {
                    onShuffleMatched(matched.toPlayableItems(), DiscoverPlaybackOrigin.CfRecommendations)
                }
            },
            actions =
                makeActions { index ->
                    if (matched != null) {
                        onPlayMatched(matched.toPlayableItems(), DiscoverPlaybackOrigin.CfRecommendations, index)
                    }
                },
            onSaveAsLocal = { onSaveCfAsLocal(onOpenLocalPlaylist) },
            onDownloadAll = onDownloadCfAll,
            isSavedInLibrary = isCfSaved,
        )
    }
}
