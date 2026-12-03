package com.bestiapop.android.data.util

import com.bestiapop.android.data.model.Song
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.images.ArtworkFactory
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

private const val MAX_EMBED_ARTWORK_BYTES = 10L * 1024L * 1024L

sealed class TagWriteResult {
    data object Success : TagWriteResult()

    data object Unsupported : TagWriteResult()

    data object NotWritable : TagWriteResult()

    data object PostponedActivePlayback : TagWriteResult()

    data class IoError(
        val message: String,
    ) : TagWriteResult()
}

data class TagSyncSummary(
    val updated: Int = 0,
    val skipped: Int = 0,
    val errors: Int = 0,
)

/**
 * Writes Room [Song] metadata into local audio file tags (jaudiotagger).
 * Stages modifications in a temporary copy and verifies readability before swapping
 * atomically so failed or interrupted writes cannot corrupt the original audio file.
 * Supports mp3 / m4a / flac / ogg; other extensions -> [TagWriteResult.Unsupported].
 */
object AudioTagWriter {
    internal val SUPPORTED_EXT = setOf("mp3", "m4a", "mp4", "flac", "ogg", "oga")
    private val stagingSeq = AtomicLong(0L)

    fun isSupportedExtension(file: File): Boolean = file.extension.lowercase() in SUPPORTED_EXT

    fun write(
        song: Song,
        file: File,
    ): TagWriteResult {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return TagWriteResult.NotWritable
        if (!file.canWrite()) return TagWriteResult.NotWritable
        if (!isSupportedExtension(file)) return TagWriteResult.Unsupported
        val parent = file.parentFile ?: return TagWriteResult.NotWritable
        if (!parent.canWrite()) return TagWriteResult.NotWritable

        val stamp = "${System.nanoTime()}_${stagingSeq.incrementAndGet()}"
        // Keep the original extension so jaudiotagger picks the matching audio format codec.
        val stagingFile = File(parent, ".bp_tag_${stamp}_${file.name}")
        val backupFile = File(parent, ".bp_bak_${stamp}_${file.name}")
        return try {
            file.inputStream().use { input ->
                copyTransferToFile(input = input, destination = stagingFile, syncToDisk = true)
            }
            val audioFile = AudioFileIO.read(stagingFile)
            val tag = audioFile.tagOrCreateAndSetDefault
            tag.setField(FieldKey.TITLE, song.title.ifBlank { "Unknown Track" })
            tag.setField(FieldKey.ARTIST, song.artist.ifBlank { "Unknown Artist" })
            tag.setField(FieldKey.ALBUM, song.album.ifBlank { "Unknown Album" })
            tag.setField(FieldKey.GENRE, song.genre.ifBlank { "Music" })
            if (song.year > 0) {
                tag.setField(FieldKey.YEAR, song.year.toString())
            } else {
                tag.deleteField(FieldKey.YEAR)
            }
            val track = albumTrackDisplayNumber(song.trackNumber)
            if (track > 0) {
                tag.setField(FieldKey.TRACK, track.toString())
            } else {
                tag.deleteField(FieldKey.TRACK)
            }
            writeArtworkIfLocal(tag, song.artworkUri)
            audioFile.commit()

            if (!stagingFile.exists() || stagingFile.length() <= 0L) {
                throw IOException("Tagged output file is empty")
            }
            // Verify the rewritten container parses cleanly before replacing the original file.
            AudioFileIO.read(stagingFile)

            try {
                java.nio.file.Files.move(
                    stagingFile.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: IOException) {
                if (!file.renameTo(backupFile)) {
                    return TagWriteResult.IoError("No se pudo respaldar el archivo antes de escribir tags")
                }
                if (!stagingFile.renameTo(file)) {
                    val restored = backupFile.renameTo(file)
                    return TagWriteResult.IoError(
                        if (restored) {
                            "No se pudo reemplazar el archivo con tags actualizados"
                        } else {
                            "Error crítico al restaurar archivo desde respaldo (${backupFile.name})"
                        },
                    )
                }
                backupFile.delete()
            }
            TagWriteResult.Success
        } catch (e: Exception) {
            TagWriteResult.IoError(e.message ?: e.javaClass.simpleName)
        } finally {
            if (stagingFile.exists()) {
                runCatching { stagingFile.delete() }
            }
            if (backupFile.exists() && file.exists() && file.length() > 0L) {
                runCatching { backupFile.delete() }
            }
        }
    }

    private fun writeArtworkIfLocal(
        tag: org.jaudiotagger.tag.Tag,
        artworkUri: String?,
    ) {
        val path = localArtworkPath(artworkUri) ?: return
        val artFile = File(path)
        if (!artFile.isFile || !artFile.canRead()) return
        val length = artFile.length()
        if (length <= 0L || length > MAX_EMBED_ARTWORK_BYTES) return
        runCatching {
            val artwork = ArtworkFactory.createArtworkFromFile(artFile)
            tag.deleteArtworkField()
            tag.setField(artwork)
        }
    }

    /** Absolute path for file:// or bare filesystem URIs; null for http/content CDN. */
    fun localArtworkPath(artworkUri: String?): String? {
        val raw = artworkUri?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val lower = raw.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return null
        if (lower.startsWith("content://")) return null
        if (lower.startsWith("file:")) {
            // Avoid Android Uri stub quirks in JVM unit tests: strip file: / file:// prefix.
            val stripped = raw.removePrefix("file://").removePrefix("file:")
            return stripped.takeIf { it.startsWith("/") }
        }
        return raw.takeIf { it.startsWith("/") }
    }
}
