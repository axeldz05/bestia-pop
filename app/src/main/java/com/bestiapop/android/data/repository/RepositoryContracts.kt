package com.bestiapop.android.data.repository

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.room.withTransaction
import com.bestiapop.android.data.db.AppDatabase
import com.bestiapop.android.data.db.PlaylistPendingTrackEntity
import com.bestiapop.android.data.listenbrainz.LbApiResult
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.PlaylistPendingTrack
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.data.model.toListenBrainzCatalogTrack
import com.bestiapop.android.data.network.ListenBrainzClient
import com.bestiapop.android.data.network.MetadataFetcher
import com.bestiapop.android.data.stream.StreamResolver
import com.bestiapop.android.data.util.AudioPersistRef
import com.bestiapop.android.data.util.CrashReporter
import com.bestiapop.android.data.util.MusicFileStore
import com.bestiapop.android.data.util.StorageUtils
import com.bestiapop.android.domain.repository.LibraryScanProgress
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val SCAN_FILE_PARALLEL = 4

internal class ScanProgressTicker(
    private val total: Int,
    private val onProgress: LibraryScanProgress?,
) {
    private val done = AtomicInteger(0)

    fun tick(fileName: String) {
        onProgress?.invoke(done.incrementAndGet(), total, fileName)
    }
}

/**
 * Internal I/O seam used by repository integration tests. Production still delegates every
 * operation to the single [MusicFileStore] implementation.
 */
internal interface RepositoryFileStore {
    fun canonicalize(
        uriString: String,
        folderPath: String = "",
    ): AudioPersistRef

    fun applyDataSource(
        retriever: MediaMetadataRetriever,
        ref: AudioPersistRef,
    )

    fun applyDataSource(
        extractor: android.media.MediaExtractor,
        ref: AudioPersistRef,
    )

    fun applyDataSource(
        player: android.media.MediaPlayer,
        ref: AudioPersistRef,
    )

    fun prepareWrite(displayName: String): StorageUtils.PendingWrite

    fun delete(ref: AudioPersistRef)

    fun deleteUserConfirmed(
        songs: List<com.bestiapop.android.data.model.Song>,
    ): com.bestiapop.android.domain.repository.DeviceDeleteOutcome {
        songs.forEach { song -> delete(canonicalize(song.uriString, song.folderPath)) }
        return com.bestiapop.android.domain.repository
            .DeviceDeleteOutcome(deletedSongs = songs)
    }

    fun listManaged(): List<File>

    fun writableFile(
        uriString: String,
        folderPath: String = "",
    ): File?

    fun readableFile(
        uriString: String,
        folderPath: String = "",
    ): File?

    fun hasPhysicalFile(
        uriString: String,
        folderPath: String = "",
    ): Boolean

    fun isAccessPermissionDenied(
        uriString: String,
        folderPath: String = "",
    ): Boolean = false

    fun canConfirmFileMissing(
        uriString: String,
        folderPath: String = "",
    ): Boolean = !hasPhysicalFile(uriString, folderPath)
}

internal class AndroidRepositoryFileStore(
    private val delegate: MusicFileStore,
) : RepositoryFileStore {
    override fun canonicalize(
        uriString: String,
        folderPath: String,
    ): AudioPersistRef = delegate.canonicalize(uriString, folderPath)

    override fun applyDataSource(
        retriever: MediaMetadataRetriever,
        ref: AudioPersistRef,
    ) = delegate.applyDataSource(retriever, ref)

    override fun applyDataSource(
        extractor: android.media.MediaExtractor,
        ref: AudioPersistRef,
    ) = delegate.applyDataSource(extractor, ref)

    override fun applyDataSource(
        player: android.media.MediaPlayer,
        ref: AudioPersistRef,
    ) = delegate.applyDataSource(player, ref)

    override fun prepareWrite(displayName: String): StorageUtils.PendingWrite = delegate.prepareWrite(displayName)

    override fun delete(ref: AudioPersistRef) = delegate.delete(ref)

    override fun deleteUserConfirmed(songs: List<com.bestiapop.android.data.model.Song>) = delegate.deleteUserConfirmed(songs)

    override fun listManaged(): List<File> = delegate.listManaged()

    override fun writableFile(
        uriString: String,
        folderPath: String,
    ): File? = delegate.writableFile(uriString, folderPath)

    override fun readableFile(
        uriString: String,
        folderPath: String,
    ): File? = delegate.readableFile(uriString, folderPath)

    override fun hasPhysicalFile(
        uriString: String,
        folderPath: String,
    ): Boolean = delegate.hasPhysicalFile(uriString, folderPath)

    override fun isAccessPermissionDenied(
        uriString: String,
        folderPath: String,
    ): Boolean = delegate.isAccessPermissionDenied(uriString, folderPath)

    override fun canConfirmFileMissing(
        uriString: String,
        folderPath: String,
    ): Boolean = delegate.canConfirmFileMissing(uriString, folderPath)
}

/** Network metadata seam; keeps repository tests hermetic without changing production behavior. */
internal interface RepositoryMetadataSource {
    suspend fun fetchAlbumArtUrl(
        artist: String,
        titleOrAlbum: String,
    ): String?

    suspend fun fetchTrackArtwork(track: TrackMeta): String? {
        val query = track.album.takeIf { it.isNotBlank() && !it.equals("Unknown Album", ignoreCase = true) } ?: track.title
        var art = fetchAlbumArtUrl(track.artist, query)
        if (art.isNullOrBlank() && query != track.title && track.title.isNotBlank()) {
            art = fetchAlbumArtUrl(track.artist, track.title)
        }
        return art
    }

    suspend fun fetchLyrics(
        artist: String,
        title: String,
    ): String?

    suspend fun fetchLyricsResult(
        artist: String,
        title: String,
    ): com.bestiapop.android.domain.repository.LyricsLookupResult =
        fetchLyrics(artist, title)
            ?.trim()
            ?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
            ?.let(com.bestiapop.android.domain.repository.LyricsLookupResult::Found)
            ?: com.bestiapop.android.domain.repository.LyricsLookupResult.NotFound

    suspend fun fetchTrackDurationMs(
        artist: String,
        title: String,
    ): Long

    suspend fun fetchFullTrackMetadata(
        artist: String,
        title: String,
    ): TrackIdentity?

    suspend fun searchOnlineCatalog(
        query: String,
        limit: Int = 25,
        index: Int = 0,
    ): List<OnlineCatalogTrack>

    /** iTunes + YouTube when Deezer already returned unrelated hits. */
    suspend fun searchIdentifyFallbacks(
        query: String,
        limit: Int = 25,
        durationMs: Long = 0L,
    ): List<OnlineCatalogTrack> = emptyList()

    suspend fun searchAlbums(query: String): List<CatalogAlbum> = emptyList()

    suspend fun fetchAlbumTracks(
        albumId: String,
        albumTitle: String,
        artistName: String,
        coverUrl: String?,
    ): List<OnlineCatalogTrack> = emptyList()

    /** MusicBrainz WS2 recording search (identify). */
    suspend fun searchMusicBrainzRecordings(
        query: String,
        durationMs: Long = 0L,
        limit: Int = 25,
    ): List<OnlineCatalogTrack> = emptyList()

    /** ListenBrainz metadata lookup. Null on miss/error. */
    suspend fun lookupListenBrainzIdentifyTrack(
        artist: String,
        title: String,
        releaseName: String?,
        token: String,
    ): OnlineCatalogTrack? = null
}

internal object ProductionRepositoryMetadataSource : RepositoryMetadataSource {
    override suspend fun fetchAlbumArtUrl(
        artist: String,
        titleOrAlbum: String,
    ): String? = MetadataFetcher.fetchAlbumArtUrl(artist, titleOrAlbum)

    override suspend fun fetchTrackArtwork(track: TrackMeta): String? = MetadataFetcher.fetchTrackArtwork(track)

    override suspend fun fetchLyrics(
        artist: String,
        title: String,
    ): String? = MetadataFetcher.fetchLyrics(artist, title)

    override suspend fun fetchLyricsResult(
        artist: String,
        title: String,
    ): com.bestiapop.android.domain.repository.LyricsLookupResult = MetadataFetcher.fetchLyricsResult(artist, title)

    override suspend fun fetchTrackDurationMs(
        artist: String,
        title: String,
    ): Long = MetadataFetcher.fetchTrackDurationMs(artist, title)

    override suspend fun fetchFullTrackMetadata(
        artist: String,
        title: String,
    ): TrackIdentity? = MetadataFetcher.fetchFullTrackMetadata(artist, title)

    override suspend fun searchOnlineCatalog(
        query: String,
        limit: Int,
        index: Int,
    ): List<OnlineCatalogTrack> = MetadataFetcher.searchOnlineCatalog(query, limit, index)

    override suspend fun searchIdentifyFallbacks(
        query: String,
        limit: Int,
        durationMs: Long,
    ): List<OnlineCatalogTrack> = MetadataFetcher.searchIdentifyFallbacks(query, limit, durationMs)

    override suspend fun searchAlbums(query: String): List<CatalogAlbum> = MetadataFetcher.searchAlbums(query)

    override suspend fun fetchAlbumTracks(
        albumId: String,
        albumTitle: String,
        artistName: String,
        coverUrl: String?,
    ): List<OnlineCatalogTrack> =
        MetadataFetcher
            .fetchAlbumTrackCandidates(albumId, albumTitle, artistName, coverUrl)
            .mapNotNull { it.currentTrack }

    override suspend fun searchMusicBrainzRecordings(
        query: String,
        durationMs: Long,
        limit: Int,
    ): List<OnlineCatalogTrack> =
        try {
            com.bestiapop.android.data.network.MusicBrainzClient.searchRecordings(
                query = query,
                durationMs = durationMs.takeIf { it > 0L },
                limit = limit,
            )
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }

    override suspend fun lookupListenBrainzIdentifyTrack(
        artist: String,
        title: String,
        releaseName: String?,
        token: String,
    ): OnlineCatalogTrack? {
        val lookup =
            when (
                val result =
                    ListenBrainzClient.lookupRecordingMetadata(
                        artistName = artist,
                        recordingName = title,
                        token = token,
                        releaseName = releaseName,
                    )
            ) {
                is LbApiResult.Success -> {
                    result.data
                }

                is LbApiResult.Failure -> {
                    if (result.isNetworkError) {
                        CrashReporter.log("identify_phase=lb_lookup network_error")
                    }
                    return null
                }
            }
        val mbid = lookup.recordingMbid?.trim().orEmpty()
        if (mbid.isEmpty()) return null
        val metaByMbid =
            when (
                val result = ListenBrainzClient.fetchRecordingMetadata(listOf(mbid), token)
            ) {
                is LbApiResult.Success -> {
                    result.data
                }

                is LbApiResult.Failure -> {
                    if (result.isNetworkError) {
                        CrashReporter.log("identify_phase=lb_metadata network_error")
                    }
                    return null
                }
            }
        val recording = metaByMbid[mbid] ?: metaByMbid.values.firstOrNull() ?: return null
        return recording.identity.toListenBrainzCatalogTrack(recording.recordingMbid)
    }
}

/**
 * OkHttp's blocking execute is not coroutine-aware. Keep cancellation wired to [okhttp3.Call.cancel]
 * for the entire response-body copy so cancelling a download closes the socket and releases the
 * partial file cleanup path immediately.
 */
internal suspend fun <T> okhttp3.Call.useCancellable(block: (okhttp3.Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        try {
            val value = execute().use(block)
            continuation.resume(value)
        } catch (error: Throwable) {
            continuation.resumeWithException(error)
        }
    }

internal fun PlaylistPendingTrackEntity.toPendingTrack() =
    PlaylistPendingTrack(
        identity =
            TrackIdentity(
                title = title,
                artist = artist,
                album = releaseName.orEmpty(),
                artworkUri = artworkUri,
                trackNumber = trackNumber,
            ),
        id = id,
        playlistId = playlistId,
        recordingMbid = recordingMbid,
        position = position,
    )

internal fun PlaylistPendingTrack.toEntity() =
    PlaylistPendingTrackEntity(
        id = id,
        playlistId = playlistId,
        title = title,
        artist = artist,
        releaseName = album.takeIf { it.isNotBlank() },
        trackNumber = trackNumber,
        recordingMbid = recordingMbid,
        artworkUri = artworkUri,
        position = position,
    )

internal const val IDENTITY_SONG_ID_CHUNK = 500
internal const val PRUNE_BATCH_SIZE = 10

internal data class MusicRepositoryDependencies(
    val db: AppDatabase,
    val streamResolver: StreamResolver,
    val audioStore: RepositoryFileStore,
    val downloadCallFactory: okhttp3.Call.Factory,
    val metadataSource: RepositoryMetadataSource,
    val downloadRetryDelay: suspend (Long) -> Unit,
)

internal fun productionDependencies(context: Context) =
    MusicRepositoryDependencies(
        db = AppDatabase.getDatabase(context),
        streamResolver = StreamResolver(),
        audioStore = AndroidRepositoryFileStore(MusicFileStore(context)),
        downloadCallFactory = com.bestiapop.android.data.network.HttpClients.transfer,
        metadataSource = ProductionRepositoryMetadataSource,
        downloadRetryDelay = { millis -> delay(millis) },
    )

internal class RepositoryIdentityCache(
    private val musicDao: com.bestiapop.android.data.db.MusicDao,
) {
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private var identityLibrary: List<com.bestiapop.android.data.model.Song>? = null
    private var cachedLibraryArtists: List<String>? = null
    private var cachedKnownAlbums: List<com.bestiapop.android.domain.util.KnownAlbumTracks>? = null

    suspend fun getSongs(): List<com.bestiapop.android.data.model.Song> =
        mutex.withLock {
            identityLibrary?.let { return@withLock it }
            val loaded = musicDao.getIdentitySongs()
            identityLibrary = loaded
            loaded
        }

    suspend fun getArtists(): List<String> =
        mutex.withLock {
            cachedLibraryArtists?.let { return@withLock it }
            val songs = identityLibrary ?: musicDao.getIdentitySongs().also { identityLibrary = it }
            val artists = songs.map { it.artist }.distinct()
            cachedLibraryArtists = artists
            artists
        }

    suspend fun getKnownAlbums(): List<com.bestiapop.android.domain.util.KnownAlbumTracks> =
        mutex.withLock {
            cachedKnownAlbums?.let { return@withLock it }
            val songs = identityLibrary ?: musicDao.getIdentitySongs().also { identityLibrary = it }
            val albums =
                com.bestiapop.android.domain.util
                    .knownAlbumsFromLibrary(songs)
            cachedKnownAlbums = albums
            albums
        }

    suspend fun remember(updated: List<com.bestiapop.android.data.model.Song>) {
        if (updated.isEmpty()) return
        mutex.withLock {
            val cache = identityLibrary?.toMutableList() ?: return@withLock
            for (song in updated) {
                val slim = song.copy(lyrics = null)
                val index = cache.indexOfFirst { it.id == slim.id }
                if (index >= 0) cache[index] = slim else cache.add(slim)
            }
            identityLibrary = cache
            cachedLibraryArtists = null
            cachedKnownAlbums = null
        }
    }

    suspend fun remember(updated: com.bestiapop.android.data.model.Song) = remember(listOf(updated))

    suspend fun invalidate() {
        mutex.withLock {
            identityLibrary = null
            cachedLibraryArtists = null
            cachedKnownAlbums = null
        }
    }

    suspend fun findSong(meta: com.bestiapop.android.data.model.TrackMeta): com.bestiapop.android.data.model.Song? {
        if (meta.artist.isBlank() && meta.title.isBlank()) return null
        val songs = getSongs()
        val index =
            com.bestiapop.android.domain.util.TrackMatchKeys
                .buildLibraryIndex(songs)
        return com.bestiapop.android.domain.util.TrackMatchKeys
            .lookupLocalSong(index, meta)
    }

    suspend fun findSongByArtistTitle(
        artist: String,
        title: String,
    ): com.bestiapop.android.data.model.Song? =
        findSong(
            com.bestiapop.android.data.model
                .TrackIdentity(title = title, artist = artist),
        )
}

internal suspend fun syncSongsRelations(
    db: AppDatabase,
    musicDao: com.bestiapop.android.data.db.MusicDao,
    songs: List<com.bestiapop.android.data.model.Song>,
) {
    if (songs.isEmpty()) return
    val candidateArtists =
        com.bestiapop.android.domain.util.MetadataSplitter.buildCandidateArtists(
            songs,
            { it.artist },
            com.bestiapop.android.domain.util.IdentifyRanking::isPlaceholderArtist,
        )
    db.withTransaction {
        val allArtistsMap = musicDao.getAllArtists().associateBy { it.normalizedName }.toMutableMap()
        val allGenresMap = musicDao.getAllGenres().associateBy { it.normalizedName }.toMutableMap()

        val newArtistsToInsert = mutableListOf<com.bestiapop.android.data.db.ArtistEntity>()
        val newGenresToInsert = mutableListOf<com.bestiapop.android.data.db.GenreEntity>()

        class SongParsedTokens(
            val songId: Long,
            val albumKey: String,
            val artistKeys: List<String>,
            val genreKeys: List<String>,
        )

        val parsedSongs = ArrayList<SongParsedTokens>(songs.size)
        val seenNewArtistKeys = mutableSetOf<String>()
        val seenNewGenreKeys = mutableSetOf<String>()

        for (song in songs) {
            val songId = song.id
            if (songId <= 0L) continue

            val artistTokens =
                com.bestiapop.android.domain.util.MetadataSplitter
                    .splitArtists(song.artist, candidateArtists)
            val artistKeys = mutableListOf<String>()
            val songArtistKeys = mutableSetOf<String>()
            for (token in artistTokens) {
                val identityKey =
                    com.bestiapop.android.domain.util.MetadataSplitter
                        .artistIdentityKey(token)
                if (songArtistKeys.add(identityKey)) {
                    artistKeys.add(identityKey)
                    val existing = allArtistsMap[identityKey]
                    if (existing != null) {
                        val preferred =
                            com.bestiapop.android.domain.util.MetadataSplitter.preferredArtistDisplayName(
                                listOf(existing.name, token),
                            )
                        if (preferred != existing.name) {
                            musicDao.updateArtistName(existing.id, preferred)
                            allArtistsMap[identityKey] = existing.copy(name = preferred)
                        }
                    } else if (seenNewArtistKeys.add(identityKey)) {
                        newArtistsToInsert.add(
                            com.bestiapop.android.data.db
                                .ArtistEntity(name = token, normalizedName = identityKey),
                        )
                    }
                }
            }

            val genreTokens =
                com.bestiapop.android.domain.util.MetadataSplitter
                    .splitGenres(song.genre)
            val genreKeys = mutableListOf<String>()
            val songGenreKeys = mutableSetOf<String>()
            for (token in genreTokens) {
                val identityKey =
                    com.bestiapop.android.domain.util.MetadataSplitter
                        .genreIdentityKey(token)
                if (songGenreKeys.add(identityKey)) {
                    genreKeys.add(identityKey)
                    val existing = allGenresMap[identityKey]
                    if (existing != null) {
                        val preferred =
                            com.bestiapop.android.domain.util.MetadataSplitter.preferredGenreDisplayName(
                                listOf(existing.name, token),
                            )
                        if (preferred != existing.name) {
                            musicDao.updateGenreName(existing.id, preferred)
                            allGenresMap[identityKey] = existing.copy(name = preferred)
                        }
                    } else if (seenNewGenreKeys.add(identityKey)) {
                        newGenresToInsert.add(
                            com.bestiapop.android.data.db
                                .GenreEntity(name = token, normalizedName = identityKey),
                        )
                    }
                }
            }

            val albumKey =
                com.bestiapop.android.domain.util
                    .albumIdentityKey(song.album)
            parsedSongs.add(SongParsedTokens(songId, albumKey, artistKeys, genreKeys))
        }

        if (newArtistsToInsert.isNotEmpty()) {
            musicDao.insertArtists(newArtistsToInsert)
            allArtistsMap.clear()
            allArtistsMap.putAll(musicDao.getAllArtists().associateBy { it.normalizedName })
        }

        if (newGenresToInsert.isNotEmpty()) {
            musicDao.insertGenres(newGenresToInsert)
            allGenresMap.clear()
            allGenresMap.putAll(musicDao.getAllGenres().associateBy { it.normalizedName })
        }

        val allSongArtistRefs = mutableListOf<com.bestiapop.android.data.db.SongArtistCrossRef>()
        val allSongGenreRefs = mutableListOf<com.bestiapop.android.data.db.SongGenreCrossRef>()
        val allAlbumArtistRefs = mutableListOf<com.bestiapop.android.data.db.AlbumArtistCrossRef>()
        val allAlbumGenreRefs = mutableListOf<com.bestiapop.android.data.db.AlbumGenreCrossRef>()

        for (parsed in parsedSongs) {
            val songId = parsed.songId
            musicDao.deleteSongArtistCrossRefs(songId)
            musicDao.deleteSongGenreCrossRefs(songId)

            val artistIds = parsed.artistKeys.mapNotNull { allArtistsMap[it]?.id }
            artistIds.forEachIndexed { idx, aId ->
                allSongArtistRefs.add(
                    com.bestiapop.android.data.db.SongArtistCrossRef(
                        songId = songId,
                        artistId = aId,
                        isPrimary = idx == 0,
                        position = idx,
                    ),
                )
            }

            val genreIds = parsed.genreKeys.mapNotNull { allGenresMap[it]?.id }
            genreIds.forEach { gId ->
                allSongGenreRefs.add(
                    com.bestiapop.android.data.db.SongGenreCrossRef(
                        songId = songId,
                        genreId = gId,
                    ),
                )
            }

            if (parsed.albumKey.isNotBlank()) {
                artistIds.forEach { aId ->
                    allAlbumArtistRefs.add(
                        com.bestiapop.android.data.db.AlbumArtistCrossRef(
                            albumKey = parsed.albumKey,
                            artistId = aId,
                        ),
                    )
                }
                genreIds.forEach { gId ->
                    allAlbumGenreRefs.add(
                        com.bestiapop.android.data.db.AlbumGenreCrossRef(
                            albumKey = parsed.albumKey,
                            genreId = gId,
                        ),
                    )
                }
            }
        }

        if (allSongArtistRefs.isNotEmpty()) {
            musicDao.insertSongArtistCrossRefs(allSongArtistRefs)
        }
        if (allSongGenreRefs.isNotEmpty()) {
            musicDao.insertSongGenreCrossRefs(allSongGenreRefs)
        }
        if (allAlbumArtistRefs.isNotEmpty()) {
            musicDao.insertAlbumArtistCrossRefs(allAlbumArtistRefs)
        }
        if (allAlbumGenreRefs.isNotEmpty()) {
            musicDao.insertAlbumGenreCrossRefs(allAlbumGenreRefs)
        }
    }
}

internal fun isPlaceholderTitle(title: String): Boolean =
    title.isBlank() ||
        title == "YouTube Track" ||
        title == "Canción desde Link" ||
        title == "Enlace YouTube" ||
        title == "Descarga"

internal suspend fun insertOrUpdateSongByUri(
    database: AppDatabase,
    musicDao: com.bestiapop.android.data.db.MusicDao,
    identityCache: RepositoryIdentityCache,
    song: com.bestiapop.android.data.model.Song,
): Long {
    val insertedId = musicDao.insertSong(song)
    if (insertedId != -1L) {
        identityCache.invalidate()
        syncSongsRelations(database, musicDao, listOf(song.copy(id = insertedId)))
        return insertedId
    }
    val existing = musicDao.getSongByUri(song.uriString) ?: return -1L
    val updated =
        song.copy(
            id = existing.id,
            dateAdded = existing.dateAdded,
            lastPlayedAt = existing.lastPlayedAt,
            lyrics = song.lyrics ?: existing.lyrics,
            artworkUri = song.artworkUri ?: existing.artworkUri,
        )
    musicDao.updateSong(updated)
    syncSongsRelations(database, musicDao, listOf(updated))
    identityCache.remember(updated)
    return existing.id
}

internal suspend fun remapPlaylistsAndDeleteSong(
    musicDao: com.bestiapop.android.data.db.MusicDao,
    dropId: Long,
    keepId: Long,
    mergePlayStats: Boolean = false,
) {
    if (dropId == keepId) return
    val keepPlaylists = musicDao.getPlaylistIdsForSong(keepId)
    if (keepPlaylists.isNotEmpty()) {
        musicDao.deleteSongFromPlaylists(dropId, keepPlaylists)
    }
    musicDao.remapPlaylistSongId(dropId, keepId)
    if (mergePlayStats) {
        val dropStat = musicDao.getSongPlayStat(dropId)
        if (dropStat != null && (dropStat.playCount > 0 || dropStat.lastPlayedAt > 0L)) {
            val keepStat = musicDao.getSongPlayStat(keepId)
            musicDao.upsertSongPlayStat(
                com.bestiapop.android.data.model.SongPlayStat(
                    songId = keepId,
                    lastPlayedAt = maxOf(keepStat?.lastPlayedAt ?: 0L, dropStat.lastPlayedAt),
                    playCount = (keepStat?.playCount ?: 0) + dropStat.playCount,
                ),
            )
        }
    }
    musicDao.deletePlayStatsForSongs(listOf(dropId))
    musicDao.deleteSong(dropId)
}
