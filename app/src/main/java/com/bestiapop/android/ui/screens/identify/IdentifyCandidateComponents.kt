package com.bestiapop.android.ui.screens.identify

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bestiapop.android.data.model.IdentifyApplyField
import com.bestiapop.android.data.model.IdentifyApplyFields
import com.bestiapop.android.data.model.IdentifyCandidate
import com.bestiapop.android.data.model.IdentifyConfidence
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.isEnabled
import com.bestiapop.android.data.model.withField
import com.bestiapop.android.data.util.albumTrackDisplayNumber
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.formatIdentifyApplyChanges
import com.bestiapop.android.domain.util.identifyApplyChanges
import com.bestiapop.android.ui.MusicPlayerViewModel
import com.bestiapop.android.ui.components.ArtworkThumbnail
import com.bestiapop.android.ui.components.PreviewPlayPauseButton
import com.bestiapop.android.ui.components.ScreenBackHeader
import com.bestiapop.android.ui.components.TrackTextColumn
import com.bestiapop.android.ui.components.formatDuration
import com.bestiapop.android.ui.components.joinMeta
import com.bestiapop.android.ui.components.previewFlags
import com.bestiapop.android.ui.state.IdentifyReviewItem
import com.bestiapop.android.ui.state.IdentifyReviewPhase
import com.bestiapop.android.ui.state.IdentifyReviewState

@Composable
fun IdentifyReviewHeader(
    state: IdentifyReviewState,
    onBack: () -> Unit,
    onClose: () -> Unit,
    onApplyRemaining: () -> Unit,
    onSkipAll: () -> Unit,
    onApplyFieldsChanged: (IdentifyApplyFields) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        ScreenBackHeader(
            title = "Revisar identidad",
            subtitle = state.headerSubtitle,
            onBack = onBack,
            backContentDescription =
                if (state.phase == IdentifyReviewPhase.Item && state.openedFromOverview) {
                    "Volver"
                } else {
                    "Cerrar"
                },
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            IconButton(
                onClick = onClose,
                modifier = Modifier.testTag("identify-review-close"),
            ) {
                Icon(Icons.Default.Close, contentDescription = "Cerrar")
            }
        }
        IdentifyApplyFieldsChips(
            applyFields = state.applyFields,
            onApplyFieldsChanged = onApplyFieldsChanged,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        if (state.pendingCount > 0) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(
                    onClick = onApplyRemaining,
                    enabled = state.canApplyRemaining && !state.isSearching,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        if (state.isApplying) "Aplicando…" else "Aplicar automático a restantes",
                        maxLines = 2,
                    )
                }
                TextButton(
                    onClick = onSkipAll,
                    enabled = !state.isApplying,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Omitir todas", maxLines = 2)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IdentifyApplyFieldsChips(
    applyFields: IdentifyApplyFields,
    onApplyFieldsChanged: (IdentifyApplyFields) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "Se aplicará",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IdentifyApplyField.entries.forEach { field ->
                val selected = applyFields.isEnabled(field)
                FilterChip(
                    selected = selected,
                    onClick = { onApplyFieldsChanged(applyFields.withField(field, !selected)) },
                    label = { Text(field.chipLabel) },
                    colors =
                        FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                )
            }
        }
    }
}

@Composable
fun IdentifySourcePlaying(
    viewModel: MusicPlayerViewModel,
    song: Song,
    sourceHints: String?,
    confidence: IdentifyConfidence,
) {
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val currentItem by viewModel.currentItem.collectAsStateWithLifecycle()
    val localPlaying =
        currentItem is PlayableItem.Local &&
            (currentItem as PlayableItem.Local).song.id == song.id &&
            isPlaying
    IdentifySourceBlock(
        song = song,
        sourceHints = sourceHints,
        confidence = confidence,
        isPlaying = localPlaying,
        onPreview = { viewModel.previewIdentifyLocalSong(song) },
    )
}

@Composable
fun IdentifyCandidateList(
    viewModel: MusicPlayerViewModel,
    item: IdentifyReviewItem,
    candidates: List<IdentifyCandidate>,
    showSearch: Boolean,
    searchPlaceholder: String,
    state: IdentifyReviewState,
    modifier: Modifier = Modifier,
) {
    val isPlaying by viewModel.isPlaying.collectAsStateWithLifecycle()
    val resolvingRemote by viewModel.resolvingRemote.collectAsStateWithLifecycle()
    val catalogPreviewKey by viewModel.catalogPreviewKey.collectAsStateWithLifecycle()
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "source_header") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Tu archivo",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                IdentifySourcePlaying(
                    viewModel = viewModel,
                    song = item.song,
                    sourceHints = item.proposal.sourceHints,
                    confidence = item.proposal.confidence,
                )
            }
        }
        if (showSearch) {
            item(key = "search_block") {
                IdentifySearchBlock(
                    query = state.searchQueryDraft,
                    filterArtist = state.searchFilterArtist,
                    filterAlbum = state.searchFilterAlbum,
                    filterYear = state.searchFilterYear,
                    showFilters = state.showSearchFilters,
                    placeholder = searchPlaceholder,
                    isSearching = state.isSearching,
                    onQueryChange = viewModel::setIdentifySearchDraft,
                    onFilterArtistChange = viewModel::setIdentifySearchFilterArtist,
                    onFilterAlbumChange = viewModel::setIdentifySearchFilterAlbum,
                    onFilterYearChange = viewModel::setIdentifySearchFilterYear,
                    onSearch = viewModel::searchIdentifyCandidates,
                    onCancelSearch = viewModel::cancelIdentifySearch,
                )
            }
        }
        item(key = "candidates_header") {
            Text(
                text =
                    if (candidates.isEmpty()) {
                        "Sin candidatos — buscá otro"
                    } else {
                        "Candidatos"
                    },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        itemsIndexed(
            items = candidates,
            key = { index, c ->
                val stableId = c.track.id.ifBlank { "${c.artist}|${c.title}|${c.album}" }
                "${c.provider}|$stableId|$index"
            },
        ) { index, candidate ->
            val flags =
                previewFlags(
                    catalogPreviewKey,
                    viewModel.catalogPreviewKeyFor(candidate.track),
                    isPlaying,
                    resolvingRemote,
                )
            IdentifyCandidateRow(
                candidate = candidate,
                fileDurationMs = item.song.durationMs,
                song = item.song,
                applyFields = state.applyFields,
                selected = index == state.selectedCandidateIndex,
                isPlaying = flags.isPlaying,
                isResolving = flags.isResolving,
                onClick = { viewModel.selectIdentifyCandidate(index) },
                onPreview = { viewModel.previewIdentifyCandidate(candidate) },
            )
        }
        if (state.canShowMoreCandidates) {
            item(key = "load_more") {
                IdentifyLoadMoreButton(
                    isLoading = state.isLoadingMore,
                    enabled = !state.isSearching,
                    onClick = viewModel::loadMoreIdentifyCandidates,
                )
            }
        }
    }
}

@Composable
fun IdentifySourceBlock(
    song: Song,
    sourceHints: String?,
    confidence: IdentifyConfidence,
    isPlaying: Boolean,
    onPreview: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArtworkThumbnail(
            artworkUri = song.artworkUri,
            size = 56.dp,
            contentDescription = song.title,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            TrackTextColumn(
                title = song.title,
                subtitle = joinMeta(song.artist, song.album, sep = " · "),
                titleWeight = FontWeight.SemiBold,
                maxTitleLines = 2,
            )
            val meta =
                buildList {
                    if (song.durationMs > 0) add(formatDuration(song.durationMs))
                    song.year.takeIf { it in 1000..9999 }?.let { add(it.toString()) }
                    albumTrackDisplayNumber(song.trackNumber).takeIf { it > 0 }?.let { add("Pista $it") }
                    if (!sourceHints.isNullOrBlank()) add("Origen: $sourceHints")
                    add(confidence.label)
                }.joinToString(" · ")
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (IdentifyRanking.titleCollidesWithArtistOrAlbum(song.title, song.artist, song.album)) {
                Text(
                    text = "El título coincide con el artista/álbum — revisá por duración",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                )
            }
        }
        PreviewPlayPauseButton(
            isResolving = false,
            isPlaying = isPlaying,
            onClick = onPreview,
        )
    }
}

@Composable
fun IdentifyCandidateRow(
    candidate: IdentifyCandidate,
    fileDurationMs: Long,
    song: Song,
    applyFields: IdentifyApplyFields,
    selected: Boolean,
    isPlaying: Boolean,
    isResolving: Boolean,
    onClick: () -> Unit,
    onPreview: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val borderColor =
        if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .border(1.dp, borderColor, shape)
                .background(
                    if (selected) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                    },
                ).clickable(onClick = onClick)
                .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ArtworkThumbnail(
            artworkUri = candidate.artworkUri,
            size = 52.dp,
            contentDescription = candidate.title,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            TrackTextColumn(
                title = candidate.title,
                subtitle = candidate.artist,
                titleStyle = MaterialTheme.typography.titleSmall,
                titleWeight = FontWeight.SemiBold,
            )
            val albumLabel =
                when {
                    candidate.album.isBlank() || IdentifyRanking.isGenericAlbum(candidate.album) -> {
                        "Single / sin álbum"
                    }

                    else -> {
                        candidate.album
                    }
                }
            val yearPart = candidate.year.takeIf { it in 1000..9999 }?.toString()
            val durationPart =
                when {
                    candidate.durationMs > 0 && fileDurationMs > 0 -> {
                        "${formatDuration(candidate.durationMs)} (archivo ${formatDuration(fileDurationMs)})"
                    }

                    candidate.durationMs > 0 -> {
                        formatDuration(candidate.durationMs)
                    }

                    else -> {
                        null
                    }
                }
            Text(
                text = joinMeta(albumLabel, yearPart, durationPart, sep = " · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val reason = candidate.reasons.firstOrNull()
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConfidenceChip(score = candidate.score)
                if (reason != null) {
                    Text(
                        text = reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val changes =
                remember(song.id, candidate.track.id, candidate.title, candidate.artist, candidate.album, applyFields) {
                    identifyApplyChanges(song, candidate, applyFields)
                }
            Text(
                text = formatIdentifyApplyChanges(changes),
                style = MaterialTheme.typography.labelSmall,
                color =
                    if (changes.isEmpty()) {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PreviewPlayPauseButton(
            isResolving = isResolving,
            isPlaying = isPlaying,
            onClick = onPreview,
        )
    }
}

@Composable
fun ConfidenceChip(score: Float) {
    val label = IdentifyRanking.scoreToConfidence(score).label
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.primary,
        modifier =
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
fun IdentifySearchBlock(
    query: String,
    filterArtist: String,
    filterAlbum: String,
    filterYear: String,
    showFilters: Boolean,
    placeholder: String,
    isSearching: Boolean,
    onQueryChange: (String) -> Unit,
    onFilterArtistChange: (String) -> Unit,
    onFilterAlbumChange: (String) -> Unit,
    onFilterYearChange: (String) -> Unit,
    onSearch: () -> Unit,
    onCancelSearch: () -> Unit = {},
) {
    val searchActions =
        KeyboardActions(
            onSearch = { onSearch() },
            onDone = { onSearch() },
            onGo = { onSearch() },
        )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Buscar otro") },
            placeholder = {
                Text(
                    text = placeholder,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            trailingIcon = {
                if (isSearching) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier =
                                Modifier
                                    .padding(end = 4.dp)
                                    .height(20.dp)
                                    .width(20.dp),
                            strokeWidth = 2.dp,
                        )
                        IconButton(onClick = onCancelSearch) {
                            Icon(Icons.Default.Close, contentDescription = "Cancelar búsqueda")
                        }
                    }
                } else {
                    IconButton(onClick = onSearch) {
                        Icon(Icons.Default.Search, contentDescription = "Buscar")
                    }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = searchActions,
            enabled = !isSearching,
        )
        if (showFilters) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = filterArtist,
                    onValueChange = onFilterArtistChange,
                    modifier = Modifier.weight(1.35f),
                    singleLine = true,
                    label = { Text("Artista") },
                    enabled = !isSearching,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = searchActions,
                )
                OutlinedTextField(
                    value = filterYear,
                    onValueChange = onFilterYearChange,
                    modifier = Modifier.weight(0.65f),
                    singleLine = true,
                    label = { Text("Año") },
                    enabled = !isSearching,
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                            imeAction = ImeAction.Search,
                        ),
                    keyboardActions = searchActions,
                )
            }
            OutlinedTextField(
                value = filterAlbum,
                onValueChange = onFilterAlbumChange,
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Álbum") },
                enabled = !isSearching,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = searchActions,
            )
        }
    }
}

@Composable
fun IdentifyLoadMoreButton(
    isLoading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled && !isLoading,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier =
                    Modifier
                        .padding(end = 8.dp)
                        .height(18.dp)
                        .width(18.dp),
                strokeWidth = 2.dp,
            )
        }
        Text(if (isLoading) "Cargando…" else "Mostrar más candidatos")
    }
}

@Composable
fun IdentifyReviewFooter(
    canApply: Boolean,
    showSearchField: Boolean,
    showSearchFilters: Boolean,
    isSearching: Boolean,
    isApplying: Boolean,
    onUse: () -> Unit,
    onSkip: () -> Unit,
    onToggleSearch: () -> Unit,
    onToggleFilters: () -> Unit,
) {
    val actionsEnabled = !isSearching && !isApplying
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = onUse,
            enabled = canApply && actionsEnabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (isApplying) "Aplicando…" else "Usar este")
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onSkip,
                enabled = !isApplying,
                modifier = Modifier.weight(1f),
            ) {
                Text("Omitir")
            }
            TextButton(
                onClick = onToggleSearch,
                enabled = !isApplying,
                modifier = Modifier.weight(1f),
            ) {
                Text(if (showSearchField) "Ocultar búsqueda" else "Buscar otro…")
            }
        }
        if (showSearchField) {
            TextButton(
                onClick = onToggleFilters,
                enabled = actionsEnabled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (showSearchFilters) "Ocultar filtros" else "Filtros adicionales…")
            }
        }
    }
}
