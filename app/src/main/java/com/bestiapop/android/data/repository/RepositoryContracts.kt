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
import com.bestiapop.android.domain.util.IdentifyRanking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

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
        } catch (e: CancellationException) {
            throw e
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
    val ensureTransferAllowed: suspend () -> Unit = {},
)

/** MusicBrainz WS2 recording search using unified [TrackMeta] identity. */
internal suspend fun RepositoryMetadataSource.searchMusicBrainzRecordings(
    expected: TrackMeta,
    limit: Int = 25,
): List<OnlineCatalogTrack> {
    if (this === ProductionRepositoryMetadataSource) {
        return try {
            com.bestiapop.android.data.network.MusicBrainzClient
                .searchRecordings(expected = expected, limit = limit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }
    val query =
        IdentifyRanking.catalogSearchText(
            artist = expected.artist,
            title = expected.title,
            album = expected.album,
            artistIsPlaceholder = IdentifyRanking.isPlaceholderArtist(expected.artist),
        )
    if (query.isEmpty()) return emptyList()
    return searchMusicBrainzRecordings(
        query = query,
        durationMs = expected.durationMs.coerceAtLeast(0L),
        limit = limit,
    )
}

internal fun productionDependencies(context: Context): MusicRepositoryDependencies {
    val connectivity =
        com.bestiapop.android.data.network
            .ConnectivityObserver(context)
    val downloadPrefs =
        com.bestiapop.android.data.preferences
            .DownloadPreferencesRepository(context)
    return MusicRepositoryDependencies(
        db = AppDatabase.getDatabase(context),
        streamResolver = StreamResolver(isMetered = connectivity::isMetered),
        audioStore = AndroidRepositoryFileStore(MusicFileStore(context)),
        downloadCallFactory = com.bestiapop.android.data.network.HttpClients.transfer,
        metadataSource = ProductionRepositoryMetadataSource,
        downloadRetryDelay = { millis -> delay(millis) },
        ensureTransferAllowed = {
            if (!connectivity.isCurrentlyOnline()) {
                throw com.bestiapop.android.data.repository.DownloadTransferBlockedException(
                    com.bestiapop.android.data.model.OfflineMessages.connectionDisabled,
                )
            }
            if (connectivity.isMetered() && !downloadPrefs.settingsFlow.first().downloadOnMeteredNetwork) {
                throw com.bestiapop.android.data.repository.DownloadTransferBlockedException(
                    com.bestiapop.android.data.model.DownloadMessages.blockedOnMetered,
                )
            }
        },
    )
}

internal class RepositoryIdentityCache(
    private val musicDao: com.bestiapop.android.data.db.MusicDao,
) {
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private var identityLibrary: MutableList<com.bestiapop.android.data.model.Song>? = null
    private var indexById: HashMap<Long, Int>? = null
    private var cachedLibraryArtistsSet: LinkedHashSet<String>? = null
    private var cachedLibraryArtists: List<String>? = null
    private var cachedKnownAlbumsByKey: LinkedHashMap<String, com.bestiapop.android.domain.util.KnownAlbumTracks>? = null
    private var cachedKnownAlbums: List<com.bestiapop.android.domain.util.KnownAlbumTracks>? = null

    private fun ensureLibraryLoadedLocked(songs: List<com.bestiapop.android.data.model.Song>) {
        val list = songs.toMutableList()
        val ids = HashMap<Long, Int>(list.size * 2)
        list.forEachIndexed { idx, s -> ids[s.id] = idx }
        identityLibrary = list
        indexById = ids
    }

    suspend fun getSongs(): List<com.bestiapop.android.data.model.Song> =
        mutex.withLock {
            identityLibrary?.let { return@withLock it }
            val loaded = musicDao.getIdentitySongs()
            ensureLibraryLoadedLocked(loaded)
            identityLibrary!!
        }

    suspend fun getArtists(): List<String> =
        mutex.withLock {
            cachedLibraryArtists?.let { return@withLock it }
            cachedLibraryArtistsSet?.let { set ->
                val list = set.toList()
                cachedLibraryArtists = list
                return@withLock list
            }
            val songs =
                identityLibrary ?: run {
                    val loaded = musicDao.getIdentitySongs()
                    ensureLibraryLoadedLocked(loaded)
                    identityLibrary!!
                }
            val set = LinkedHashSet<String>(songs.size)
            for (song in songs) set.add(song.artist)
            cachedLibraryArtistsSet = set
            val artists = set.toList()
            cachedLibraryArtists = artists
            artists
        }

    suspend fun getKnownAlbums(): List<com.bestiapop.android.domain.util.KnownAlbumTracks> =
        mutex.withLock {
            cachedKnownAlbums?.let { return@withLock it }
            cachedKnownAlbumsByKey?.let { map ->
                val list = map.values.toList()
                cachedKnownAlbums = list
                return@withLock list
            }
            val songs =
                identityLibrary ?: run {
                    val loaded = musicDao.getIdentitySongs()
                    ensureLibraryLoadedLocked(loaded)
                    identityLibrary!!
                }
            val albums =
                com.bestiapop.android.domain.util
                    .knownAlbumsFromLibrary(songs)
            val map = LinkedHashMap<String, com.bestiapop.android.domain.util.KnownAlbumTracks>(albums.size * 2)
            for (album in albums) map[album.key] = album
            cachedKnownAlbumsByKey = map
            cachedKnownAlbums = albums
            albums
        }

    suspend fun remember(updated: List<com.bestiapop.android.data.model.Song>) {
        if (updated.isEmpty()) return
        mutex.withLock {
            val cache = identityLibrary ?: return@withLock
            val ids =
                indexById ?: HashMap<Long, Int>(cache.size * 2).also { map ->
                    cache.forEachIndexed { idx, s -> map[s.id] = idx }
                    indexById = map
                }
            val affectedAlbumKeys = HashSet<String>()
            val removedGroupKeys = HashSet<String>()
            var artistsAdded = false
            for (song in updated) {
                val slim = song.copy(lyrics = null)
                val existingIdx = ids[slim.id]
                val old = if (existingIdx != null) cache[existingIdx] else null
                if (existingIdx != null) {
                    cache[existingIdx] = slim
                } else {
                    ids[slim.id] = cache.size
                    cache.add(slim)
                }
                if (cachedLibraryArtistsSet != null && cachedLibraryArtistsSet!!.add(slim.artist)) {
                    artistsAdded = true
                }
                if (cachedKnownAlbumsByKey != null) {
                    if (old != null &&
                        !com.bestiapop.android.domain.util.IdentifyRanking
                            .isGenericAlbum(old.album)
                    ) {
                        affectedAlbumKeys +=
                            com.bestiapop.android.domain.util
                                .albumIdentityKey(old.album)
                        removedGroupKeys +=
                            com.bestiapop.android.domain.util
                                .albumGroupKey(old.artist, old.album)
                    }
                    if (!com.bestiapop.android.domain.util.IdentifyRanking
                            .isGenericAlbum(slim.album)
                    ) {
                        affectedAlbumKeys +=
                            com.bestiapop.android.domain.util
                                .albumIdentityKey(slim.album)
                    }
                }
            }
            if (artistsAdded) {
                cachedLibraryArtists = null
            }
            val albumMap = cachedKnownAlbumsByKey
            if (albumMap != null && (affectedAlbumKeys.isNotEmpty() || removedGroupKeys.isNotEmpty())) {
                val iter = albumMap.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry.key in removedGroupKeys ||
                        com.bestiapop.android.domain.util
                            .albumIdentityKey(entry.value.album) in affectedAlbumKeys
                    ) {
                        iter.remove()
                    }
                }
                val subset =
                    cache.filter { s ->
                        !com.bestiapop.android.domain.util.IdentifyRanking
                            .isGenericAlbum(s.album) &&
                            com.bestiapop.android.domain.util
                                .albumIdentityKey(s.album) in affectedAlbumKeys
                    }
                if (subset.isNotEmpty()) {
                    val rebuilt =
                        com.bestiapop.android.domain.util
                            .knownAlbumsFromLibrary(subset)
                    for (album in rebuilt) {
                        albumMap[album.key] = album
                    }
                }
                cachedKnownAlbums = null
            }
        }
    }

    suspend fun remember(updated: com.bestiapop.android.data.model.Song) = remember(listOf(updated))

    suspend fun invalidate() {
        mutex.withLock {
            identityLibrary = null
            indexById = null
            cachedLibraryArtistsSet = null
            cachedLibraryArtists = null
            cachedKnownAlbumsByKey = null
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

    class PreParsedSong(
        val songId: Long,
        val albumKey: String,
        val artists: List<Pair<String, String>>,
        val genres: List<Pair<String, String>>,
    )

    val preParsed = ArrayList<PreParsedSong>(songs.size)
    val neededArtistKeys = LinkedHashSet<String>()
    val neededGenreKeys = LinkedHashSet<String>()

    for (song in songs) {
        val songId = song.id
        if (songId <= 0L) continue
        val artistTokens =
            com.bestiapop.android.domain.util.MetadataSplitter
                .splitArtists(song.artist, candidateArtists)
        val artists = ArrayList<Pair<String, String>>(artistTokens.size)
        val seenArtist = HashSet<String>(artistTokens.size * 2)
        for (token in artistTokens) {
            val key =
                com.bestiapop.android.domain.util.MetadataSplitter
                    .artistIdentityKey(token)
            if (seenArtist.add(key)) {
                artists += key to token
                neededArtistKeys += key
            }
        }
        val genreTokens =
            com.bestiapop.android.domain.util.MetadataSplitter
                .splitGenres(song.genre)
        val genres = ArrayList<Pair<String, String>>(genreTokens.size)
        val seenGenre = HashSet<String>(genreTokens.size * 2)
        for (token in genreTokens) {
            val key =
                com.bestiapop.android.domain.util.MetadataSplitter
                    .genreIdentityKey(token)
            if (seenGenre.add(key)) {
                genres += key to token
                neededGenreKeys += key
            }
        }
        val albumKey =
            com.bestiapop.android.domain.util
                .albumIdentityKey(song.album)
        preParsed += PreParsedSong(songId, albumKey, artists, genres)
    }
    if (preParsed.isEmpty()) return

    val useScopedLookup = preParsed.size <= 32
    db.withTransaction {
        val allArtistsMap =
            if (useScopedLookup) {
                neededArtistKeys
                    .chunked(IDENTITY_SONG_ID_CHUNK)
                    .flatMap { musicDao.getArtistsByNormalizedNames(it) }
                    .associateBy { it.normalizedName }
                    .toMutableMap()
            } else {
                musicDao.getAllArtists().associateBy { it.normalizedName }.toMutableMap()
            }
        val allGenresMap =
            if (useScopedLookup) {
                neededGenreKeys
                    .chunked(IDENTITY_SONG_ID_CHUNK)
                    .flatMap { musicDao.getGenresByNormalizedNames(it) }
                    .associateBy { it.normalizedName }
                    .toMutableMap()
            } else {
                musicDao.getAllGenres().associateBy { it.normalizedName }.toMutableMap()
            }

        val newArtistsToInsert = mutableListOf<com.bestiapop.android.data.db.ArtistEntity>()
        val newGenresToInsert = mutableListOf<com.bestiapop.android.data.db.GenreEntity>()
        val seenNewArtistKeys = mutableSetOf<String>()
        val seenNewGenreKeys = mutableSetOf<String>()

        for (parsed in preParsed) {
            for ((identityKey, token) in parsed.artists) {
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
            for ((identityKey, token) in parsed.genres) {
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

        if (newArtistsToInsert.isNotEmpty()) {
            musicDao.insertArtists(newArtistsToInsert)
            if (useScopedLookup) {
                seenNewArtistKeys
                    .chunked(IDENTITY_SONG_ID_CHUNK)
                    .flatMap { musicDao.getArtistsByNormalizedNames(it) }
                    .forEach { allArtistsMap[it.normalizedName] = it }
            } else {
                allArtistsMap.clear()
                allArtistsMap.putAll(musicDao.getAllArtists().associateBy { it.normalizedName })
            }
        }

        if (newGenresToInsert.isNotEmpty()) {
            musicDao.insertGenres(newGenresToInsert)
            if (useScopedLookup) {
                seenNewGenreKeys
                    .chunked(IDENTITY_SONG_ID_CHUNK)
                    .flatMap { musicDao.getGenresByNormalizedNames(it) }
                    .forEach { allGenresMap[it.normalizedName] = it }
            } else {
                allGenresMap.clear()
                allGenresMap.putAll(musicDao.getAllGenres().associateBy { it.normalizedName })
            }
        }

        val allSongArtistRefs = mutableListOf<com.bestiapop.android.data.db.SongArtistCrossRef>()
        val allSongGenreRefs = mutableListOf<com.bestiapop.android.data.db.SongGenreCrossRef>()
        val allAlbumArtistRefs = mutableListOf<com.bestiapop.android.data.db.AlbumArtistCrossRef>()
        val allAlbumGenreRefs = mutableListOf<com.bestiapop.android.data.db.AlbumGenreCrossRef>()

        for (parsed in preParsed) {
            val songId = parsed.songId
            musicDao.deleteSongArtistCrossRefs(songId)
            musicDao.deleteSongGenreCrossRefs(songId)

            val artistIds = parsed.artists.mapNotNull { allArtistsMap[it.first]?.id }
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

            val genreIds = parsed.genres.mapNotNull { allGenresMap[it.first]?.id }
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
