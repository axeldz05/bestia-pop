package com.bestiapop.android.data.repository

import android.content.Context
import com.bestiapop.android.data.db.MusicDao
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.preferences.LibraryTagWritePreferencesRepository
import com.bestiapop.android.data.util.AudioTagWriter
import com.bestiapop.android.data.util.StorageUtils
import com.bestiapop.android.data.util.TagSyncSummary
import com.bestiapop.android.data.util.TagWriteResult
import com.bestiapop.android.domain.repository.LibraryScanProgress
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.artistsCompatible
import com.bestiapop.android.domain.util.libraryAlbumKeysInBucket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal class FileTagSyncOperator(
    private val context: Context,
    private val musicDao: MusicDao,
    private val audioStore: RepositoryFileStore,
    private val tagWritePreferences: LibraryTagWritePreferencesRepository,
) {
    val postponedTagWrites = ConcurrentHashMap<Long, Song>()
    private val autoWriteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoWriteMutex = Mutex()
    private val pendingAutoWriteSongs = LinkedHashMap<Long, Song>()
    private var autoWriteDrainJob: Job? = null
    private val fileLocks =
        object : LinkedHashMap<String, Any>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>?): Boolean = size > MAX_FILE_LOCKS
        }
    var isSongActiveInPlayback: (Long) -> Boolean = { false }

    suspend fun syncTagsToFiles(onProgress: LibraryScanProgress?): TagSyncSummary =
        withContext(Dispatchers.IO) {
            val songs = musicDao.getIdentitySongs()
            var updated = 0
            var skipped = 0
            var errors = 0
            val total = songs.size
            songs.forEachIndexed { index, song ->
                onProgress?.invoke(index, total, song.title)
                when (writeTagsToFile(song)) {
                    TagWriteResult.Success -> updated++

                    TagWriteResult.Unsupported,
                    TagWriteResult.NotWritable,
                    TagWriteResult.PostponedActivePlayback,
                    -> skipped++

                    is TagWriteResult.IoError -> errors++
                }
            }
            onProgress?.invoke(total, total, "")
            TagSyncSummary(updated = updated, skipped = skipped, errors = errors)
        }

    /** Best-effort tag write when auto-write is enabled in Ajustes → Archivos. */
    suspend fun maybeWriteTags(song: Song) {
        val enabled = tagWritePreferences.settingsFlow.first().autoWriteTagsEnabled
        if (!enabled) return
        writeTagsToFile(song)
    }

    suspend fun maybeWriteTagsForAlbum(album: String) {
        val enabled = tagWritePreferences.settingsFlow.first().autoWriteTagsEnabled
        if (!enabled) return
        val songs =
            libraryAlbumKeysInBucket(
                musicDao.getIdentitySongs(),
                album,
                IdentifyRanking::isGenericAlbum,
            ).ifEmpty { listOf(album) }
                .flatMap { musicDao.getSongsForAlbum(it) }
                .distinctBy { it.id }
        songs.forEach { writeTagsToFile(it) }
    }

    /**
     * Non-blocking coalesced auto-write queue so batch identification and album artwork
     * application do not stall on full-file copies + fsync per track.
     */
    fun enqueueAutoTagWrite(songs: List<Song>) {
        if (songs.isEmpty()) return
        autoWriteScope.launch {
            if (!tagWritePreferences.settingsFlow.first().autoWriteTagsEnabled) return@launch
            enqueueSongsLocked(songs)
        }
    }

    fun enqueueAutoTagWriteForAlbum(
        album: String,
        artistHint: String? = null,
    ) {
        if (album.isBlank()) return
        autoWriteScope.launch {
            if (!tagWritePreferences.settingsFlow.first().autoWriteTagsEnabled) return@launch
            val songs =
                libraryAlbumKeysInBucket(
                    musicDao.getIdentitySongs(),
                    album,
                    IdentifyRanking::isGenericAlbum,
                ).ifEmpty { listOf(album) }
                    .flatMap { musicDao.getSongsForAlbum(it) }
                    .distinctBy { it.id }
                    .let { list ->
                        val hint = artistHint?.trim().orEmpty()
                        if (hint.isNotEmpty() && !IdentifyRanking.isPlaceholderArtist(hint)) {
                            list.filter { artistsCompatible(it.artist, hint) }
                        } else {
                            list
                        }
                    }
            enqueueSongsLocked(songs)
        }
    }

    private suspend fun enqueueSongsLocked(songs: List<Song>) {
        if (songs.isEmpty()) return
        autoWriteMutex.withLock {
            for (song in songs) {
                pendingAutoWriteSongs[song.id] = song
            }
            if (autoWriteDrainJob?.isActive != true) {
                autoWriteDrainJob =
                    autoWriteScope.launch {
                        drainAutoWriteQueue()
                    }
            }
        }
    }

    private suspend fun drainAutoWriteQueue() {
        while (true) {
            val next =
                autoWriteMutex.withLock {
                    val iter = pendingAutoWriteSongs.entries.iterator()
                    if (!iter.hasNext()) return@withLock null
                    val entry = iter.next()
                    iter.remove()
                    entry.value
                } ?: break
            writeTagsToFile(next)
            yield()
        }
    }

    suspend fun flushPostponedTagWrites(activeSongId: Long? = null) =
        withContext(Dispatchers.IO) {
            if (postponedTagWrites.isEmpty()) return@withContext
            val toWrite = postponedTagWrites.filterKeys { it != activeSongId }
            for ((id, song) in toWrite) {
                postponedTagWrites.remove(id)
                writeTagsToFile(song)
            }
        }

    fun writeTagsToFile(song: Song): TagWriteResult {
        if (isSongActiveInPlayback(song.id)) {
            postponedTagWrites[song.id] = song
            return TagWriteResult.PostponedActivePlayback
        }
        val file =
            audioStore.writableFile(song.uriString, song.folderPath)
                ?: return TagWriteResult.NotWritable
        val result =
            synchronized(lockFor(file)) {
                if (isSongActiveInPlayback(song.id)) {
                    postponedTagWrites[song.id] = song
                    return@synchronized TagWriteResult.PostponedActivePlayback
                }
                AudioTagWriter.write(song, file)
            }
        if (result is TagWriteResult.Success) {
            StorageUtils.scanFile(context, file.absolutePath)
        }
        return result
    }

    private fun lockFor(file: File): Any {
        val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return synchronized(fileLocks) {
            fileLocks.getOrPut(key) { Any() }
        }
    }

    private companion object {
        const val MAX_FILE_LOCKS = 512
    }
}
