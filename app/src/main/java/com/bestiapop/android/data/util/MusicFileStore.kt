package com.bestiapop.android.data.util

import android.app.RecoverableSecurityException
import android.content.Context
import android.content.IntentSender
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.domain.repository.DeviceDeleteOutcome
import com.bestiapop.android.domain.repository.PendingDeviceDeleteConfirmation
import java.io.File

/**
 * Single I/O facade for local audio: persist identity, ExoPlayer Uri, open, write, delete.
 * Callers must not branch on content:// vs file:// vs abs path.
 */
class MusicFileStore internal constructor(
    private val context: Context,
    private val pathVolumeMounted: ((String) -> Boolean)? = null,
    private val safVolumeMounted: ((String, String?) -> Boolean)? = null,
) {
    constructor(context: Context) : this(context, null, null)

    fun canonicalize(
        uriString: String,
        folderPath: String = "",
    ): AudioPersistRef = AudioPersistRef.canonicalize(uriString, folderPath)

    fun playableUri(ref: AudioPersistRef): Uri {
        directFilePath(ref)?.let { return Uri.fromFile(File(it)) }
        val raw = ref.uriString.trim()
        if (raw.isEmpty()) return Uri.EMPTY
        return raw.toUri()
    }

    fun playableUri(
        uriString: String,
        folderPath: String = "",
    ): Uri = playableUri(canonicalize(uriString, folderPath))

    fun openRead(ref: AudioPersistRef): ParcelFileDescriptor? =
        try {
            val abs = directFilePath(ref)
            if (abs != null) {
                ParcelFileDescriptor.open(File(abs), ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                context.contentResolver.openFileDescriptor(playableUri(ref), "r")
            }
        } catch (_: Exception) {
            null
        }

    fun applyDataSource(
        retriever: MediaMetadataRetriever,
        ref: AudioPersistRef,
    ) {
        val abs = directFilePath(ref)
        if (abs != null) {
            retriever.setDataSource(abs)
        } else {
            retriever.setDataSource(context, playableUri(ref))
        }
    }

    fun applyDataSource(
        extractor: MediaExtractor,
        ref: AudioPersistRef,
    ) {
        val abs = directFilePath(ref)
        if (abs != null) {
            extractor.setDataSource(abs)
        } else {
            extractor.setDataSource(context, playableUri(ref), null)
        }
    }

    fun applyDataSource(
        player: MediaPlayer,
        ref: AudioPersistRef,
    ) {
        val abs = directFilePath(ref)
        if (abs != null) {
            player.setDataSource(abs)
        } else {
            player.setDataSource(context, playableUri(ref))
        }
    }

    fun prepareWrite(
        displayName: String,
        mime: String = StorageUtils.mimeFromFileName(displayName),
    ): StorageUtils.PendingWrite = StorageUtils.prepareWrite(context, displayName, mime)

    fun delete(ref: AudioPersistRef) {
        val uri = ref.uriString
        val abs = SongPathNormalizer.resolveFilePath(uri, ref.folderPath)
        val appManaged = !abs.isNullOrBlank() && SongPathNormalizer.isSafeToDeleteAppManagedFile(abs)
        // The MediaStore branch used to run before (and without) this guard, so callers that only
        // meant to drop an app row — saveUploadedSong, the "Sobrescribir" download policy — could
        // delete a foreign file the user never asked to remove.
        if (appManaged && uri.startsWith("content://media/", ignoreCase = true)) {
            runCatching { context.contentResolver.delete(uri.toUri(), null, null) }
        }
        if (appManaged) {
            StorageUtils.deleteManagedAudio(context, abs!!)
        }
        val fileName = SongPathNormalizer.fileName(uri, ref.folderPath)
        if (fileName.isNotEmpty()) {
            val oldUpload = File(context.getExternalFilesDir(null), "UploadedMusic")
            val oldDownload = File(context.getExternalFilesDir(null), "DownloadedMusic")
            if (oldUpload.exists()) File(oldUpload, fileName).takeIf { it.exists() }?.delete()
            if (oldDownload.exists()) File(oldDownload, fileName).takeIf { it.exists() }?.delete()
        }
    }

    /**
     * Explicit user-confirmed deletion ("Eliminar del dispositivo"): handles app-managed files,
     * writable SAF/POSIX files outside `Music/BestiaPop`, and MediaStore-backed system confirmation
     * (`MediaStore.createDeleteRequest` on API 30+ / `RecoverableSecurityException` on API 29).
     */
    fun deleteUserConfirmed(songs: List<Song>): DeviceDeleteOutcome {
        if (songs.isEmpty()) return DeviceDeleteOutcome(deletedSongs = emptyList())
        val deletedSongs = ArrayList<Song>(songs.size)
        val pendingMediaUris = ArrayList<Pair<Song, Uri>>()
        var failedCount = 0

        songs.forEachIndexed { index, song ->
            val ref = canonicalize(song.uriString, song.folderPath)
            when (val outcome = deleteSingleUserConfirmed(ref)) {
                SingleDeleteOutcome.Deleted -> {
                    deletedSongs.add(song)
                }

                is SingleDeleteOutcome.NeedsMediaStoreConfirmation -> {
                    if (outcome.intentSender != null) {
                        val qPendingConfirmation =
                            PendingDeviceDeleteConfirmation(
                                songs = listOf(song),
                                intentSender = outcome.intentSender,
                                remainingSongs = songs.drop(index + 1),
                            )
                        return DeviceDeleteOutcome(
                            deletedSongs = deletedSongs,
                            pendingConfirmation = qPendingConfirmation,
                            failedCount = failedCount,
                        )
                    } else {
                        pendingMediaUris.add(song to outcome.mediaUri)
                    }
                }

                SingleDeleteOutcome.Failed -> {
                    failedCount++
                }
            }
        }

        val pendingConfirmation =
            if (pendingMediaUris.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val sender =
                        MediaStore
                            .createDeleteRequest(
                                context.contentResolver,
                                pendingMediaUris.map { it.second },
                            ).intentSender
                    PendingDeviceDeleteConfirmation(
                        songs = pendingMediaUris.map { it.first },
                        intentSender = sender,
                    )
                }.getOrElse {
                    failedCount += pendingMediaUris.size
                    null
                }
            } else {
                failedCount += pendingMediaUris.size
                null
            }

        return DeviceDeleteOutcome(
            deletedSongs = deletedSongs,
            pendingConfirmation = pendingConfirmation,
            failedCount = failedCount,
        )
    }

    private sealed interface SingleDeleteOutcome {
        data object Deleted : SingleDeleteOutcome

        data class NeedsMediaStoreConfirmation(
            val mediaUri: Uri,
            val intentSender: IntentSender? = null,
        ) : SingleDeleteOutcome

        data object Failed : SingleDeleteOutcome
    }

    private fun deleteSingleUserConfirmed(ref: AudioPersistRef): SingleDeleteOutcome {
        val uri = ref.uriString
        val abs = SongPathNormalizer.resolveFilePath(uri, ref.folderPath)
        if (!abs.isNullOrBlank() && SongPathNormalizer.isSafeToDeleteAppManagedFile(abs)) {
            delete(ref)
            return SingleDeleteOutcome.Deleted
        }
        if (uri.startsWith("remote://", ignoreCase = true)) {
            return SingleDeleteOutcome.Deleted
        }
        if (canConfirmFileMissing(ref)) {
            return SingleDeleteOutcome.Deleted
        }
        if (!hasPhysicalFile(ref)) {
            return SingleDeleteOutcome.Failed
        }

        if (uri.startsWith("content://media/", ignoreCase = true)) {
            return deleteViaMediaStore(uri.toUri(), abs)
        }

        if (uri.startsWith("content://", ignoreCase = true)) {
            val safUri = uri.toUri()
            val deletedDoc =
                runCatching {
                    DocumentsContract.deleteDocument(context.contentResolver, safUri)
                }.getOrDefault(false)
            if (deletedDoc) return SingleDeleteOutcome.Deleted

            if (!abs.isNullOrBlank()) {
                val direct = File(abs)
                if (direct.isFile && direct.canWrite() && direct.delete()) {
                    StorageUtils.scanFile(context, abs)
                    return SingleDeleteOutcome.Deleted
                }
            }

            val mediaUri =
                StorageUtils.findMediaStoreAudioUri(
                    context = context,
                    absPath = abs,
                    displayName = SongPathNormalizer.fileName(uri, ref.folderPath),
                )
            if (mediaUri != null) {
                return deleteViaMediaStore(mediaUri, abs)
            }
            return SingleDeleteOutcome.Failed
        }

        if (!abs.isNullOrBlank()) {
            val file = File(abs)
            if (!file.exists()) return SingleDeleteOutcome.Deleted
            if (file.canWrite() && file.delete()) {
                StorageUtils.scanFile(context, abs)
                return SingleDeleteOutcome.Deleted
            }
            val mediaUri =
                StorageUtils.findMediaStoreAudioUri(
                    context = context,
                    absPath = abs,
                    displayName = file.name,
                )
            if (mediaUri != null) {
                return deleteViaMediaStore(mediaUri, abs)
            }
        }
        return SingleDeleteOutcome.Failed
    }

    private fun deleteViaMediaStore(
        mediaUri: Uri,
        absPath: String?,
    ): SingleDeleteOutcome {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val direct =
                try {
                    context.contentResolver.delete(mediaUri, null, null) > 0
                } catch (_: SecurityException) {
                    false
                }
            return if (direct) {
                SingleDeleteOutcome.Deleted
            } else {
                SingleDeleteOutcome.NeedsMediaStoreConfirmation(mediaUri)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return try {
                if (context.contentResolver.delete(mediaUri, null, null) > 0) {
                    SingleDeleteOutcome.Deleted
                } else {
                    SingleDeleteOutcome.Failed
                }
            } catch (rse: RecoverableSecurityException) {
                SingleDeleteOutcome.NeedsMediaStoreConfirmation(
                    mediaUri = mediaUri,
                    intentSender = rse.userAction.actionIntent.intentSender,
                )
            } catch (_: SecurityException) {
                SingleDeleteOutcome.Failed
            }
        }

        val deletedRow = runCatching { context.contentResolver.delete(mediaUri, null, null) > 0 }.getOrDefault(false)
        val deletedFile = !absPath.isNullOrBlank() && runCatching { File(absPath).delete() }.getOrDefault(false)
        return if (deletedRow || deletedFile) SingleDeleteOutcome.Deleted else SingleDeleteOutcome.Failed
    }

    fun listManaged(): List<File> = StorageUtils.listManagedAudioFiles(context)

    fun listManagedNames(): Set<String> = StorageUtils.listAudioFileNames(context)

    /**
     * Filesystem [File] safe for direct I/O (tag write). Null for MediaStore content://
     * or missing/non-writable paths.
     */
    fun writableFile(ref: AudioPersistRef): File? {
        val abs = directFilePath(ref) ?: return null
        val file = File(abs)
        return file.takeIf { it.isFile && it.canWrite() }
    }

    fun writableFile(
        uriString: String,
        folderPath: String = "",
    ): File? = writableFile(canonicalize(uriString, folderPath))

    /** Filesystem [File] safe for tag reads. Null for MediaStore content:// or missing files. */
    fun readableFile(ref: AudioPersistRef): File? {
        val abs = directFilePath(ref) ?: return null
        val file = File(abs)
        return file.takeIf { it.isFile && it.canRead() }
    }

    fun readableFile(
        uriString: String,
        folderPath: String = "",
    ): File? = readableFile(canonicalize(uriString, folderPath))

    /** Checks if the underlying physical audio file exists on the filesystem or can be opened via ContentResolver. */
    fun hasPhysicalFile(ref: AudioPersistRef): Boolean {
        val abs = directFilePath(ref)
        if (abs != null) {
            val file = File(abs)
            if (file.isFile && file.length() > 0L) {
                return true
            }
        }
        val folder = ref.folderPath.trim()
        if (!ref.uriString.startsWith("content://", ignoreCase = true) &&
            folder.startsWith("/") &&
            !folder.contains("://")
        ) {
            val f = File(folder)
            if (f.isFile && f.length() > 0L) {
                return true
            }
        }
        if (ref.uriString.startsWith("content://", ignoreCase = true)) {
            return try {
                openRead(ref)?.use { pfd ->
                    pfd.statSize > 0L || pfd.statSize == -1L
                } ?: false
            } catch (_: Exception) {
                false
            }
        }
        return false
    }

    fun hasPhysicalFile(
        uriString: String,
        folderPath: String = "",
    ): Boolean = hasPhysicalFile(canonicalize(uriString, folderPath))

    /**
     * Returns true when opening a `content://` URI fails strictly due to a missing or revoked
     * grant (`SecurityException`), so callers avoid deleting SAF songs whose files still exist.
     */
    fun isAccessPermissionDenied(ref: AudioPersistRef): Boolean {
        if (!ref.uriString.startsWith("content://", ignoreCase = true)) return false
        return try {
            context.contentResolver.openFileDescriptor(playableUri(ref), "r")?.close()
            false
        } catch (_: SecurityException) {
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isAccessPermissionDenied(
        uriString: String,
        folderPath: String = "",
    ): Boolean = isAccessPermissionDenied(canonicalize(uriString, folderPath))

    /**
     * Returns true only when [ref] has no readable physical file AND the underlying volume and
     * permissions allow verifying absence. Prevents pruning SD card or SAF songs when the volume
     * is unmounted/mounting or when storage/SAF permissions were revoked.
     */
    fun canConfirmFileMissing(ref: AudioPersistRef): Boolean {
        if (ref.uriString.startsWith("remote://", ignoreCase = true)) return false
        if (hasPhysicalFile(ref)) return false

        val uri = ref.uriString.trim()
        val abs = SongPathNormalizer.resolveFilePath(uri, ref.folderPath)

        if (uri.startsWith("content://media/", ignoreCase = true)) {
            if (!StorageUtils.hasAudioReadPermission(context)) return false
            if (isAccessPermissionDenied(ref)) return false
            if (!abs.isNullOrBlank() && !checkPathVolumeMounted(abs)) return false
            if (!abs.isNullOrBlank()) {
                val direct = File(abs)
                if (direct.isFile && direct.length() > 0L) return false
            }
            return true
        }

        if (uri.startsWith("content://", ignoreCase = true)) {
            if (isAccessPermissionDenied(ref)) return false
            val safVolume = SongPathNormalizer.safVolumeId(uri)
            if (safVolume != null) {
                if (!checkSafVolumeMounted(safVolume, abs)) return false
            } else if (!abs.isNullOrBlank() && !checkPathVolumeMounted(abs)) {
                return false
            }
            return true
        }

        if (!abs.isNullOrBlank() && SongPathNormalizer.isExternalSharedStoragePath(abs)) {
            if (!StorageUtils.hasAudioReadPermission(context)) return false
            if (!checkPathVolumeMounted(abs)) return false
        }
        return true
    }

    fun canConfirmFileMissing(
        uriString: String,
        folderPath: String = "",
    ): Boolean = canConfirmFileMissing(canonicalize(uriString, folderPath))

    private fun checkPathVolumeMounted(absPath: String): Boolean =
        pathVolumeMounted?.invoke(absPath) ?: StorageUtils.isPathVolumeMounted(context, absPath)

    private fun checkSafVolumeMounted(
        volumeId: String,
        absPath: String?,
    ): Boolean = safVolumeMounted?.invoke(volumeId, absPath) ?: StorageUtils.isSafVolumeMounted(context, volumeId, absPath)

    /**
     * Filesystem path safe for direct File I/O. Never returns MediaStore DATA for
     * content://media, and only resolves other content:// URIs (such as SAF document URIs)
     * when the mapped POSIX file is actually readable at runtime.
     */
    private fun directFilePath(ref: AudioPersistRef): String? {
        if (ref.uriString.startsWith("content://media/", ignoreCase = true)) return null
        if (ref.uriString.startsWith("content://", ignoreCase = true)) {
            val mapped = SongPathNormalizer.toAbsolutePath(ref.uriString) ?: return null
            return mapped.takeIf { path ->
                val file = File(path)
                file.isFile && file.canRead()
            }
        }
        SongPathNormalizer.toAbsolutePath(ref.uriString)?.let { return it }
        val resolved = SongPathNormalizer.resolveFilePath(ref.uriString, ref.folderPath)
        return resolved?.takeIf { it.startsWith("/") }
    }
}
