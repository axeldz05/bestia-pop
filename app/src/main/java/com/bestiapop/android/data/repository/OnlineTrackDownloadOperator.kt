package com.bestiapop.android.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.bestiapop.android.data.db.AppDatabase
import com.bestiapop.android.data.db.MusicDao
import com.bestiapop.android.data.model.DownloadConflictPolicy
import com.bestiapop.android.data.model.DownloadPhase
import com.bestiapop.android.data.model.DuplicateSongException
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.SongPlayStat
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.data.model.isLocalArtworkUri
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.data.model.isYouTubeArtworkUri
import com.bestiapop.android.data.model.mergePreferring
import com.bestiapop.android.data.model.withIdentity
import com.bestiapop.android.data.model.youtubeSearchQuery
import com.bestiapop.android.data.network.GoogleVideoRange
import com.bestiapop.android.data.network.YouTubeExtractor
import com.bestiapop.android.data.network.YouTubeStreamResult
import com.bestiapop.android.data.stream.BestiaPopMediaCache
import com.bestiapop.android.data.stream.StreamResolver
import com.bestiapop.android.data.util.AudioPersistRef
import com.bestiapop.android.data.util.MediaDemuxer
import com.bestiapop.android.data.util.SongPathNormalizer
import com.bestiapop.android.data.util.UploadNameSanitizer
import com.bestiapop.android.data.util.copyTransferToFile
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.albumIdentityKey
import com.bestiapop.android.domain.util.albumNamesMatch
import com.bestiapop.android.domain.util.artistsCompatible
import com.bestiapop.android.domain.util.pickPersistedAlbumName
import com.bestiapop.android.domain.util.pickPersistedArtistName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

private const val MAX_DOWNLOAD_ATTEMPTS = 5
private const val DOWNLOAD_RETRY_BACKOFF_MS = 750L

internal class OnlineTrackDownloadOperator(
    private val context: Context,
    private val database: AppDatabase,
    private val musicDao: MusicDao,
    private val audioStore: RepositoryFileStore,
    private val streamResolver: StreamResolver,
    private val downloadCallFactory: Call.Factory,
    private val downloadRetryDelay: suspend (Long) -> Unit,
    private val metadataSource: RepositoryMetadataSource,
    private val identityCache: RepositoryIdentityCache,
    private val onSongSaved: suspend (Song) -> Unit,
    private val saveAlbumCoverImage: ((String?) -> String?)? = null,
) {
    suspend fun downloadAndSaveOnlineTrack(
        track: OnlineCatalogTrack,
        onProgress: ((DownloadPhase) -> Unit)?,
        conflictPolicy: DownloadConflictPolicy?,
    ): Song =
        withContext(Dispatchers.IO) {
            onProgress?.invoke(DownloadPhase.Searching)

            // Avoid unnecessary network calls if track is already present in local library
            if (conflictPolicy == null) {
                val preExisting =
                    identityCache.findSong(track.identity)
                        ?: identityCache.findSongByArtistTitle(track.artist, track.title)
                if (preExisting != null && !preExisting.isRemote) {
                    throw DuplicateSongException(preExisting, track)
                }
            }

            val ytStream =
                resolveTrackStreamForDownload(track, forceRefresh = false).getOrElse { e ->
                    throw IOException(e.message ?: "No se pudo resolver el stream de YouTube")
                }
            val downloadUrl = ytStream.audioUrl
            var userAgentToUse = ytStream.userAgent
            var identity =
                track.identity
                    .copy(
                        title = track.title.takeUnless { isPlaceholderTitle(it) }.orEmpty(),
                        artist = track.artist.takeUnless { IdentifyRanking.isPlaceholderArtist(it) }.orEmpty(),
                    ).mergePreferring(ytStream.identity)

            var overwriteTarget: Song? = null
            when (conflictPolicy) {
                is DownloadConflictPolicy.Overwrite -> {
                    overwriteTarget = musicDao.getSongById(conflictPolicy.existingSongId)
                        ?: throw IllegalArgumentException("Canción a sobrescribir no encontrada")
                    identity =
                        identity.copy(
                            title = overwriteTarget.title,
                            artist = identity.artist.ifBlank { overwriteTarget.artist },
                        )
                }

                is DownloadConflictPolicy.SaveAs -> {
                    identity =
                        identity.copy(
                            title = conflictPolicy.newTitle.trim().ifBlank { identity.title },
                        )
                }

                null -> {
                    val existing =
                        identityCache.findSong(identity)
                            ?: identityCache.findSongByArtistTitle(identity.artist, identity.title)
                            ?: identityCache.findSong(track.identity)
                            ?: identityCache.findSongByArtistTitle(track.artist, track.title)
                    if (existing != null) {
                        if (!existing.isRemote) {
                            throw DuplicateSongException(existing, track.copy(identity = identity))
                        } else {
                            overwriteTarget = existing
                        }
                    }
                }
            }
            var finalTitle = identity.title
            var finalArtist = identity.artist
            var finalArtwork = identity.artworkUri
            var finalDurationMs = identity.durationMs
            var finalTrackNumber = identity.trackNumber

            val ext = audioExtensionForUrl(downloadUrl)

            val sanitizedName = UploadNameSanitizer.sanitize(finalArtist + "_" + finalTitle)
            val displayName = "$sanitizedName.$ext"
            val pendingWrite = audioStore.prepareWrite(displayName)
            val file = pendingWrite.stagingFile
            if (file.exists()) {
                file.delete()
            }

            onProgress?.invoke(DownloadPhase.Downloading(finalTitle))

            var currentUrl = downloadUrl
            var currentVideoId = ytStream.videoId
            var currentClientName = ytStream.clientName
            var currentClientProfileKey = ytStream.clientProfileKey
            val failedClients = mutableSetOf<String>()
            var downloadedBytes = 0L
            var expectedTotalBytes = -1L
            var attempts = 0
            var downloadSuccess = false
            var lastResponseCode = 0
            var lastHttpError: String? = null

            val cachedPrefix =
                BestiaPopMediaCache.copyCachedPrefixToFile(
                    context = context,
                    videoId = currentVideoId,
                    destination = file,
                    streamUrl = currentUrl,
                )
            if (cachedPrefix > 0L) {
                val parsedUrl = currentUrl.toHttpUrlOrNull()
                val clen =
                    GoogleVideoRange.remainingLength(
                        parsedUrl?.host,
                        parsedUrl?.queryParameter("clen"),
                        0L,
                    )
                if (clen != null && cachedPrefix > clen) {
                    file.delete()
                } else {
                    downloadedBytes = cachedPrefix
                    if (clen != null && downloadedBytes == clen) {
                        expectedTotalBytes = clen
                        downloadSuccess = true
                    }
                }
            }

            while (attempts < MAX_DOWNLOAD_ATTEMPTS && !downloadSuccess) {
                attempts++
                lastResponseCode = 0
                try {
                    var continueChunks = true
                    while (continueChunks) {
                        continueChunks = false
                        val chunkStart = downloadedBytes
                        val reqBuilder =
                            Request
                                .Builder()
                                .url(currentUrl)
                                .header("Accept", "*/*")
                                .header("Accept-Encoding", "identity")
                                .header("User-Agent", userAgentToUse)

                        val parsedUrl = currentUrl.toHttpUrlOrNull()
                        val googlevideoClen =
                            GoogleVideoRange.remainingLength(
                                parsedUrl?.host,
                                parsedUrl?.queryParameter("clen"),
                                0L,
                            )
                        val rangeHeader =
                            GoogleVideoRange.nextChunkRange(
                                parsedUrl?.host,
                                parsedUrl?.queryParameter("clen"),
                                downloadedBytes,
                            ) ?: downloadedBytes.takeIf { it > 0L }?.let { "bytes=$it-" }
                        if (rangeHeader != null) {
                            reqBuilder.header("Range", rangeHeader)
                        }

                        downloadCallFactory.newCall(reqBuilder.build()).useCancellable { response ->
                            lastResponseCode = response.code
                            if (!response.isSuccessful) {
                                lastHttpError =
                                    "HTTP ${response.code} (${response.message.ifBlank { "Error de servidor" }})"
                                return@useCancellable
                            }
                            val body = response.body
                            if (body == null) {
                                lastHttpError = "Respuesta sin cuerpo"
                                return@useCancellable
                            }
                            val mediaType = body.contentType()
                            if (mediaType != null && (mediaType.type == "text" || mediaType.subtype == "json")) {
                                lastHttpError = "Respuesta inesperada (${mediaType.type}/${mediaType.subtype})"
                                return@useCancellable
                            }
                            val contentRangeHeader = response.header("Content-Range")
                            val contentRangeStart = GoogleVideoRange.parseContentRangeStart(contentRangeHeader)
                            // 200 to a ranged request = the server ignored Range and is resending the whole body
                            var resuming = response.code == 206 && downloadedBytes > 0L
                            if (resuming && contentRangeStart != null && contentRangeStart != downloadedBytes) {
                                if (contentRangeStart == 0L) {
                                    resuming = false
                                } else {
                                    file.delete()
                                    downloadedBytes = 0L
                                    expectedTotalBytes = -1L
                                    lastHttpError = "Content-Range inesperado ($contentRangeHeader)"
                                    return@useCancellable
                                }
                            }
                            if (!resuming) downloadedBytes = 0L
                            val bodyLength = body.contentLength()
                            val contentRangeTotal = GoogleVideoRange.parseContentRangeTotal(contentRangeHeader)
                            expectedTotalBytes = googlevideoClen
                                ?: contentRangeTotal
                                ?: if (bodyLength > 0) downloadedBytes + bodyLength else -1L

                            body.byteStream().use { input ->
                                val baseBytes = downloadedBytes
                                val cacheChunkCapacity = 512 * 1024
                                val cacheChunkBuffer = ByteArray(cacheChunkCapacity)
                                var cacheBufferCount = 0
                                var cacheBufferStartPos = baseBytes
                                copyTransferToFile(
                                    input = input,
                                    destination = file,
                                    append = resuming,
                                    bufferSize = 65536,
                                    onChunk = { relPos, buf, len ->
                                        if (cacheBufferCount == 0) {
                                            cacheBufferStartPos = baseBytes + relPos
                                        }
                                        var remainingLen = len
                                        var bufOffset = 0
                                        while (remainingLen > 0) {
                                            val space = cacheChunkCapacity - cacheBufferCount
                                            val toCopy = minOf(remainingLen, space)
                                            System.arraycopy(buf, bufOffset, cacheChunkBuffer, cacheBufferCount, toCopy)
                                            cacheBufferCount += toCopy
                                            bufOffset += toCopy
                                            remainingLen -= toCopy
                                            if (cacheBufferCount >= cacheChunkCapacity) {
                                                BestiaPopMediaCache.writeChunkToCache(
                                                    context = context,
                                                    videoId = currentVideoId,
                                                    position = cacheBufferStartPos,
                                                    bytes = cacheChunkBuffer,
                                                    offset = 0,
                                                    length = cacheBufferCount,
                                                    streamUrl = currentUrl,
                                                )
                                                cacheBufferStartPos += cacheBufferCount
                                                cacheBufferCount = 0
                                            }
                                        }
                                    },
                                ) { copied ->
                                    downloadedBytes = baseBytes + copied
                                }
                                if (cacheBufferCount > 0) {
                                    BestiaPopMediaCache.writeChunkToCache(
                                        context = context,
                                        videoId = currentVideoId,
                                        position = cacheBufferStartPos,
                                        bytes = cacheChunkBuffer,
                                        offset = 0,
                                        length = cacheBufferCount,
                                        streamUrl = currentUrl,
                                    )
                                    cacheBufferCount = 0
                                }
                            }
                            val minAudioBytes = 200_000L
                            downloadSuccess =
                                if (expectedTotalBytes > 0L) {
                                    downloadedBytes >= expectedTotalBytes
                                } else {
                                    downloadedBytes >= minAudioBytes
                                }
                            if (!downloadSuccess) {
                                val targetStr = if (expectedTotalBytes > 0L) "/$expectedTotalBytes" else ""
                                lastHttpError = "Descarga incompleta ($downloadedBytes$targetStr bytes)"
                            }
                        }
                        continueChunks = googlevideoClen != null &&
                            !downloadSuccess &&
                            lastResponseCode == 206 &&
                            downloadedBytes > chunkStart &&
                            downloadedBytes < googlevideoClen
                    }
                } catch (e: CancellationException) {
                    file.delete()
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                    lastHttpError = e.localizedMessage ?: "Error de red"
                    downloadedBytes = if (file.exists()) file.length() else 0L
                }

                if (!downloadSuccess && attempts < MAX_DOWNLOAD_ATTEMPTS) {
                    if (lastResponseCode == 416) {
                        downloadedBytes = 0L
                        expectedTotalBytes = -1L
                        if (file.exists()) {
                            file.delete()
                        }
                    } else if (lastResponseCode == 403 || lastResponseCode == 410) {
                        val failedKey = currentClientProfileKey.ifBlank { currentClientName }
                        if (failedKey.isNotBlank()) {
                            failedClients += failedKey
                            YouTubeExtractor.reportClientHttpFailure(failedKey, lastResponseCode)
                        }
                        val refreshed =
                            resolveTrackStreamForDownload(
                                track = track,
                                forceRefresh = true,
                                excludedClients = failedClients,
                            ).getOrNull()
                        refreshed?.let {
                            currentVideoId = it.videoId
                            currentUrl = it.audioUrl
                            userAgentToUse = it.userAgent
                            currentClientName = it.clientName
                            currentClientProfileKey = it.clientProfileKey
                            downloadedBytes = 0L
                            expectedTotalBytes = -1L
                            if (file.exists()) {
                                file.delete()
                            }
                        }
                    }
                    try {
                        downloadRetryDelay(DOWNLOAD_RETRY_BACKOFF_MS * attempts)
                    } catch (e: CancellationException) {
                        file.delete()
                        throw e
                    }
                }
            }

            if (!downloadSuccess) {
                file.delete()
                val errorDetails = if (!lastHttpError.isNullOrBlank()) " ($lastHttpError)" else ""
                throw IOException(
                    "No se pudo descargar el archivo de audio de YouTube$errorDetails. Verifica tu conexión a internet o intenta con otra canción.",
                )
            }

            onProgress?.invoke(DownloadPhase.FetchingMetadata)

            var finalAlbum = track.album
            val hasUsefulAlbum = !IdentifyRanking.isGenericAlbum(finalAlbum)
            var foundCatalogAlbum = false
            val isYouTubeArtwork = isYouTubeArtworkUri(finalArtwork)
            val needsMetadataFetch = !hasUsefulAlbum || finalArtwork.isNullOrEmpty() || isYouTubeArtwork

            val lookupTitle = IdentifyRanking.cleanIdentityTitle(finalTitle, finalArtist).ifBlank { finalTitle }
            if (needsMetadataFetch) {
                val fullMeta =
                    metadataSource.fetchFullTrackMetadata(finalArtist, lookupTitle)
                        ?: if (lookupTitle != finalTitle) {
                            metadataSource.fetchFullTrackMetadata(finalArtist, finalTitle)
                        } else {
                            null
                        }
                if (fullMeta != null) {
                    val lookedUpAlbum = fullMeta.album
                    if (lookedUpAlbum.isNotBlank() && !IdentifyRanking.isGenericAlbum(lookedUpAlbum)) {
                        finalAlbum = lookedUpAlbum
                        foundCatalogAlbum = true
                    }
                    val fullArt = fullMeta.artworkUri
                    if (!fullArt.isNullOrEmpty() && !isYouTubeArtworkUri(fullArt)) {
                        finalArtwork = fullArt
                    } else if (finalArtwork.isNullOrEmpty()) {
                        finalArtwork = fullArt
                    }
                    if (fullMeta.artist.isNotBlank() && IdentifyRanking.isPlaceholderArtist(finalArtist)) {
                        finalArtist = fullMeta.artist
                    }
                    if (finalDurationMs <= 0 && fullMeta.durationMs > 0) {
                        finalDurationMs = fullMeta.durationMs
                    }
                    if (finalTrackNumber <= 0 && fullMeta.trackNumber > 0) {
                        finalTrackNumber = fullMeta.trackNumber
                    }
                }
            }

            if (IdentifyRanking.isGenericAlbum(finalAlbum)) {
                finalAlbum =
                    IdentifyRanking.fallbackAlbum(
                        finalArtist,
                        overwriteTarget?.album.orEmpty(),
                    )
            }

            val library = identityCache.getSongs()
            finalAlbum =
                pickPersistedAlbumName(
                    library = library,
                    proposedAlbum = finalAlbum,
                    proposedArtist = finalArtist,
                    sourceAlbum = overwriteTarget?.album.orEmpty(),
                    isGeneric = IdentifyRanking::isGenericAlbum,
                )
            val albumArtists =
                library
                    .filter { albumNamesMatch(it.album, finalAlbum) }
                    .map { it.artist } + listOfNotNull(overwriteTarget?.artist)
            finalArtist = pickPersistedArtistName(albumArtists, finalArtist)

            if (finalArtwork.isNullOrBlank() || isYouTubeArtworkUri(finalArtwork)) {
                val isGeneric = (!hasUsefulAlbum && !foundCatalogAlbum) || IdentifyRanking.isGenericAlbum(finalAlbum)
                val override =
                    musicDao.getAlbumOverride(finalAlbum)
                        ?: musicDao.getAlbumOverride(albumIdentityKey(finalAlbum))
                val overrideArt =
                    override?.artworkUri?.takeIf {
                        override.artist.isNullOrBlank() || finalArtist.isBlank() || artistsCompatible(override.artist, finalArtist)
                    }
                val localAlbumArt =
                    listOfNotNull(
                        if (!isGeneric) {
                            library
                                .filter {
                                    albumNamesMatch(it.album, finalAlbum) &&
                                        (artistsCompatible(it.artist, finalArtist) || it.artist.isBlank() || finalArtist.isBlank())
                                }.firstArtworkUri()
                        } else {
                            null
                        },
                        overrideArt,
                    ).firstOrNull { isLocalArtworkUri(it) }

                if (localAlbumArt != null) {
                    finalArtwork = localAlbumArt
                } else {
                    val remoteAlbumArt =
                        if (!isGeneric) {
                            metadataSource
                                .fetchAlbumArtUrl(finalArtist, finalAlbum)
                                ?.takeIf { it.isNotBlank() }
                                ?: metadataSource.fetchAlbumArtUrl(finalArtist, lookupTitle)
                                ?: if (lookupTitle != finalTitle) {
                                    metadataSource.fetchAlbumArtUrl(finalArtist, finalTitle)
                                } else {
                                    null
                                }
                        } else {
                            metadataSource.fetchAlbumArtUrl(finalArtist, lookupTitle)
                                ?: if (lookupTitle != finalTitle) {
                                    metadataSource.fetchAlbumArtUrl(finalArtist, finalTitle)
                                } else {
                                    null
                                }
                        }
                    if (!remoteAlbumArt.isNullOrBlank() && !isYouTubeArtworkUri(remoteAlbumArt)) {
                        finalArtwork = remoteAlbumArt
                    }
                }
            }

            val lyrics =
                metadataSource.fetchLyrics(finalArtist, lookupTitle)
                    ?: if (lookupTitle != finalTitle) {
                        metadataSource.fetchLyrics(finalArtist, finalTitle)
                    } else {
                        null
                    }

            onProgress?.invoke(DownloadPhase.Saving)

            val localArtwork = saveAlbumCoverImage?.invoke(finalArtwork) ?: finalArtwork

            val finalSanitizedName = UploadNameSanitizer.sanitize(finalArtist + "_" + finalTitle)
            val isMuxedVideo =
                currentUrl.contains("video/mp4") ||
                    currentUrl.contains("mime=video%2Fmp4") ||
                    currentUrl.endsWith(".mp4")

            val savedRef =
                try {
                    if (isMuxedVideo) {
                        val rawVideoFile =
                            if (file.name.endsWith(".mp4", ignoreCase = true)) {
                                file
                            } else {
                                val tempMp4 =
                                    File(
                                        context.cacheDir,
                                        "stage_${System.currentTimeMillis()}_$finalSanitizedName.mp4",
                                    )
                                if (file.exists()) {
                                    moveOrCopyFile(file, tempMp4)
                                }
                                tempMp4
                            }
                        val m4aWrite = audioStore.prepareWrite("$finalSanitizedName.m4a")
                        try {
                            val demuxed =
                                MediaDemuxer.extractAudioTrack(
                                    sourceFile = rawVideoFile,
                                    destinationFile = m4aWrite.stagingFile,
                                )
                            if (demuxed) {
                                rawVideoFile.delete()
                                audioStore.canonicalize(m4aWrite.publish())
                            } else {
                                if (rawVideoFile != file && rawVideoFile.exists()) {
                                    moveOrCopyFile(rawVideoFile, file)
                                }
                                if (!file.exists() || file.length() <= 0L) {
                                    throw IOException("No se pudo extraer el audio del contenedor MP4")
                                }
                                audioStore.canonicalize(pendingWrite.publish())
                            }
                        } finally {
                            if (m4aWrite.stagingFile.exists()) {
                                m4aWrite.stagingFile.delete()
                            }
                            if (rawVideoFile != file && rawVideoFile.exists()) {
                                rawVideoFile.delete()
                            }
                        }
                    } else {
                        val actualExt = audioExtensionForUrl(currentUrl)
                        if (actualExt != ext || finalSanitizedName != sanitizedName) {
                            val retypedWrite = audioStore.prepareWrite("$finalSanitizedName.$actualExt")
                            try {
                                moveOrCopyFile(file, retypedWrite.stagingFile)
                                audioStore.canonicalize(retypedWrite.publish())
                            } finally {
                                if (retypedWrite.stagingFile.exists()) {
                                    retypedWrite.stagingFile.delete()
                                }
                            }
                        } else {
                            audioStore.canonicalize(pendingWrite.publish())
                        }
                    }
                } catch (e: Exception) {
                    if (file.exists()) file.delete()
                    throw e
                }

            if (overwriteTarget != null) {
                val wasRemote = overwriteTarget.isRemote
                val oldRef = if (!wasRemote) audioStore.canonicalize(overwriteTarget.uriString, overwriteTarget.folderPath) else null
                val updated =
                    overwriteTarget
                        .withIdentity(
                            TrackIdentity(
                                title = finalTitle,
                                artist = finalArtist.ifBlank { overwriteTarget.artist },
                                album = finalAlbum,
                                artworkUri = localArtwork ?: overwriteTarget.artworkUri,
                                durationMs = if (finalDurationMs > 0) finalDurationMs else overwriteTarget.durationMs,
                                trackNumber = if (finalTrackNumber > 0) finalTrackNumber else overwriteTarget.trackNumber,
                            ),
                        ).copy(
                            uriString = savedRef.uriString,
                            lyrics = lyrics ?: overwriteTarget.lyrics,
                            folderPath = savedRef.folderPath,
                        )
                musicDao.updateSong(updated)
                identityCache.remember(updated)
                if (oldRef != null && !refsReferToSameTarget(oldRef, savedRef)) {
                    audioStore.delete(oldRef)
                }
                onSongSaved(updated)
                if (wasRemote) {
                    onProgress?.invoke(DownloadPhase.Completed)
                } else {
                    onProgress?.invoke(DownloadPhase.Overwritten)
                }
                return@withContext updated
            }

            val song =
                Song(
                    uriString = savedRef.uriString,
                    title = finalTitle,
                    artist = finalArtist,
                    album = finalAlbum,
                    genre = "Music",
                    durationMs = if (finalDurationMs > 0) finalDurationMs else 180000L,
                    year = 0,
                    trackNumber = finalTrackNumber,
                    artworkUri = localArtwork,
                    lyrics = lyrics,
                    folderPath = savedRef.folderPath,
                    dateAdded = System.currentTimeMillis(),
                )

            val insertedId = insertOrUpdateSongByUri(database, musicDao, identityCache, song)
            val savedSong = song.copy(id = insertedId)
            if (insertedId > 0L) {
                val allSongs = identityCache.getSongs()
                val remoteSongs = allSongs.filter { it.isRemote && it.id != insertedId }
                val matchingRemote =
                    if (remoteSongs.isNotEmpty()) {
                        val remoteIndex = TrackMatchKeys.buildLibraryIndex(remoteSongs)
                        TrackMatchKeys.lookupLocalSong(remoteIndex, savedSong, allowRemote = true)
                            ?: TrackMatchKeys.lookupLocalSong(remoteIndex, track.identity, allowRemote = true)
                            ?: remoteSongs.firstOrNull { remote ->
                                val remoteKey = TrackMatchKeys.matchKey(remote.artist, remote.title)
                                remoteKey.isNotEmpty() && (
                                    remoteKey == TrackMatchKeys.matchKey(finalArtist, finalTitle) ||
                                        remoteKey == TrackMatchKeys.matchKey(track.artist, track.title)
                                )
                            }
                    } else {
                        null
                    }
                if (matchingRemote != null) {
                    database.withTransaction {
                        val keepPlaylists = musicDao.getPlaylistIdsForSong(insertedId)
                        if (keepPlaylists.isNotEmpty()) {
                            musicDao.deleteSongFromPlaylists(matchingRemote.id, keepPlaylists)
                        }
                        musicDao.remapPlaylistSongId(matchingRemote.id, insertedId)
                        val remoteStat = musicDao.getSongPlayStat(matchingRemote.id)
                        if (remoteStat != null && (remoteStat.playCount > 0 || remoteStat.lastPlayedAt > 0L)) {
                            val localStat = musicDao.getSongPlayStat(insertedId)
                            val mergedCount = (localStat?.playCount ?: 0) + remoteStat.playCount
                            val mergedLastPlayed = maxOf(localStat?.lastPlayedAt ?: 0L, remoteStat.lastPlayedAt)
                            musicDao.upsertSongPlayStat(
                                SongPlayStat(
                                    songId = insertedId,
                                    lastPlayedAt = mergedLastPlayed,
                                    playCount = mergedCount,
                                ),
                            )
                        }
                        if (matchingRemote.id != insertedId) {
                            musicDao.deletePlayStatsForSongs(listOf(matchingRemote.id))
                            musicDao.deleteSong(matchingRemote.id)
                        }
                    }
                    identityCache.invalidate()
                }
            }
            onSongSaved(savedSong)

            onProgress?.invoke(DownloadPhase.Completed)
            return@withContext savedSong
        }

    suspend fun resolveTrackStreamForDownload(
        track: OnlineCatalogTrack,
        forceRefresh: Boolean = true,
        excludedClients: Set<String> = emptySet(),
    ): Result<YouTubeStreamResult> {
        val queryOrId = YouTubeExtractor.resolveYouTubeQueryOrId(track)
        return streamResolver.resolveQuery(
            queryOrId = queryOrId,
            forceRefresh = forceRefresh,
            expected = track.identity,
            fallbackQuery = track.youtubeSearchQuery(),
            excludedClients = excludedClients,
        )
    }

    private fun refsReferToSameTarget(
        oldRef: AudioPersistRef,
        savedRef: AudioPersistRef,
    ): Boolean {
        if (oldRef == savedRef || oldRef.uriString.equals(savedRef.uriString, ignoreCase = true)) {
            return true
        }
        if (SongPathNormalizer.pathsReferToSameFile(oldRef.uriString, savedRef.uriString)) {
            return true
        }
        val oldResolved = SongPathNormalizer.resolveFilePath(oldRef.uriString, oldRef.folderPath)
        val newResolved = SongPathNormalizer.resolveFilePath(savedRef.uriString, savedRef.folderPath)
        if (!oldResolved.isNullOrBlank() &&
            !newResolved.isNullOrBlank() &&
            SongPathNormalizer.pathsReferToSameFile(oldResolved, newResolved)
        ) {
            return true
        }
        val oldInManaged =
            SongPathNormalizer.isUnderBestiaPop(oldRef.uriString) ||
                SongPathNormalizer.isUnderBestiaPop(oldRef.folderPath)
        val newInManaged =
            SongPathNormalizer.isUnderBestiaPop(savedRef.uriString) ||
                SongPathNormalizer.isUnderBestiaPop(savedRef.folderPath)
        if (oldInManaged && newInManaged) {
            val oldName = SongPathNormalizer.fileName(oldRef.uriString, oldRef.folderPath)
            val newName = SongPathNormalizer.fileName(savedRef.uriString, savedRef.folderPath)
            if (oldName.isNotBlank() && oldName.equals(newName, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    internal fun audioExtensionForUrl(url: String): String =
        when {
            url.contains("audio/mp4") || url.contains("mime=audio%2Fmp4") || url.endsWith(".m4a") -> "m4a"
            url.contains("audio/webm") || url.contains("mime=audio%2Fwebm") || url.endsWith(".webm") -> "webm"
            url.contains("video/mp4") || url.contains("mime=video%2Fmp4") || url.endsWith(".mp4") -> "mp4"
            url.endsWith(".aac") -> "aac"
            url.endsWith(".ogg") -> "ogg"
            url.endsWith(".wav") -> "wav"
            else -> "m4a"
        }

    private fun moveOrCopyFile(
        source: File,
        destination: File,
    ) {
        if (source == destination || !source.exists()) return
        if (source.renameTo(destination)) return
        source.inputStream().use { input ->
            copyTransferToFile(
                input = input,
                destination = destination,
                append = false,
                syncToDisk = true,
            )
        }
        source.delete()
    }
}
