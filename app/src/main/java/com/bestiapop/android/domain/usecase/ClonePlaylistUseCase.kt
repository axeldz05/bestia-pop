package com.bestiapop.android.domain.usecase

import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.domain.repository.IMusicRepository
import com.bestiapop.android.domain.util.TrackMatchKeys
import kotlinx.coroutines.flow.firstOrNull

data class ClonedPlaylistOutcome(
    val playlistId: Long,
    val alreadyExisted: Boolean,
    val matchedLocalCount: Int,
    val pendingCount: Int,
)

/**
 * Shared playlist cloning & deduplication use case:
 * finds an existing cloned playlist by title or creates one from streaming playables,
 * linking already-downloaded local songs and persisting missing tracks as pending rows.
 */
class ClonePlaylistUseCase(
    private val repository: IMusicRepository,
) {
    suspend fun findExistingByName(title: String): Playlist? {
        val cleanName = title.trim()
        if (cleanName.isEmpty()) return null
        val playlists = repository.playlistsFlow.firstOrNull().orEmpty()
        return playlists.firstOrNull { it.name.trim().equals(cleanName, ignoreCase = true) }
    }

    suspend fun cloneOrReusePlayables(
        name: String,
        items: List<PlayableItem>,
        description: String? = null,
        coverUri: String? = null,
        allowEmpty: Boolean = false,
        mergeMissingItems: Boolean = false,
    ): ClonedPlaylistOutcome? {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return null

        val existing = findExistingByName(cleanName)
        if (existing != null) {
            repository.rematchPlaylistPendingTracks(existing.id)
            val existingSongs = repository.getPlaylistSongsOrdered(existing.id)
            val existingPending = repository.getPlaylistPendingTracks(existing.id)
            if (existingSongs.isEmpty() && existingPending.isEmpty() && items.isNotEmpty()) {
                val targetCover = coverUri?.takeIf { it.isNotBlank() }
                if (targetCover != null && existing.explicitCoverUri.isNullOrBlank()) {
                    repository.updatePlaylist(
                        id = existing.id,
                        name = existing.name,
                        description = existing.description ?: description,
                        coverUri = targetCover,
                    )
                }
                repository.addPlayablesToPlaylist(existing.id, items)
                return ClonedPlaylistOutcome(
                    playlistId = existing.id,
                    alreadyExisted = true,
                    matchedLocalCount = items.count { it is PlayableItem.Local },
                    pendingCount = items.count { it is PlayableItem.Remote },
                )
            }
            if (mergeMissingItems && items.isNotEmpty()) {
                val existingSongIds = existingSongs.mapTo(HashSet()) { it.id }
                val existingKeys =
                    buildSet {
                        existingSongs.forEach { song ->
                            val key = TrackMatchKeys.matchKey(song.artist, song.title)
                            if (key.isNotEmpty()) add(key)
                        }
                        existingPending.forEach { pending ->
                            val key = TrackMatchKeys.matchKey(pending.artist, pending.title)
                            if (key.isNotEmpty()) add(key)
                        }
                    }
                val newItems =
                    items.filter { item ->
                        when (item) {
                            is PlayableItem.Local -> {
                                val key = TrackMatchKeys.matchKey(item.song.artist, item.song.title)
                                item.song.id !in existingSongIds && (key.isEmpty() || existingKeys.none { it == key })
                            }

                            is PlayableItem.Remote -> {
                                val key = TrackMatchKeys.matchKey(item.artist, item.title)
                                key.isNotEmpty() && key !in existingKeys
                            }
                        }
                    }
                if (newItems.isNotEmpty()) {
                    val maxExistingPos =
                        maxOf(
                            repository.getMaxPositionInPlaylist(existing.id),
                            existingPending.maxOfOrNull { it.position } ?: -1,
                        )
                    val basePos = maxOf(existingSongs.size, maxExistingPos + 1)
                    repository.addPlayablesToPlaylist(
                        playlistId = existing.id,
                        items = newItems,
                        startPosition = basePos,
                    )
                    val refreshedSongs = repository.getPlaylistSongsOrdered(existing.id)
                    val refreshedPending = repository.getPlaylistPendingTracks(existing.id)
                    return ClonedPlaylistOutcome(
                        playlistId = existing.id,
                        alreadyExisted = true,
                        matchedLocalCount = refreshedSongs.size,
                        pendingCount = refreshedPending.size,
                    )
                }
            }
            return ClonedPlaylistOutcome(
                playlistId = existing.id,
                alreadyExisted = true,
                matchedLocalCount = existingSongs.size,
                pendingCount = existingPending.size,
            )
        }

        if (items.isEmpty() && !allowEmpty) return null
        val playlistId =
            repository.createPlaylistWithPlayables(
                name = cleanName,
                items = items,
                description = description,
                coverUri = coverUri,
                allowEmpty = allowEmpty,
            ) ?: return null

        return ClonedPlaylistOutcome(
            playlistId = playlistId,
            alreadyExisted = false,
            matchedLocalCount = items.count { it is PlayableItem.Local },
            pendingCount = items.count { it is PlayableItem.Remote },
        )
    }

    suspend fun cloneOrReuseCandidates(
        name: String,
        candidates: List<CatalogTrackCandidate>,
        library: List<Song>? = null,
        coverUri: String? = null,
        description: String? = null,
    ): ClonedPlaylistOutcome? {
        val effectiveLibrary = library ?: repository.allSongsFlow.firstOrNull().orEmpty()
        val localIndex = TrackMatchKeys.buildLibraryIndex(effectiveLibrary.filter { !it.isRemote })
        val items =
            candidates.map { candidate ->
                val local = TrackMatchKeys.lookupLocalSong(localIndex, candidate.identity)
                PlayableItem.fromLibraryOrRemote(local = local, identity = candidate.identity)
            }
        return cloneOrReusePlayables(
            name = name,
            items = items,
            description = description,
            coverUri = coverUri,
            allowEmpty = false,
        )
    }
}
