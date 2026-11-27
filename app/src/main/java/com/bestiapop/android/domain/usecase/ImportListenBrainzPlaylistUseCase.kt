package com.bestiapop.android.domain.usecase

import com.bestiapop.android.data.listenbrainz.MatchedLbPlaylist
import com.bestiapop.android.data.listenbrainz.unmatchedCatalogTracks
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.domain.repository.IMusicRepository

/**
 * Creates a local Room playlist from an LB Discover playlist:
 * matched tracks as song cross-refs; unmatched as metadata-only pending rows.
 */
class ImportListenBrainzPlaylistUseCase(
    private val repository: IMusicRepository,
) {
    private val cloneUseCase = ClonePlaylistUseCase(repository)

    /**
     * Reuses an existing cloned playlist or creates a local playlist with LB title/description,
     * linking matched local songs and persisting unmatched tracks as [PlaylistPendingTrack].
     */
    suspend fun cloneOrReuseFromMatched(
        matched: MatchedLbPlaylist,
        allowEmpty: Boolean = false,
    ): ClonedPlaylistOutcome? {
        val summary = matched.detail.summary
        val name = summary.title.ifBlank { "Para Ti" }
        val resolvedCover =
            summary.coverUrl
                ?: matched.matches.firstArtworkUri()
        return cloneUseCase.cloneOrReusePlayables(
            name = name,
            items = matched.toPlayableItems(),
            description = summary.description,
            coverUri = resolvedCover,
            allowEmpty = allowEmpty,
        )
    }

    /**
     * Creates a playlist with LB title/description, adds matched local songs,
     * and persists unmatched tracks as [PlaylistPendingTrack] (no CDN URLs).
     *
     * @return new (or reused) playlist id, or null if there is nothing to save and [allowEmpty] is false
     */
    suspend fun createLocalFromMatched(
        matched: MatchedLbPlaylist,
        allowEmpty: Boolean = false,
    ): Long? = cloneOrReuseFromMatched(matched, allowEmpty)?.playlistId

    fun unmatchedCatalogTracks(matched: MatchedLbPlaylist): List<OnlineCatalogTrack> = matched.matches.unmatchedCatalogTracks()
}
