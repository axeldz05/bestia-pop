package com.bestiapop.android.ui.state

import androidx.compose.runtime.Immutable
import com.bestiapop.android.data.model.Artist
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.CatalogCategory
import com.bestiapop.android.data.model.CatalogGenre
import com.bestiapop.android.data.model.CatalogPlaylist
import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.IdentifySearchFilters
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.data.model.isLocalArtworkUri
import com.bestiapop.android.data.network.YouTubeExtractor
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.albumIdentityKey

@Immutable
data class CatalogSearchUiState(
    val category: CatalogCategory = CatalogCategory.SONGS,
    val tracks: List<OnlineCatalogTrack> = emptyList(),
    val albums: List<CatalogAlbum> = emptyList(),
    val artists: List<Artist> = emptyList(),
    val playlists: List<CatalogPlaylist> = emptyList(),
    val genres: List<CatalogGenre> = emptyList(),
    val isSearching: Boolean = false,
    val isLoadingMore: Boolean = false,
    val canLoadMore: Boolean = true,
    val searchQueryDraft: String = "",
    val searchFilterArtist: String = "",
    val searchFilterAlbum: String = "",
    val searchFilterYear: String = "",
    val showSearchFilters: Boolean = false,
) {
    val searchFilters: IdentifySearchFilters
        get() =
            IdentifySearchFilters(
                artist = searchFilterArtist,
                album = searchFilterAlbum,
                year = searchFilterYear.toIntOrNull() ?: 0,
            )

    val hasActiveFilters: Boolean
        get() = searchFilters.hasAny

    fun withSearchFilters(filters: IdentifySearchFilters): CatalogSearchUiState =
        copy(
            searchFilterArtist = filters.artist,
            searchFilterAlbum = filters.album,
            searchFilterYear = if (filters.year > 0) filters.year.toString() else "",
        )

    fun currentResultsAreEmpty(): Boolean =
        when (category) {
            CatalogCategory.SONGS, CatalogCategory.CHARTS -> tracks.isEmpty()
            CatalogCategory.ALBUMS -> albums.isEmpty()
            CatalogCategory.PLAYLISTS -> playlists.isEmpty()
            CatalogCategory.GENRES -> genres.isEmpty()
        }
}

enum class CatalogCollectionKind {
    ALBUM,
    PLAYLIST,
    GENRE,
    ARTIST,
}

@Immutable
data class CatalogCollectionUiState(
    val selectionKey: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val kind: CatalogCollectionKind? = null,
    val coverUrl: String? = null,
    val candidates: List<CatalogTrackCandidate> = emptyList(),
    val albums: List<CatalogAlbum> = emptyList(),
    val singlesAndEps: List<CatalogAlbum> = emptyList(),
    val appearedOn: List<CatalogAlbum> = emptyList(),
    val parent: CatalogCollectionUiState? = null,
    val isLoading: Boolean = false,
) {
    val isOpen: Boolean
        get() = selectionKey != null
}

/** Level 2: translates candidate list to PlayableItems, resolving available local tracks against the index. */
fun List<CatalogTrackCandidate>.toPlayableItems(localLibraryIndex: Map<String, Song>): List<PlayableItem> {
    val items =
        map { candidate ->
            val track = candidate.effectiveTrack
            val ytQuery = YouTubeExtractor.resolveYouTubeQueryOrId(track)
            PlayableItem.fromLibraryOrRemote(
                local = TrackMatchKeys.lookupLocalSong(localLibraryIndex, candidate.identity),
                identity = candidate.identity,
                youtubeQueryOrId = ytQuery.takeIf { it.isNotBlank() },
            )
        }
    val localArtByAlbum =
        items
            .filter { !IdentifyRanking.isGenericAlbum(it.album) }
            .groupBy { albumIdentityKey(it.album) }
            .mapValues { (_, albumItems) -> albumItems.firstArtworkUri() }

    return items.map { item ->
        val albumArt = localArtByAlbum[albumIdentityKey(item.album)]
        if (isLocalArtworkUri(albumArt) && !isLocalArtworkUri(item.artworkUri)) {
            when (item) {
                is PlayableItem.Local -> item.copy(resolvedArtworkUri = albumArt)
                is PlayableItem.Remote -> item.copy(identity = item.identity.copy(artworkUri = albumArt))
            }
        } else {
            item
        }
    }
}
