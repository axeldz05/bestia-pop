package com.bestiapop.android.ui.state

import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.model.toIdentity
import com.bestiapop.android.domain.repository.IMusicRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinator for playlist CRUD operations, song assignments, reordering, and detail flows.
 * Keeps [com.bestiapop.android.ui.MusicPlayerViewModel] lean.
 */
class PlaylistCoordinator(
    private val scope: CoroutineScope,
    private val repository: IMusicRepository,
    private val onPlaylistDeleted: (Long) -> Unit = {},
) {
    private val reorderMutex = Mutex()
    private val pendingReorderTargets = ConcurrentHashMap<Long, List<Long>>()
    private val _pendingReorderPlaylistIds = MutableStateFlow<Set<Long>>(emptySet())
    val pendingReorderPlaylistIds: StateFlow<Set<Long>> = _pendingReorderPlaylistIds.asStateFlow()

    fun getPlaylistSongsFlow(playlistId: Long): Flow<List<Song>> = repository.getPlaylistSongsFlow(playlistId)

    fun getPlaylistDetailsFlow(playlistId: Long): Flow<Pair<Playlist, List<Song>>?> = repository.getPlaylistDetailsFlow(playlistId)

    fun getPlaylistPendingTracksFlow(playlistId: Long): Flow<List<PlaylistPendingTrack>> =
        repository.getPlaylistPendingTracksFlow(playlistId)

    fun createPlaylist(
        name: String,
        description: String? = null,
        coverUri: String? = null,
        initialSongIds: List<Long> = emptyList(),
        onCreated: ((Long) -> Unit)? = null,
    ) {
        scope.launch {
            val id = repository.createPlaylist(name, description, coverUri)
            if (initialSongIds.isNotEmpty()) {
                repository.addSongsToPlaylist(id, initialSongIds)
            }
            onCreated?.invoke(id)
        }
    }

    fun updatePlaylist(
        id: Long,
        name: String,
        description: String? = null,
        coverUri: String? = null,
    ) {
        scope.launch {
            repository.updatePlaylist(id, name, description, coverUri)
        }
    }

    fun deletePlaylist(id: Long) {
        onPlaylistDeleted(id)
        scope.launch {
            repository.deletePlaylist(id)
        }
    }

    fun addSongToPlaylist(
        playlistId: Long,
        song: Song,
    ) {
        scope.launch {
            repository.addSongToPlaylist(playlistId, song.id)
        }
    }

    fun addTrackToPlaylist(
        playlistId: Long,
        track: TrackMeta,
    ) {
        if (track is Song) {
            addSongToPlaylist(playlistId, track)
            return
        }
        scope.launch {
            val existingSongs = repository.getPlaylistSongsOrdered(playlistId)
            val existingPending = repository.getPlaylistPendingTracks(playlistId)
            val nextPos =
                maxOf(
                    existingSongs.size,
                    (existingPending.maxOfOrNull { it.position } ?: -1) + 1,
                )
            val alreadyPending =
                existingPending.any {
                    it.artist.equals(track.artist, ignoreCase = true) &&
                        it.title.equals(track.title, ignoreCase = true)
                }
            if (!alreadyPending) {
                repository.addPlaylistPendingTracks(
                    listOf(
                        PlaylistPendingTrack(
                            identity = track.toIdentity(),
                            playlistId = playlistId,
                            position = nextPos,
                        ),
                    ),
                )
            }
        }
    }

    fun createPlaylistWithPendingTrack(
        name: String,
        description: String? = null,
        coverUri: String? = null,
        track: TrackMeta,
        onCreated: ((Long) -> Unit)? = null,
    ) {
        scope.launch {
            val item =
                if (track is Song) {
                    PlayableItem.Local(track)
                } else {
                    PlayableItem.Remote(identity = track.toIdentity())
                }
            val id =
                repository.createPlaylistWithPlayables(
                    name = name,
                    items = listOf(item),
                    description = description,
                    coverUri = coverUri ?: track.artworkUri,
                ) ?: return@launch
            onCreated?.invoke(id)
        }
    }

    fun removeSongFromPlaylist(
        playlistId: Long,
        songId: Long,
    ) {
        scope.launch {
            repository.removeSongFromPlaylist(playlistId, songId)
        }
    }

    fun reorderPlaylistSongs(
        playlistId: Long,
        songIds: List<Long>,
    ) {
        pendingReorderTargets[playlistId] = songIds
        _pendingReorderPlaylistIds.update { it + playlistId }
        scope.launch {
            reorderMutex.withLock {
                while (true) {
                    val latest = pendingReorderTargets.remove(playlistId) ?: break
                    repository.reorderPlaylistSongs(playlistId, latest)
                }
            }
            if (!pendingReorderTargets.containsKey(playlistId)) {
                _pendingReorderPlaylistIds.update { it - playlistId }
            }
        }
    }

    fun runWithPlaylistSongs(
        playlistId: Long,
        action: (List<Song>) -> Unit,
    ) {
        scope.launch {
            val songs = repository.getPlaylistSongsOrdered(playlistId)
            if (songs.isNotEmpty()) {
                action(songs)
            }
        }
    }

    fun runWithPlaylistPlayables(
        playlistId: Long,
        action: (List<PlayableItem>) -> Unit,
    ) {
        scope.launch {
            val playables = repository.getPlaylistPlayables(playlistId)
            if (playables.isNotEmpty()) {
                action(playables)
            }
        }
    }

    fun enrichPlaylistPendingArtworks(playlistId: Long) {
        scope.launch {
            repository.enrichPlaylistPendingArtworks(playlistId)
        }
    }

    fun enrichAllPlaylistsPendingArtworks() {
        scope.launch {
            val playlists = repository.playlistsFlow.first()
            for (p in playlists) {
                repository.enrichPlaylistPendingArtworks(p.id)
            }
        }
    }
}
