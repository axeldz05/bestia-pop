package com.bestiapop.android.data.repository

import android.content.Context
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.room.withTransaction
import com.bestiapop.android.data.db.AppDatabase
import com.bestiapop.android.data.db.MusicDao
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.data.util.AudioFileMetadata
import com.bestiapop.android.data.util.AudioPersistRef
import com.bestiapop.android.data.util.CrashReporter
import com.bestiapop.android.data.util.SongPathNormalizer
import com.bestiapop.android.data.util.StorageUtils
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.fillSongGapsFromFileTags
import com.bestiapop.android.domain.util.needsGapIdentify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal class LegacyDatabaseMigrationOperator(
    private val context: Context,
    private val database: AppDatabase,
    private val musicDao: MusicDao,
    private val audioStore: RepositoryFileStore,
    private val identityCache: RepositoryIdentityCache,
    private val libraryScanOperator: LibraryScanOperator,
    private val identifySongMetadata: suspend (Song) -> Unit,
) {
    suspend fun migrateCanonicalAudioUris(): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val songs = musicDao.getIdentitySongs()
                if (songs.isEmpty()) return@withContext true
                val planned =
                    songs.map { song ->
                        val ref = audioStore.canonicalize(song.uriString, song.folderPath)
                        Triple(song, ref, dedupKeyFor(ref))
                    }
                applyPlannedUriUpdates(planned)
                true
            } catch (e: Exception) {
                e.printStackTrace()
                CrashReporter.recordNonFatal(
                    e,
                    mapOf("migrate_phase" to "canonical_audio_uris"),
                )
                false
            }
        }

    /**
     * Upgrades legacy URI storage formats from previous app versions:
     * - External/SD raw filesystem paths covered by a persisted SAF tree grant -> canonical SAF document URI.
     * - Stale `content://media/` URIs whose MediaStore `_ID` shifted (e.g. SD remount/OS update) -> live MediaStore URI.
     * - Blank `folderPath` on `content://media/` rows -> backfilled from MediaStore `DATA`.
     *
     * Returns `true` only when all applicable migration steps could run (e.g. MediaStore rows were
     * inspected with audio read permission granted, or no MediaStore rows exist).
     */
    suspend fun migrateStorageAndSdUris(): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val songs = musicDao.getIdentitySongs().filterNot { it.isRemote }
                if (songs.isEmpty()) return@withContext true

                val persistedTrees =
                    runCatching {
                        context.contentResolver.persistedUriPermissions
                            .asSequence()
                            .filter {
                                it.isReadPermission &&
                                    it.uri.authority.equals("com.android.externalstorage.documents", ignoreCase = true)
                            }.map { it.uri }
                            .sortedByDescending { uri ->
                                SongPathNormalizer
                                    .safVolumeAndRelativePath(uri.toString())
                                    ?.second
                                    ?.length
                                    ?: 0
                            }.toList()
                    }.getOrDefault(emptyList())

                val hasMediaStoreRows =
                    songs.any { it.uriString.startsWith("content://media/", ignoreCase = true) }
                val hasAudioPermission = StorageUtils.hasAudioReadPermission(context)
                val mediaIndex =
                    if (hasMediaStoreRows && hasAudioPermission) {
                        StorageUtils.queryMediaStoreAudioIndex(context)
                    } else {
                        null
                    }

                val planned =
                    songs.map { song ->
                        var ref = audioStore.canonicalize(song.uriString, song.folderPath)
                        if (ref.uriString.startsWith("content://media/", ignoreCase = true) && mediaIndex != null) {
                            val liveData = mediaIndex.byUri[ref.uriString]
                            if (liveData != null) {
                                val nextFolder = ref.folderPath.ifBlank { liveData }
                                ref = AudioPersistRef(ref.uriString, nextFolder)
                                if (SongPathNormalizer.isUnderBestiaPop(ref.folderPath)) {
                                    ref = audioStore.canonicalize(ref.uriString, ref.folderPath)
                                }
                            } else if (ref.folderPath.startsWith("/") &&
                                StorageUtils.isPathVolumeMounted(context, ref.folderPath)
                            ) {
                                val relinked =
                                    mediaIndex.byPath[
                                        ref.folderPath
                                            .trim()
                                            .replace('\\', '/')
                                            .lowercase(),
                                    ]
                                if (relinked != null) {
                                    ref = AudioPersistRef(uriString = relinked.first, folderPath = relinked.second)
                                }
                            }
                        } else if (!ref.uriString.startsWith("content://", ignoreCase = true) &&
                            !SongPathNormalizer.isUnderBestiaPop(ref.uriString) &&
                            persistedTrees.isNotEmpty()
                        ) {
                            val safUri =
                                persistedTrees.firstNotNullOfOrNull { treeUri ->
                                    SongPathNormalizer.buildSafDocumentUri(treeUri, ref.uriString)
                                }
                            if (safUri != null) {
                                val parent = File(ref.uriString).parent.orEmpty().ifBlank { ref.folderPath }
                                ref = AudioPersistRef(uriString = safUri, folderPath = parent)
                            }
                        }
                        Triple(song, ref, dedupKeyFor(ref))
                    }
                applyPlannedUriUpdates(planned)
                !hasMediaStoreRows || hasAudioPermission
            } catch (e: Exception) {
                e.printStackTrace()
                CrashReporter.recordNonFatal(
                    e,
                    mapOf("migrate_phase" to "sd_storage_uris"),
                )
                false
            }
        }

    private fun dedupKeyFor(ref: AudioPersistRef): String {
        val resolvedPath =
            SongPathNormalizer
                .resolveFilePath(ref.uriString, ref.folderPath)
                ?.takeIf { it.isNotBlank() && it.startsWith("/") }
                ?.lowercase()
        return resolvedPath ?: ref.uriString.lowercase()
    }

    private data class PlannedClusterPlan(
        val keep: Song,
        val keepRef: AudioPersistRef,
        val drops: List<Song>,
        val targetDuration: Long,
    )

    private fun clusterPlannedUpdates(
        planned: List<Triple<Song, AudioPersistRef, String>>,
    ): List<List<Triple<Song, AudioPersistRef, String>>> {
        if (planned.isEmpty()) return emptyList()
        val parent = IntArray(planned.size) { it }

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun union(
            a: Int,
            b: Int,
        ) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        val byKey = HashMap<String, Int>(planned.size * 2)
        planned.forEachIndexed { idx, (_, ref, dedupKey) ->
            byKey.putIfAbsent("d:$dedupKey", idx)?.let { union(idx, it) }
            byKey.putIfAbsent("u:${ref.uriString.lowercase()}", idx)?.let { union(idx, it) }
        }
        return planned.indices
            .groupBy { find(it) }
            .values
            .map { indices -> indices.map { planned[it] } }
    }

    private suspend fun applyPlannedUriUpdates(planned: List<Triple<Song, AudioPersistRef, String>>) {
        val clusters = clusterPlannedUpdates(planned)
        if (clusters.isEmpty()) return

        val plans =
            clusters.map { members ->
                val keepTriple =
                    if (members.size == 1) {
                        members[0]
                    } else {
                        members.maxWithOrNull(
                            compareBy<Triple<Song, AudioPersistRef, String>> { !it.first.artworkUri.isNullOrBlank() }
                                .thenBy { it.first.durationMs > 0L }
                                .thenBy { SongPathNormalizer.isUnderBestiaPop(it.second.uriString) }
                                .thenBy { it.second.uriString.startsWith("content://", ignoreCase = true) }
                                .thenByDescending { it.first.id },
                        ) ?: members.first()
                    }
                val keep = keepTriple.first
                val keepRef = keepTriple.second
                var targetDuration = keep.durationMs
                val drops = ArrayList<Song>(members.size - 1)
                for ((drop, _, _) in members) {
                    if (drop.id == keep.id) continue
                    if (targetDuration <= 0L && drop.durationMs > 0L) {
                        targetDuration = drop.durationMs
                    }
                    drops.add(drop)
                }
                PlannedClusterPlan(
                    keep = keep,
                    keepRef = keepRef,
                    drops = drops,
                    targetDuration = targetDuration,
                )
            }

        var changed = false
        database.withTransaction {
            // Delete duplicates first so surviving URI updates never collide with dropped rows.
            for (plan in plans) {
                for (drop in plan.drops) {
                    remapPlaylistsThenDelete(dropId = drop.id, keepId = plan.keep.id)
                    changed = true
                }
            }

            val occupiedUris = HashMap<String, Long>(plans.size)
            plans.forEach { occupiedUris[it.keep.uriString] = it.keep.id }
            val pendingUriUpdates =
                plans
                    .filter { it.keep.uriString != it.keepRef.uriString || it.keep.folderPath != it.keepRef.folderPath }
                    .toMutableList()
            val currentUriById = plans.associate { it.keep.id to it.keep.uriString }.toMutableMap()

            while (pendingUriUpdates.isNotEmpty()) {
                var progressed = false
                val iterator = pendingUriUpdates.iterator()
                while (iterator.hasNext()) {
                    val plan = iterator.next()
                    val targetUri = plan.keepRef.uriString
                    val ownerId = occupiedUris[targetUri]
                    if (ownerId == null || ownerId == plan.keep.id) {
                        val existingOutsidePlan =
                            if (targetUri != currentUriById[plan.keep.id]) {
                                musicDao.getSongByUri(targetUri)
                            } else {
                                null
                            }
                        if (existingOutsidePlan != null && existingOutsidePlan.id != plan.keep.id) {
                            remapPlaylistsThenDelete(dropId = existingOutsidePlan.id, keepId = plan.keep.id)
                        }
                        currentUriById[plan.keep.id]?.let { oldUri ->
                            if (occupiedUris[oldUri] == plan.keep.id) {
                                occupiedUris.remove(oldUri)
                            }
                        }
                        musicDao.updateSongUri(plan.keep.id, targetUri, plan.keepRef.folderPath)
                        occupiedUris[targetUri] = plan.keep.id
                        currentUriById[plan.keep.id] = targetUri
                        changed = true
                        iterator.remove()
                        progressed = true
                    }
                }
                if (!progressed) {
                    // Break any URI swap cycle using a temporary unique marker.
                    val cycleHead = pendingUriUpdates.first()
                    val tempUri = "__migrating_uri__${cycleHead.keep.id}"
                    currentUriById[cycleHead.keep.id]?.let { oldUri ->
                        if (occupiedUris[oldUri] == cycleHead.keep.id) {
                            occupiedUris.remove(oldUri)
                        }
                    }
                    musicDao.updateSongUri(cycleHead.keep.id, tempUri, cycleHead.keepRef.folderPath)
                    occupiedUris[tempUri] = cycleHead.keep.id
                    currentUriById[cycleHead.keep.id] = tempUri
                }
            }

            for (plan in plans) {
                if (plan.targetDuration > 0L && plan.targetDuration != plan.keep.durationMs) {
                    musicDao.updateSongDuration(plan.keep.id, plan.targetDuration)
                    changed = true
                }
            }
        }
        if (changed) identityCache.invalidate()
    }

    internal suspend fun remapPlaylistsThenDelete(
        dropId: Long,
        keepId: Long,
    ) {
        remapPlaylistsAndDeleteSong(
            musicDao = musicDao,
            dropId = dropId,
            keepId = keepId,
            mergePlayStats = false,
        )
    }

    suspend fun reconcileDuplicateRemoteSongs() =
        withContext(Dispatchers.IO) {
            try {
                val songs = musicDao.getIdentitySongs()
                if (songs.isEmpty()) return@withContext
                val remoteSongs = songs.filter { it.isRemote }
                if (remoteSongs.isEmpty()) return@withContext
                val localSongs = songs.filter { !it.isRemote }
                if (localSongs.isEmpty()) return@withContext

                val localIndex = TrackMatchKeys.buildLibraryIndex(localSongs)
                val drops = mutableListOf<Pair<Song, Song>>()

                for (remote in remoteSongs) {
                    val matchingLocal = TrackMatchKeys.lookupLocalSong(localIndex, remote)
                    if (matchingLocal != null && !matchingLocal.isRemote) {
                        drops.add(remote to matchingLocal)
                    }
                }

                if (drops.isNotEmpty()) {
                    database.withTransaction {
                        for ((remote, local) in drops) {
                            remapPlaylistsThenDelete(dropId = remote.id, keepId = local.id)
                        }
                    }
                    identityCache.invalidate()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                CrashReporter.recordNonFatal(
                    e,
                    mapOf("migrate_phase" to "reconcile_duplicate_remote_songs"),
                )
            }
        }

    suspend fun migrateLegacyYouTubeMusicSongs() =
        withContext(Dispatchers.IO) {
            try {
                val legacySongs = musicDao.getLegacyYouTubeMusicSongs()
                if (legacySongs.isEmpty()) return@withContext

                for (song in legacySongs) {
                    identifySongMetadata(song)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

    suspend fun migrateDateAddedFromDevice() =
        withContext(Dispatchers.IO) {
            try {
                val songs = musicDao.getIdentitySongs()
                if (songs.isEmpty()) return@withContext
                val updates = ArrayList<Pair<Long, Long>>()
                for (song in songs) {
                    val resolvedDate = resolveDeviceDateForSong(song)
                    if (resolvedDate != null && resolvedDate > 0L && resolvedDate != song.dateAdded) {
                        updates += song.id to resolvedDate
                    }
                }
                if (updates.isEmpty()) return@withContext
                database.withTransaction {
                    for ((id, dateAdded) in updates) {
                        musicDao.updateSongDateAdded(id, dateAdded)
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                CrashReporter.recordNonFatal(
                    e,
                    mapOf("migrate_phase" to "device_date_added"),
                )
            }
        }

    suspend fun migrateEmbeddedFileTags(): List<Song> =
        withContext(Dispatchers.IO) {
            try {
                val songs = musicDao.getIdentitySongs()
                if (songs.isEmpty()) return@withContext emptyList()
                val candidates =
                    songs.filter { song ->
                        IdentifyRanking.isPlaceholderArtist(song.artist) ||
                            IdentifyRanking.isGenericAlbum(song.album) ||
                            IdentifyRanking.isGenericIdentifyTitle(song.title)
                    }
                if (candidates.isEmpty()) return@withContext emptyList()
                val library = identityCache.getSongs()
                val updated = ArrayList<Song>()
                for (song in candidates) {
                    val fallbackTitle =
                        SongPathNormalizer
                            .resolveFilePath(song.uriString, song.folderPath)
                            ?.substringAfterLast('/')
                            ?.substringBeforeLast('.')
                            ?: song.title
                    val meta =
                        try {
                            AudioFileMetadata.fromPath(
                                context = context,
                                path = song.uriString,
                                fallbackTitle = fallbackTitle,
                                artworkIdentifier = "${song.id}_${song.title}",
                                persistEmbeddedArtwork = libraryScanOperator::persistEmbeddedArtwork,
                            )
                        } catch (e: Exception) {
                            e.printStackTrace()
                            continue
                        }
                    val filled = fillSongGapsFromFileTags(song, meta, library + updated)
                    if (filled != song) updated += filled
                }
                if (updated.isNotEmpty()) {
                    database.withTransaction {
                        for (song in updated) {
                            musicDao.updateSong(song)
                        }
                    }
                    syncSongsRelations(database, musicDao, updated)
                    identityCache.remember(updated)
                }
                val byId = songs.associateBy { it.id }.toMutableMap()
                for (song in updated) byId[song.id] = song
                candidates.mapNotNull { byId[it.id] }.filter { needsGapIdentify(it) }
            } catch (e: Exception) {
                e.printStackTrace()
                CrashReporter.recordNonFatal(
                    e,
                    mapOf("migrate_phase" to "embedded_file_tags"),
                )
                emptyList()
            }
        }

    private fun resolveDeviceDateForSong(song: Song): Long? {
        val uri = song.uriString
        if (uri.startsWith("content://media/")) {
            try {
                context.contentResolver
                    .query(
                        uri.toUri(),
                        arrayOf(
                            MediaStore.Audio.Media.DATE_ADDED,
                            MediaStore.Audio.Media.DATE_MODIFIED,
                            MediaStore.Audio.Media.DATA,
                        ),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val dateAddedIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
                            val dateAddedSec = if (dateAddedIdx != -1) cursor.getLong(dateAddedIdx) else 0L
                            val dateModifiedIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)
                            val dateModifiedSec = if (dateModifiedIdx != -1) cursor.getLong(dateModifiedIdx) else 0L
                            val dataIdx = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                            val dataPath = if (dataIdx != -1) cursor.getString(dataIdx) else null

                            return when {
                                dateAddedSec > 0L -> {
                                    dateAddedSec * 1000L
                                }

                                dateModifiedSec > 0L -> {
                                    dateModifiedSec * 1000L
                                }

                                !dataPath.isNullOrBlank() && File(dataPath).exists() && File(dataPath).lastModified() > 0L -> {
                                    File(dataPath).lastModified()
                                }

                                else -> {
                                    null
                                }
                            }
                        }
                    }
            } catch (_: Exception) {
            }
        }

        val directPath =
            SongPathNormalizer.resolveFilePath(song.uriString, song.folderPath)
                ?: song.folderPath.takeIf { it.isNotBlank() && !it.startsWith("content://") }
                ?: song.uriString.takeIf { it.isNotBlank() && !it.startsWith("content://") }

        if (!directPath.isNullOrBlank()) {
            try {
                val f = File(directPath)
                if (f.exists() && f.lastModified() > 0L) {
                    return f.lastModified()
                }
            } catch (_: Exception) {
            }
        }

        if (uri.startsWith("content://")) {
            try {
                context.contentResolver
                    .query(
                        uri.toUri(),
                        arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                            if (idx != -1) {
                                val modified = cursor.getLong(idx)
                                if (modified > 0L) return modified
                            }
                        }
                    }
            } catch (_: Exception) {
            }
        }

        return null
    }
}
