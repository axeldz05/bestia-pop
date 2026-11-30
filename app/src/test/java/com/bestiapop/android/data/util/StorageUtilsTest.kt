package com.bestiapop.android.data.util

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StorageUtilsTest {
    @Test
    fun mimeFromFileName_mapsCommonAudioExts() {
        assertEquals("audio/mpeg", StorageUtils.mimeFromFileName("a.mp3"))
        assertEquals("audio/flac", StorageUtils.mimeFromFileName("A.FLAC"))
        assertEquals("audio/mp4", StorageUtils.mimeFromFileName("x.m4a"))
        assertEquals("audio/*", StorageUtils.mimeFromFileName("x.bin"))
    }

    @Test
    fun isBestiaPopLocation_matchesRelativeAndDataPaths() {
        assertTrue(StorageUtils.isBestiaPopLocation("Music/BestiaPop/", null))
        assertTrue(StorageUtils.isBestiaPopLocation("Music/BestiaPop", "/storage/emulated/0/Music/BestiaPop/a.mp3"))
        assertTrue(
            StorageUtils.isBestiaPopLocation(
                null,
                "/storage/emulated/0/Music/BestiaPop/Radiohead_Creep.mp3",
            ),
        )
        assertFalse(StorageUtils.isBestiaPopLocation("Music/Other/", "/storage/emulated/0/Download/a.mp3"))
        assertFalse(StorageUtils.isBestiaPopLocation(null, "/storage/emulated/0/Music/a.mp3"))
    }

    @Test
    fun userVisibleMusicDirLabel_isSpanishMusicFolder() {
        assertEquals("Música/BestiaPop", StorageUtils.userVisibleMusicDirLabel())
    }

    @Test
    fun formatByteCount_scalesUnits() {
        assertEquals("512 B", StorageUtils.formatByteCount(512))
        assertEquals("1.0 KB", StorageUtils.formatByteCount(1024))
        assertEquals("1.5 MB", StorageUtils.formatByteCount((1.5 * 1024 * 1024).toLong()))
        assertEquals("1.00 GB", StorageUtils.formatByteCount(1024L * 1024L * 1024L))
    }

    @Test
    fun prepareWrite_stagesAndPublishesWithoutLeavingStagingFile() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pending = StorageUtils.prepareWrite(context, "staged_song.m4a")
        assertTrue(pending.stagingFile.parentFile?.exists() == true)
        pending.stagingFile.writeText("audio-payload")

        val publishedPath = pending.publish()
        val destFile = File(publishedPath)
        try {
            assertTrue(destFile.exists())
            assertEquals("audio-payload", destFile.readText())
            assertFalse(pending.stagingFile.exists())
        } finally {
            destFile.delete()
        }
    }

    @Test
    fun prepareWrite_emptyStagingThrowsWithoutPublishing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pending = StorageUtils.prepareWrite(context, "empty_should_fail.m4a")
        pending.stagingFile.writeBytes(ByteArray(0))

        var threw = false
        try {
            pending.publish()
        } catch (_: java.io.IOException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(pending.stagingFile.exists())
        assertFalse(File(StorageUtils.publicBestiaPopDir(), "empty_should_fail.m4a").exists())
    }
}
