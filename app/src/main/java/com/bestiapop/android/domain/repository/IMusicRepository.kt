package com.bestiapop.android.domain.repository

import android.content.IntentSender
import android.net.Uri
import com.bestiapop.android.data.model.AlbumOverride
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.IdentifyApplyFields
import com.bestiapop.android.data.model.IdentifyApplyRequest
import com.bestiapop.android.data.model.IdentifyCandidate
import com.bestiapop.android.data.model.IdentifyProposal
import com.bestiapop.android.data.model.IdentifyResult
import com.bestiapop.android.data.model.IdentifySearchFilters
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.PlayStatsSummary
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Playlist
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.SongPathRef
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.data.util.TagSyncSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/** Scan/import progress: done, total, current file label. */
typealias LibraryScanProgress = (done: Int, total: Int, fileName: String) -> Unit

sealed interface LyricsLookupResult {
    data class Found(
        val lyrics: String,
    ) : LyricsLookupResult

    data object NotFound : LyricsLookupResult

    data object NetworkError : LyricsLookupResult
}

data class PendingDeviceDeleteConfirmation(
    val songs: List<Song>,
    val intentSender: IntentSender,
    val remainingSongs: List<Song> = emptyList(),
)

data class DeviceDeleteOutcome(
    val deletedSongs: List<Song>,
    val pendingConfirmation: PendingDeviceDeleteConfirmation? = null,
    val failedCount: Int = 0,
)

interface IMusicRepository {
    val allSongsFlow: Flow<List<Song>>
    val songPlayStatsFlow: Flow<Map<Long, Long>>
    val songPlayCountsFlow: Flow<Map<Long, Int>>
    val playStatsSummaryFlow: Flow<PlayStatsSummary>
    val albumOverridesFlow: Flow<List<AlbumOverride>>
    val playlistsFlow: Flow<List<Playlist>>

    fun getPlaylistSongsFlow(playlistId: Long): Flow<List<Song>>

    fun getPlaylistDetailsFlow(playlistId: Long): Flow<Pair<Playlist, List<Song>>?>

    suspend fun getPlaylistSongsOrdered(playlistId: Long): List<Song> = getPlaylistSongsFlow(playlistId).first()

    suspend fun scanMediaStore(onProgress: LibraryScanProgress? = null): List<Song>

    /** Indexes audio under public Music/BestiaPop after reinstall (Room wipe). */
    suspend fun resyncAppManagedMusic(onProgress: LibraryScanProgress? = null): List<Song>

    /** SAF folder import. Returns newly inserted songs (with ids). */
    suspend fun scanFolderUri(
        treeUri: Uri,
        onProgress: LibraryScanProgress? = null,
    ): List<Song>

    /** Identity-slim library snapshot (no `lyrics`, no play stamps), same columns as [allSongsFlow]. */
    suspend fun getAllSongsSync(): List<Song>

    /** Lightweight path-only rows (uriString and folderPath), skipping Song entity allocations. */
    suspend fun getAllSongPathRefs(): List<SongPathRef>

    /** Identity-slim rows for [ids]. Empty [ids] → empty list. */
    suspend fun getSongsByIds(ids: List<Long>): List<Song>

    /** Full Room row including `lyrics`. The [allSongsFlow] list is identity-slim. */
    suspend fun getSongById(id: Long): Song?

    suspend fun findSong(meta: TrackMeta): Song? = findSongByArtistTitle(meta.artist, meta.title)

    suspend fun findSongByArtistTitle(
        artist: String,
        title: String,
    ): Song?

    suspend fun saveUploadedSong(song: Song): Long

    suspend fun deleteSongsFromApp(songs: List<Song>)

    suspend fun deleteSongsFromDevice(songs: List<Song>)

    suspend fun deleteSongsFromDeviceConfirmable(songs: List<Song>): DeviceDeleteOutcome {
        deleteSongsFromDevice(songs)
        return DeviceDeleteOutcome(deletedSongs = songs)
    }

    /** Prunes corrupted or zero-duration songs from database. Returns deleted songs. */
    suspend fun pruneUnplayableCorruptSongs(
        throttleDelayMs: Long = 0L,
        onBatchPruned: suspend (List<Song>) -> Unit = {},
    ): List<Song>

    /** Checks if the physical audio file for the given URI / path exists on device storage. */
    fun hasPhysicalFile(
        uriString: String,
        folderPath: String = "",
    ): Boolean

    /**
     * Returns true only when absence of the physical file is confirmed on a mounted, permitted
     * volume (safe to prune from Room without risking SD card unmounts or revoked grants).
     */
    fun canConfirmFileMissing(
        uriString: String,
        folderPath: String = "",
    ): Boolean = !hasPhysicalFile(uriString, folderPath)

    suspend fun enhanceSongMetadataAndLyrics(song: Song)

    /**
     * Ranked online candidates for a library song.
     * May persist a soft cleanup of rip-style tags (`01` / `- Title`) before searching.
     * Songs that already have usable title+artist+album+artwork return
     * [IdentifyProposal.alreadyIdentified] unless [force] is true (manual identify).
     * Song tags are predominant ranking source; [customQuery] replaces the default search text.
     * [filters] refine artist/album/year (Deezer advanced query + ranking boosts).
     * [catalogIndex] + [existingCandidates] page/append for “mostrar más” without reshuffling shown rows.
     * Identify catalog order: ListenBrainz (when [listenBrainzToken] is set) → MusicBrainz →
     * Deezer/iTunes → YouTube. Generic titles are never auto-applied as HIGH without supporting
     * artist/album, but they do not skip ListenBrainz when duration or file tags exist.
     */
    suspend fun proposeSongIdentity(
        song: Song,
        customQuery: String? = null,
        force: Boolean = false,
        listenBrainzToken: String? = null,
        filters: IdentifySearchFilters = IdentifySearchFilters(),
        catalogIndex: Int = 0,
        existingCandidates: List<IdentifyCandidate> = emptyList(),
    ): IdentifyProposal

    /** Persist one identify candidate onto [songId] with optional field selection. */
    suspend fun applySongIdentity(
        songId: Long,
        candidate: IdentifyCandidate,
        fields: IdentifyApplyFields = IdentifyApplyFields.ALL,
    ): IdentifyResult

    /**
     * Persist many identify candidates. Default loops [applySongIdentity].
     */
    suspend fun applySongIdentities(requests: List<IdentifyApplyRequest>): Set<Long> {
        if (requests.isEmpty()) return emptySet()
        val applied = LinkedHashSet<Long>()
        for (request in requests) {
            if (applySongIdentity(request.songId, request.candidate, request.fields) is
                    IdentifyResult.Updated
            ) {
                applied += request.songId
            }
        }
        return applied
    }

    /**
     * Look up artist/album online for a library song with missing/placeholder metadata.
     * Auto-applies only [com.bestiapop.android.data.model.IdentifyConfidence.HIGH] matches
     * (propose + apply) and never overwrites the local title. Medium/low are left
     * unchanged ([IdentifyResult.NoMatch]).
     */
    suspend fun identifySongMetadata(song: Song): IdentifyResult

    suspend fun updateSongDuration(
        songId: Long,
        durationMs: Long,
    )

    suspend fun touchItemLastPlayed(
        item: PlayableItem,
        playedAt: Long = System.currentTimeMillis(),
    )

    suspend fun updateSongMetadata(
        songId: Long,
        title: String,
        artist: String,
        album: String,
        genre: String,
        year: Int = 0,
        trackNumber: Int = 0,
    )

    suspend fun updateSongLyrics(
        songId: Long,
        lyrics: String?,
    )

    /** Local lyrics lookup from Room or local file/companion .lrc. */
    suspend fun findLocalLyrics(song: Song): String?

    /** Save downloaded companion .lrc file next to local song file if possible. */
    suspend fun saveCompanionLrc(
        song: Song,
        lyrics: String,
    ): Boolean

    /** Online lyrics lookup; does not persist. Null if none found. */
    suspend fun fetchSongLyrics(song: Song): String?

    /** Online lyrics lookup distinguishing missing lyrics from transient network errors. */
    suspend fun fetchSongLyricsResult(song: Song): LyricsLookupResult =
        fetchSongLyrics(song)
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
            ?.let(LyricsLookupResult::Found)
            ?: LyricsLookupResult.NotFound

    /** Persist album-level override only (does not rewrite songs). */
    suspend fun upsertAlbumOverride(override: AlbumOverride)

    /**
     * Persist album override and rewrite artist/album/genre/year/artwork on all songs
     * currently under [AlbumOverride.albumKey].
     */
    suspend fun updateAlbumMetadataPropagateToSongs(override: AlbumOverride)

    /**
     * Cover-only change for [albumKey]: updates the override artwork and the songs' artwork,
     * leaving artist/genre/year untouched (a cover change is not a metadata edit).
     */
    suspend fun setAlbumArtwork(
        albumKey: String,
        artworkUri: String?,
    )

    /**
     * Artist-scoped overload for cover-only updates so homonymous albums by different
     * artists do not overwrite each other's track artwork.
     */
    suspend fun setAlbumArtwork(
        albumKey: String,
        artworkUri: String?,
        artistHint: String?,
    ) = setAlbumArtwork(albumKey, artworkUri)

    /**
     * Search online albums (Deezer / iTunes) by query.
     */
    suspend fun searchAlbums(query: String): List<CatalogAlbum> = emptyList()

    /**
     * Move all songs under [sourceAlbumKey] into [targetAlbumKey], rewriting their
     * album/artist/genre/year/artwork to match the effective metadata of the target album.
     * Deletes the source album override; leaves the target override untouched.
     */
    suspend fun mergeAlbumInto(
        sourceAlbumKey: String,
        targetAlbumKey: String,
    )

    suspend fun loadKnownAlbumTracks(
        artist: String,
        album: String,
        fetchCatalog: Boolean = true,
    ): com.bestiapop.android.domain.util.KnownAlbumTracks?

    suspend fun loadLibraryKnownAlbums(): List<com.bestiapop.android.domain.util.KnownAlbumTracks> = emptyList()

    suspend fun getAlbumOverride(albumKey: String): AlbumOverride?

    fun extractAndSaveEmbeddedArtwork(
        audioPathOrUri: String,
        identifier: String,
    ): String?

    fun savePlaylistCoverImage(sourceUriStr: String?): String?

    fun saveAlbumCoverImage(sourceUriStr: String?): String?

    suspend fun createPlaylist(
        name: String,
        description: String? = null,
        coverUri: String? = null,
    ): Long

    suspend fun updatePlaylist(
        id: Long,
        name: String,
        description: String? = null,
        coverUri: String? = null,
    )

    suspend fun deletePlaylist(id: Long)

    suspend fun addSongToPlaylist(
        playlistId: Long,
        songId: Long,
    )

    suspend fun addSongToPlaylist(
        playlistId: Long,
        songId: Long,
        position: Int,
    ) {
        addSongToPlaylist(playlistId, songId)
    }

    suspend fun addSongsToPlaylist(
        playlistId: Long,
        songIds: List<Long>,
    ) {
        songIds.forEach { addSongToPlaylist(playlistId, it) }
    }

    suspend fun removeSongFromPlaylist(
        playlistId: Long,
        songId: Long,
    )

    suspend fun reorderPlaylistSongs(
        playlistId: Long,
        songIds: List<Long>,
    ) {}

    suspend fun getMaxPositionInPlaylist(playlistId: Long): Int = -1

    /**
     * Level 1: Links local items as song cross-refs and persists remote items as pending tracks
     * inside an existing playlist [playlistId].
     */
    suspend fun addPlayablesToPlaylist(
        playlistId: Long,
        items: List<PlayableItem>,
        startPosition: Int = 0,
    ) {
        if (items.isEmpty()) return
        val pending = ArrayList<PlaylistPendingTrack>()
        items.forEachIndexed { index, item ->
            val position = startPosition + index
            when (item) {
                is PlayableItem.Local -> {
                    addSongToPlaylist(playlistId, item.song.id, position = position)
                }

                is PlayableItem.Remote -> {
                    pending.add(
                        PlaylistPendingTrack(
                            identity =
                                item.identity.copy(
                                    artworkUri = item.artworkUri?.takeIf(String::isNotBlank) ?: item.identity.artworkUri,
                                ),
                            playlistId = playlistId,
                            recordingMbid = item.recordingMbid,
                            position = position,
                        ),
                    )
                }
            }
        }
        if (pending.isNotEmpty()) {
            addPlaylistPendingTracks(pending)
        }
    }

    /**
     * Level 2: Creates a playlist and populates it with mixed local and remote playables.
     * Local items are linked as song references; remote items are saved as pending tracks.
     *
     * @return new playlist id, or null if [items] is empty and [allowEmpty] is false
     */
    suspend fun createPlaylistWithPlayables(
        name: String,
        items: List<PlayableItem>,
        description: String? = null,
        coverUri: String? = null,
        allowEmpty: Boolean = false,
    ): Long? {
        if (items.isEmpty() && !allowEmpty) return null
        val effectiveCover =
            coverUri?.takeIf(String::isNotBlank)
                ?: items.firstArtworkUri()
        val playlistId =
            createPlaylist(
                name = name,
                description = description,
                coverUri = effectiveCover,
            )
        addPlayablesToPlaylist(playlistId, items)
        return playlistId
    }

    /** Playlist ids that currently contain [songId]. */
    suspend fun getPlaylistIdsForSong(songId: Long): List<Long>

    /** Song ids that share at least one playlist with [songId] (for local radio scoring). */
    suspend fun getCoPlaylistSongIds(songId: Long): Set<Long>

    fun getPlaylistPendingTracksFlow(playlistId: Long): Flow<List<PlaylistPendingTrack>>

    suspend fun getPlaylistPendingTracks(playlistId: Long): List<PlaylistPendingTrack> = emptyList()

    suspend fun getPlaylistPlayables(playlistId: Long): List<PlayableItem> = emptyList()

    suspend fun addPlaylistPendingTracks(tracks: List<PlaylistPendingTrack>)

    suspend fun removePlaylistPendingTrack(
        playlistId: Long,
        artist: String,
        title: String,
    )

    suspend fun enrichPlaylistPendingArtworks(playlistId: Long) {}

    suspend fun rematchPlaylistPendingTracks(playlistId: Long) {}

    suspend fun getPersistedArtistPhotos(): Map<String, String> = emptyMap()

    suspend fun saveArtistPhotoUri(
        artistName: String,
        photoUri: String,
    ) {}

    suspend fun downloadAndSaveOnlineTrack(
        track: OnlineCatalogTrack,
        onProgress: ((com.bestiapop.android.data.model.DownloadPhase) -> Unit)? = null,
        conflictPolicy: com.bestiapop.android.data.model.DownloadConflictPolicy? = null,
    ): Song

    /**
     * Write Room metadata into local writable audio files (BestiaPop path).
     * Skips content:// and unsupported formats. [onProgress] is (done, total, fileLabel).
     */
    suspend fun syncTagsToFiles(onProgress: LibraryScanProgress? = null): TagSyncSummary

    suspend fun saveAlbumTracksToLibrary(
        albumTitle: String,
        artistName: String,
        coverUrl: String?,
        year: Int,
        genre: String,
        tracks: List<com.bestiapop.android.data.model.CatalogTrackCandidate>,
    ): List<Song>

    suspend fun removeSavedAlbumFromLibrary(
        albumName: String,
        artistName: String,
    ): Int

    suspend fun getSongsForArtist(artistName: String): List<Song> = emptyList()

    suspend fun getSongsForGenre(genreName: String): List<Song> = emptyList()

    suspend fun getAlbumsForArtist(artistName: String): List<String> = emptyList()
}
