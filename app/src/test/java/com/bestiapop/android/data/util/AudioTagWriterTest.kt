package com.bestiapop.android.data.util

import com.bestiapop.android.data.model.Song
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AudioTagWriterTest {
    @Test
    fun supportedExtensions() {
        assertTrue(AudioTagWriter.isSupportedExtension(File("/tmp/a.mp3")))
        assertTrue(AudioTagWriter.isSupportedExtension(File("/tmp/a.m4a")))
        assertTrue(AudioTagWriter.isSupportedExtension(File("/tmp/a.FLAC")))
        assertTrue(AudioTagWriter.isSupportedExtension(File("/tmp/a.ogg")))
        assertFalse(AudioTagWriter.isSupportedExtension(File("/tmp/a.webm")))
        assertFalse(AudioTagWriter.isSupportedExtension(File("/tmp/a.wav")))
    }

    @Test
    fun localArtworkPath_acceptsFileAndAbs() {
        assertEquals("/data/cover.jpg", AudioTagWriter.localArtworkPath("file:///data/cover.jpg"))
        assertEquals("/data/cover.jpg", AudioTagWriter.localArtworkPath("/data/cover.jpg"))
        assertNull(AudioTagWriter.localArtworkPath("https://cdn.example/a.jpg"))
        assertNull(AudioTagWriter.localArtworkPath("content://media/1"))
        assertNull(AudioTagWriter.localArtworkPath(""))
        assertNull(AudioTagWriter.localArtworkPath(null))
    }

    @Test
    fun write_missingFile_isNotWritable() {
        val song =
            com.bestiapop.android.data.model.Song(
                uriString = "/missing/song.mp3",
                title = "T",
                artist = "A",
                album = "Alb",
                folderPath = "/missing",
            )
        val result = AudioTagWriter.write(song, File("/missing/does-not-exist.mp3"))
        assertEquals(TagWriteResult.NotWritable, result)
    }

    @Test
    fun write_unsupportedExt_isUnsupported() {
        val tmp = File.createTempFile("bestiapop-tag", ".webm")
        try {
            tmp.writeBytes(ByteArray(16))
            tmp.setWritable(true)
            val song =
                com.bestiapop.android.data.model.Song(
                    uriString = tmp.absolutePath,
                    title = "T",
                    artist = "A",
                    album = "Alb",
                    folderPath = tmp.parent.orEmpty(),
                )
            assertEquals(TagWriteResult.Unsupported, AudioTagWriter.write(song, tmp))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun write_emptyFile_isNotWritable() {
        val dir = Files.createTempDirectory("bestiapop-empty-tag").toFile()
        try {
            val emptyMp3 = File(dir, "empty.mp3").apply { writeBytes(ByteArray(0)) }
            val song =
                Song(
                    uriString = emptyMp3.absolutePath,
                    title = "T",
                    artist = "A",
                    album = "Alb",
                    folderPath = dir.absolutePath,
                )
            assertEquals(TagWriteResult.NotWritable, AudioTagWriter.write(song, emptyMp3))
            assertEquals(1, dir.listFiles()?.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun write_corruptAudio_preservesOriginalBytesAndCleansStaging() {
        val dir = Files.createTempDirectory("bestiapop-corrupt-tag").toFile()
        try {
            val originalBytes = "not-a-valid-mp3-payload".toByteArray()
            val badMp3 = File(dir, "broken.mp3").apply { writeBytes(originalBytes) }
            val song =
                Song(
                    uriString = badMp3.absolutePath,
                    title = "T",
                    artist = "A",
                    album = "Alb",
                    folderPath = dir.absolutePath,
                )

            val result = AudioTagWriter.write(song, badMp3)

            assertTrue(result is TagWriteResult.IoError)
            assertArrayEquals(originalBytes, badMp3.readBytes())
            assertEquals(listOf("broken.mp3"), dir.listFiles()?.map { it.name })
        } finally {
            dir.deleteRecursively()
        }
    }
}
