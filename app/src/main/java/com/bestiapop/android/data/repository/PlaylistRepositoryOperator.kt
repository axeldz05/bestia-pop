package com.bestiapop.android.data.repository

import androidx.core.net.toUri
import com.bestiapop.android.data.db.MusicDao
import com.bestiapop.android.data.db.PlaylistEntity
import com.bestiapop.android.data.db.PlaylistSongCrossRef
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.domain.util.SingleFlightGroup
import com.bestiapop.android.domain.util.TrackMatchKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

internal class PlaylistRepositoryOperator(
    private val musicDao: MusicDao,
    private val metadataSource: RepositoryMetadataSource,
    private val savePlaylistCoverImage: (String?) -> String?,
) {
    private val enrichArtworkSingleFlight = SingleFlightGroup<Long, Unit>()

    fun getPlaylistSongsFlow(playlistId: Long): Flow<List<Song>> = musicDao.getPlaylistSongsOrderedFlow(playlistId)

    fun getPlaylistDetailsFlow(playlistId: Long): Flow<Pair<Playlist, List<Song>>?> =
        combine(
            musicDao.getPlaylistByIdFlow(playlistId),
            musicDao.getPlaylistSongsOrderedFlow(playlistId),
            musicDao.getPlaylistPendingTracksFlow(playlistId),
        ) { entity, songs, pendingEntities ->
            if (entity == null) {
                null
            } else {
                val pending = pendingEntities.map { it.toPendingTrack() }
                val explicitCover = entity.coverUri?.takeIf(String::isNotBlank)
                val effectiveCover =
                    explicitCover
                        ?: songs.firstArtworkUri()
                        ?: pending.firstArtworkUri()
                val playlist =
                    Playlist(
                        id = entity.playlistId,
                        name = entity.name,
                        description = entity.description,
                        coverUri = effectiveCover,
                        explicitCoverUri = explicitCover,
                        songCount = songs.size + pending.size,
                        createdAt = entity.createdAt,
                    )
                Pair(playlist, songs)
            }
        }

    suspend fun getPlaylistSongsOrdered(playlistId: Long): List<Song> =
        withContext(Dispatchers.IO) {
            musicDao.getPlaylistSongsOrdered(playlistId)
        }

    suspend fun createPlaylist(
        name: String,
        description: String?,
        coverUri: String?,
    ): Long =
        withContext(Dispatchers.IO) {
            val savedCover = savePlaylistCoverImage(coverUri)
            musicDao.insertPlaylist(
                PlaylistEntity(
                    name = name,
                    description = description?.ifBlank { null },
                    coverUri = savedCover,
                ),
            )
        }

    suspend fun updatePlaylist(
        id: Long,
        name: String,
        description: String?,
        coverUri: String?,
    ) = withContext(Dispatchers.IO) {
        val existing = musicDao.getPlaylistById(id) ?: return@withContext
        val previousExplicitCover = existing.coverUri?.takeIf(String::isNotBlank)
        val cleanRequested = coverUri?.takeIf(String::isNotBlank)
        val savedCover =
            if (cleanRequested != null && cleanRequested != previousExplicitCover) {
                savePlaylistCoverImage(cleanRequested)
            } else {
                cleanRequested
            }
        val updated =
            existing.copy(
                name = name,
                description = description?.ifBlank { null },
                coverUri = savedCover,
            )
        musicDao.updatePlaylist(updated)
        if (previousExplicitCover != null && previousExplicitCover != savedCover) {
            deleteUnusedManagedCoverFile(previousExplicitCover)
        }
    }

    suspend fun deletePlaylist(id: Long) =
        withContext(Dispatchers.IO) {
            val existingCover = musicDao.getPlaylistById(id)?.coverUri?.takeIf(String::isNotBlank)
            musicDao.deletePlaylistWithRefs(id)
            if (existingCover != null) {
                deleteUnusedManagedCoverFile(existingCover)
            }
        }

    suspend fun getMaxPositionInPlaylist(playlistId: Long): Int =
        withContext(Dispatchers.IO) {
            musicDao.getMaxPositionInPlaylist(playlistId) ?: -1
        }

    suspend fun addSongToPlaylist(
        playlistId: Long,
        songId: Long,
        position: Int? = null,
    ) = withContext(Dispatchers.IO) {
        musicDao.appendSongToPlaylistTransaction(playlistId, songId, position)
    }

    suspend fun addSongsToPlaylist(
        playlistId: Long,
        songIds: List<Long>,
    ) = withContext(Dispatchers.IO) {
        musicDao.appendSongsToPlaylistTransaction(playlistId, songIds)
    }

    private suspend fun deleteUnusedManagedCoverFile(coverUri: String) {
        if (!coverUri.contains("playlist_covers")) return
        if (musicDao.countPlaylistsWithCover(coverUri) > 0) return
        val path =
            if (coverUri.startsWith("file:")) {
                runCatching { coverUri.toUri().path }.getOrNull()
            } else {
                coverUri
            } ?: return
        val file = File(path)
        if (file.parentFile?.name == "playlist_covers" && file.exists()) {
            file.delete()
        }
    }

    suspend fun removeSongFromPlaylist(
        playlistId: Long,
        songId: Long,
    ) = withContext(Dispatchers.IO) {
        musicDao.removeSongFromPlaylist(playlistId, songId)
    }

    suspend fun reorderPlaylistSongs(
        playlistId: Long,
        songIds: List<Long>,
    ) = withContext(Dispatchers.IO) {
        musicDao.reorderPlaylistSongs(playlistId, songIds)
    }

    suspend fun getPlaylistIdsForSong(songId: Long): List<Long> =
        withContext(Dispatchers.IO) {
            musicDao.getPlaylistIdsForSong(songId)
        }

    suspend fun getCoPlaylistSongIds(songId: Long): Set<Long> =
        withContext(Dispatchers.IO) {
            musicDao.getCoPlaylistSongIds(songId).toSet()
        }

    fun getPlaylistPendingTracksFlow(playlistId: Long): Flow<List<PlaylistPendingTrack>> =
        musicDao.getPlaylistPendingTracksFlow(playlistId).map { list ->
            list.map { it.toPendingTrack() }
        }

    suspend fun getPlaylistPendingTracks(playlistId: Long): List<PlaylistPendingTrack> =
        withContext(Dispatchers.IO) {
            musicDao.getPlaylistPendingTracks(playlistId).map { it.toPendingTrack() }
        }

    suspend fun addPlaylistPendingTracks(tracks: List<PlaylistPendingTrack>) =
        withContext(Dispatchers.IO) {
            if (tracks.isEmpty()) return@withContext
            musicDao.insertPlaylistPendingTracks(tracks.map { it.toEntity() })
        }

    suspend fun removePlaylistPendingTrack(
        playlistId: Long,
        artist: String,
        title: String,
    ) = withContext(Dispatchers.IO) {
        val targetKey = TrackMatchKeys.matchKey(artist, title)
        if (targetKey.isEmpty()) {
            musicDao.deletePlaylistPendingTrackByArtistTitle(playlistId, artist, title)
            return@withContext
        }
        val rows = musicDao.getPlaylistPendingTracks(playlistId)
        val matchingIds =
            rows
                .filter { TrackMatchKeys.matchKey(it.artist, it.title) == targetKey }
                .map { it.id }
        if (matchingIds.isNotEmpty()) {
            matchingIds.forEach { musicDao.deletePlaylistPendingTrackById(it) }
        } else {
            musicDao.deletePlaylistPendingTrackByArtistTitle(playlistId, artist, title)
        }
    }

    suspend fun updatePlaylistPendingTrackArtwork(
        id: Long,
        artworkUri: String,
    ) = withContext(Dispatchers.IO) {
        musicDao.updatePlaylistPendingTrackArtwork(id, artworkUri)
    }

    suspend fun rematchPlaylistPendingTracks(playlistId: Long) =
        withContext(Dispatchers.IO) {
            val allPending = musicDao.getPlaylistPendingTracks(playlistId)
            if (allPending.isEmpty()) return@withContext
            val library = musicDao.getIdentitySongs()
            val index = TrackMatchKeys.buildLibraryIndex(library)
            val existingSongIds = musicDao.getPlaylistSongsOrdered(playlistId).mapTo(HashSet()) { it.id }
            val maxExistingPos = musicDao.getMaxPositionInPlaylist(playlistId) ?: -1
            var nextPos = maxExistingPos + 1
            val refsToAdd = ArrayList<PlaylistSongCrossRef>()
            val idsToDelete = ArrayList<Long>()

            for (pending in allPending) {
                val local = TrackMatchKeys.lookupLocalSong(index, pending.toPendingTrack().identity)
                if (local != null && !local.isRemote) {
                    if (existingSongIds.add(local.id)) {
                        val targetPos = if (pending.position >= 0) pending.position else nextPos++
                        refsToAdd.add(PlaylistSongCrossRef(playlistId = playlistId, songId = local.id, position = targetPos))
                    }
                    idsToDelete.add(pending.id)
                }
            }
            musicDao.rematchPendingTracksTransaction(refsToAdd, idsToDelete)
        }

    suspend fun enrichPlaylistPendingArtworks(playlistId: Long) =
        enrichArtworkSingleFlight.run(playlistId) {
            withContext(Dispatchers.IO) {
                rematchPlaylistPendingTracks(playlistId)
                val allPending = musicDao.getPlaylistPendingTracks(playlistId)
                val pendingWithoutArtwork =
                    allPending.filter {
                        it.artworkUri.isNullOrBlank() || it.artworkUri.equals("null", ignoreCase = true)
                    }
                if (pendingWithoutArtwork.isEmpty()) return@withContext

                val semaphore = Semaphore(4)
                coroutineScope {
                    pendingWithoutArtwork.forEach { track ->
                        launch {
                            semaphore.withPermit {
                                val artUrl = metadataSource.fetchTrackArtwork(track.toPendingTrack())
                                if (!artUrl.isNullOrBlank()) {
                                    musicDao.updatePlaylistPendingTrackArtwork(track.id, artUrl)
                                }
                            }
                        }
                    }
                }
            }
        }
}
