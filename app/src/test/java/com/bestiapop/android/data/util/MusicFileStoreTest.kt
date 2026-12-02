package com.bestiapop.android.data.util

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.db.AppDatabase
import com.bestiapop.android.data.preferences.LibraryPreferencesRepository
import com.bestiapop.android.data.repository.LibraryScanOperator
import com.bestiapop.android.data.repository.RepositoryIdentityCache
import com.bestiapop.android.data.repository.TemporaryRepositoryFileStore
import com.bestiapop.android.testutil.FakeMusicRepository
import com.bestiapop.android.testutil.RoomTestDatabaseRule
import com.bestiapop.android.testutil.TemporaryMusicFiles
import com.bestiapop.android.ui.state.LibraryScanCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.FileNotFoundException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MusicFileStoreTest {
    @get:Rule
    val files = TemporaryMusicFiles()

    @get:Rule
    val database = RoomTestDatabaseRule()

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun playableUri_keepsCanonicalSafContentUriWhenMappedFileNotDirectlyReadable() {
        val store = MusicFileStore(context)
        val safUri =
            "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2FUnreadable.mp3"

        val resolved = store.playableUri(safUri)

        assertEquals(safUri.toUri(), resolved)
    }

    @Test
    fun isAccessPermissionDenied_distinguishesSecurityExceptionFromMissingFile() {
        val authority = "com.bestiapop.test.saf.${UUID.randomUUID()}"
        val controller = Robolectric.buildContentProvider(SafPermissionProvider::class.java).create(authority)
        controller.get()
        val store = MusicFileStore(context)

        val deniedUri = "content://$authority/document/denied"
        val missingUri = "content://$authority/document/missing"

        assertTrue(store.isAccessPermissionDenied(deniedUri))
        assertFalse(store.isAccessPermissionDenied(missingUri))
        assertFalse(store.hasPhysicalFile(missingUri))
    }

    @Test
    fun isExcludedFolderPath_matchesDirectorySegmentsWithoutRejectingTrackNames() {
        val operator =
            LibraryScanOperator(
                context = context,
                database = database.database,
                musicDao = database.musicDao,
                audioStore = TemporaryRepositoryFileStore(files.root),
                identityCache = RepositoryIdentityCache(database.musicDao),
                pruneUnplayableCorruptSongs = { emptyList() },
            )

        assertFalse(operator.isExcludedFolderPath("/storage/emulated/0/Music/MyBand/01 - Alarms.mp3"))
        assertFalse(operator.isExcludedFolderPath("/storage/emulated/0/Music/The Tape Recorder/Song.flac"))
        assertTrue(operator.isExcludedFolderPath("/storage/emulated/0/Alarms/beep.mp3"))
        assertTrue(operator.isExcludedFolderPath("/storage/emulated/0/WhatsApp/Media/WhatsApp Audio/AUD-1.opus"))
        assertTrue(
            operator.isExcludedFolderPath(
                "content://com.android.externalstorage.documents/tree/primary%3ATelegram%2FTelegram%20Audio/document/primary%3ATelegram%2FTelegram%20Audio%2Fmsg.ogg",
            ),
        )
    }

    @Test
    fun warnIfDatabaseWasDowngraded_resetsInitialScanFlagForReimport() =
        runTest {
            val prefs = LibraryPreferencesRepository(context)
            prefs.setInitialScanCompleted(true)
            prefs.setHighestDbVersionSeen(AppDatabase.VERSION + 1)

            val coordinator =
                LibraryScanCoordinator(
                    context = context,
                    scope = backgroundScope,
                    repository = FakeMusicRepository(),
                    libraryPreferences = prefs,
                    identifyProgress = MutableStateFlow(null),
                    identifyImportedGaps = {},
                    toast = {},
                )

            coordinator.warnIfDatabaseWasDowngraded()

            assertFalse(prefs.isInitialScanCompleted())
            assertEquals(AppDatabase.VERSION, prefs.highestDbVersionSeen())
        }

    @Test
    fun canConfirmFileMissing_returnsFalseWhenSdVolumeUnmountedOrPermissionMissing() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)

        val sdPath = "/storage/ABCD-1234/Music/track.mp3"
        val sdSaf =
            "content://com.android.externalstorage.documents/tree/ABCD-1234%3AMusic/document/ABCD-1234%3AMusic%2Ftrack.mp3"
        val sdMedia = "content://media/external/audio/media/999"

        val unmountedStore =
            MusicFileStore(
                context = context,
                pathVolumeMounted = { false },
                safVolumeMounted = { _, _ -> false },
            )
        assertFalse(unmountedStore.canConfirmFileMissing(sdPath, "/storage/ABCD-1234/Music"))
        assertFalse(unmountedStore.canConfirmFileMissing(sdSaf, "/storage/ABCD-1234/Music"))
        assertFalse(unmountedStore.canConfirmFileMissing(sdMedia, sdPath))

        val mountedStore =
            MusicFileStore(
                context = context,
                pathVolumeMounted = { true },
                safVolumeMounted = { _, _ -> true },
            )
        assertTrue(mountedStore.canConfirmFileMissing(sdPath, "/storage/ABCD-1234/Music"))
        assertTrue(mountedStore.canConfirmFileMissing(sdMedia, sdPath))

        shadowApp.denyPermissions(Manifest.permission.READ_MEDIA_AUDIO)
        assertFalse(mountedStore.canConfirmFileMissing(sdPath, "/storage/ABCD-1234/Music"))
        assertFalse(mountedStore.canConfirmFileMissing(sdMedia, sdPath))
    }

    @Test
    fun buildSafDocumentUri_constructsCanonicalDocumentUriForSdSubfolderAndRoot() {
        val subTree = "content://com.android.externalstorage.documents/tree/ABCD-1234%3AMusic".toUri()
        val rootTree = "content://com.android.externalstorage.documents/tree/ABCD-1234%3A".toUri()

        assertEquals(
            "content://com.android.externalstorage.documents/tree/ABCD-1234%3AMusic/document/ABCD-1234%3AMusic%2FAlbum%2F01.mp3",
            SongPathNormalizer.buildSafDocumentUri(subTree, "/storage/ABCD-1234/Music/Album/01.mp3"),
        )
        assertEquals(
            "content://com.android.externalstorage.documents/tree/ABCD-1234%3A/document/ABCD-1234%3AMusic%2F01.mp3",
            SongPathNormalizer.buildSafDocumentUri(rootTree, "/storage/ABCD-1234/Music/01.mp3"),
        )
    }

    @Test
    fun deleteUserConfirmed_failsWithoutDeletingWhenSdUnmounted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)
        val unmountedStore =
            MusicFileStore(
                context = context,
                pathVolumeMounted = { false },
                safVolumeMounted = { _, _ -> false },
            )
        val song =
            com.bestiapop.android.data.model.Song(
                id = 77L,
                title = "SD Song",
                artist = "Artist",
                album = "Album",
                genre = "Rock",
                durationMs = 180_000L,
                uriString =
                    "content://com.android.externalstorage.documents/tree/ABCD-1234%3AMusic/document/ABCD-1234%3AMusic%2Fsaf.mp3",
                folderPath = "/storage/ABCD-1234/Music",
                dateAdded = 1000L,
            )

        val outcome = unmountedStore.deleteUserConfirmed(listOf(song))

        assertTrue(outcome.deletedSongs.isEmpty())
        assertEquals(1, outcome.failedCount)
    }
}

internal class SafPermissionProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        if (uri.lastPathSegment == "denied") {
            throw SecurityException("Permission Denial")
        }
        throw FileNotFoundException("No such file")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String = "audio/mpeg"

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
