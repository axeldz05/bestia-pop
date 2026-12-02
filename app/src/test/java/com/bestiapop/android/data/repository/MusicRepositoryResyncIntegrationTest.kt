package com.bestiapop.android.data.repository

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.db.PlaylistEntity
import com.bestiapop.android.data.db.PlaylistSongCrossRef
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.util.MusicFileStore
import com.bestiapop.android.testutil.MediumTest
import com.bestiapop.android.testutil.RoomTestDatabaseRule
import com.bestiapop.android.testutil.TemporaryMusicFiles
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@Category(MediumTest::class)
class MusicRepositoryResyncIntegrationTest {
    @get:Rule
    val database = RoomTestDatabaseRule()

    @get:Rule
    val files = TemporaryMusicFiles()

    @Test
    fun resyncAppManagedMusic_rebuildsOneRow_once() =
        runTest {
            val managed = files.create("Fixture Artist - Recovered.wav", byteArrayOf(1, 2, 3))
            val repository =
                MusicRepository(
                    context = ApplicationProvider.getApplicationContext(),
                    database = database.database,
                    audioStore = TemporaryRepositoryFileStore(files.root),
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )

            val firstCount = repository.resyncAppManagedMusic()
            val secondCount = repository.resyncAppManagedMusic()

            val persisted = database.musicDao.getAllSongs().single()
            assertEquals(1, firstCount.size)
            assertEquals(0, secondCount.size)
            assertEquals(managed.absolutePath, persisted.uriString)
            assertEquals("Fixture Artist", persisted.artist)
            assertEquals("Recovered", persisted.title)
        }

    @Test
    fun resyncAppManagedMusic_ignoresCorruptTrackNumberZeroDurationFiles() =
        runTest {
            files.create("08.______.mp3", byteArrayOf(1, 2, 3))
            val repository =
                MusicRepository(
                    context = ApplicationProvider.getApplicationContext(),
                    database = database.database,
                    audioStore = TemporaryRepositoryFileStore(files.root),
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )

            val count = repository.resyncAppManagedMusic()
            assertEquals(0, count.size)
            assertEquals(0, database.musicDao.getAllSongs().size)
        }

    @Test
    fun pruneUnplayableCorruptSongs_removesZeroDurationZombieTrack() =
        runTest {
            val repository =
                MusicRepository(
                    context = ApplicationProvider.getApplicationContext(),
                    database = database.database,
                    audioStore = TemporaryRepositoryFileStore(files.root),
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )
            val corruptSong =
                com.bestiapop.android.data.model.Song(
                    id = 0,
                    title = "08",
                    artist = "Unknown Artist",
                    album = "Unknown Album",
                    genre = "Unknown",
                    durationMs = 0L,
                    artworkUri = null,
                    uriString = "/storage/emulated/0/Music/BestiaPop/08.______.mp3",
                    folderPath = "/storage/emulated/0/Music/BestiaPop",
                    trackNumber = 8,
                    year = 0,
                    dateAdded = 1000L,
                )
            database.musicDao.insertSong(corruptSong)
            assertEquals(1, database.musicDao.getAllSongs().size)

            val pruned = repository.pruneUnplayableCorruptSongs()
            assertEquals(1, pruned.size)
            assertEquals("08", pruned.single().title)
            assertEquals(0, database.musicDao.getAllSongs().size)
        }

    @Test
    fun pruneUnplayableCorruptSongs_removesLocalSongWithoutPhysicalFile() =
        runTest {
            val repository =
                MusicRepository(
                    context = ApplicationProvider.getApplicationContext(),
                    database = database.database,
                    audioStore = TemporaryRepositoryFileStore(files.root),
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )
            val missingSong =
                com.bestiapop.android.data.model.Song(
                    id = 0,
                    title = "Missing Track",
                    artist = "Artist",
                    album = "Album",
                    genre = "Rock",
                    durationMs = 180_000L,
                    artworkUri = null,
                    uriString = "${files.root.absolutePath}/non_existent_file.mp3",
                    folderPath = files.root.absolutePath,
                    trackNumber = 1,
                    year = 2024,
                    dateAdded = 1000L,
                )
            database.musicDao.insertSong(missingSong)
            assertEquals(1, database.musicDao.getAllSongs().size)

            val pruned = repository.pruneUnplayableCorruptSongs()
            assertEquals(1, pruned.size)
            assertEquals("Missing Track", pruned.single().title)
            assertEquals(0, database.musicDao.getAllSongs().size)
        }

    @Test
    fun pruneUnplayableCorruptSongs_keepsLocalSongWithExistingPhysicalFile() =
        runTest {
            val file = files.create("Artist - Present.mp3", byteArrayOf(1, 2, 3, 4, 5))
            val repository =
                MusicRepository(
                    context = ApplicationProvider.getApplicationContext(),
                    database = database.database,
                    audioStore = TemporaryRepositoryFileStore(files.root),
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )
            val presentSong =
                com.bestiapop.android.data.model.Song(
                    id = 0,
                    title = "Present Track",
                    artist = "Artist",
                    album = "Album",
                    genre = "Rock",
                    durationMs = 180_000L,
                    artworkUri = null,
                    uriString = file.absolutePath,
                    folderPath = files.root.absolutePath,
                    trackNumber = 1,
                    year = 2024,
                    dateAdded = 1000L,
                )
            database.musicDao.insertSong(presentSong)
            assertEquals(1, database.musicDao.getAllSongs().size)

            val pruned = repository.pruneUnplayableCorruptSongs()
            assertEquals(0, pruned.size)
            assertEquals(1, database.musicDao.getAllSongs().size)
        }

    @Test
    fun pruneUnplayableCorruptSongs_neverPrunesRemoteSongs() =
        runTest {
            val repository =
                MusicRepository(
                    context = ApplicationProvider.getApplicationContext(),
                    database = database.database,
                    audioStore = TemporaryRepositoryFileStore(files.root),
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )
            val remoteSong =
                com.bestiapop.android.data.model.Song(
                    id = 0,
                    title = "Stream Track",
                    artist = "Artist",
                    album = "Album",
                    genre = "Pop",
                    durationMs = 210_000L,
                    artworkUri = null,
                    uriString = "remote://catalog/123456",
                    folderPath = "",
                    trackNumber = 1,
                    year = 2024,
                    dateAdded = 1000L,
                )
            database.musicDao.insertSong(remoteSong)
            assertEquals(1, database.musicDao.getAllSongs().size)

            val pruned = repository.pruneUnplayableCorruptSongs()
            assertEquals(0, pruned.size)
            assertEquals(1, database.musicDao.getAllSongs().size)
        }

    @Test
    fun pruneUnplayableCorruptSongs_withBatchCallback_reportsPrunedBatches() =
        runTest {
            val repository =
                MusicRepository(
                    context = ApplicationProvider.getApplicationContext(),
                    database = database.database,
                    audioStore = TemporaryRepositoryFileStore(files.root),
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )
            val missingSong =
                com.bestiapop.android.data.model.Song(
                    id = 0,
                    title = "Missing Track 1",
                    artist = "Artist",
                    album = "Album",
                    genre = "Rock",
                    durationMs = 180_000L,
                    artworkUri = null,
                    uriString = "${files.root.absolutePath}/non_existent_1.mp3",
                    folderPath = files.root.absolutePath,
                    trackNumber = 1,
                    year = 2024,
                    dateAdded = 1000L,
                )
            database.musicDao.insertSong(missingSong)

            val batches = mutableListOf<List<com.bestiapop.android.data.model.Song>>()
            val pruned =
                repository.pruneUnplayableCorruptSongs(
                    throttleDelayMs = 0L,
                    onBatchPruned = { batches.add(it) },
                )
            assertEquals(1, pruned.size)
            assertEquals(1, batches.size)
            assertEquals("Missing Track 1", batches.single().single().title)
            assertEquals(0, database.musicDao.getAllSongs().size)
        }

    @Test
    fun pruneUnplayableCorruptSongs_preservesSdSongsWhenVolumeUnmounted() =
        runTest {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)
            val unmountedStore =
                AndroidRepositoryFileStore(
                    MusicFileStore(
                        context = app,
                        pathVolumeMounted = { false },
                        safVolumeMounted = { _, _ -> false },
                    ),
                )
            val repository =
                MusicRepository(
                    context = app,
                    database = database.database,
                    audioStore = unmountedStore,
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )
            database.musicDao.insertSongs(
                listOf(
                    Song(
                        title = "SD POSIX",
                        artist = "Artist",
                        album = "Album",
                        genre = "Rock",
                        durationMs = 180_000L,
                        uriString = "/storage/ABCD-1234/Music/posix.mp3",
                        folderPath = "/storage/ABCD-1234/Music",
                        dateAdded = 1000L,
                    ),
                    Song(
                        title = "SD SAF",
                        artist = "Artist",
                        album = "Album",
                        genre = "Rock",
                        durationMs = 180_000L,
                        uriString =
                            "content://com.android.externalstorage.documents/tree/ABCD-1234%3AMusic/document/ABCD-1234%3AMusic%2Fsaf.mp3",
                        folderPath = "/storage/ABCD-1234/Music",
                        dateAdded = 1000L,
                    ),
                    Song(
                        title = "SD MediaStore",
                        artist = "Artist",
                        album = "Album",
                        genre = "Rock",
                        durationMs = 180_000L,
                        uriString = "content://media/external/audio/media/404",
                        folderPath = "/storage/ABCD-1234/Music/media.mp3",
                        dateAdded = 1000L,
                    ),
                ),
            )

            val pruned = repository.pruneUnplayableCorruptSongs(throttleDelayMs = 0L)

            assertEquals(0, pruned.size)
            assertEquals(3, database.musicDao.getAllSongs().size)
        }

    @Test
    fun migrateStorageAndSdUris_relinksStaleMediaStoreUriAndPreservesPlaylist() =
        runTest {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)
            val relinkFile = files.create("sd_relink.mp3", byteArrayOf(1, 2, 3, 4))
            RelinkMediaStoreProvider.entries = listOf(1001L to relinkFile.absolutePath)
            val controller =
                Robolectric
                    .buildContentProvider(RelinkMediaStoreProvider::class.java)
                    .create(MediaStore.AUTHORITY)
            try {
                val repository =
                    MusicRepository(
                        context = app,
                        database = database.database,
                        audioStore = TemporaryRepositoryFileStore(files.root),
                        metadataSource = NoNetworkRepositoryMetadata,
                        downloadRetryDelay = {},
                    )
                val staleSongId =
                    database.musicDao.insertSong(
                        Song(
                            title = "Relinked Track",
                            artist = "Artist",
                            album = "Album",
                            genre = "Rock",
                            durationMs = 180_000L,
                            uriString = "content://media/external/audio/media/999",
                            folderPath = relinkFile.absolutePath,
                            dateAdded = 1000L,
                        ),
                    )
                val playlistId =
                    database.musicDao.insertPlaylist(
                        PlaylistEntity(name = "SD Playlist", createdAt = 1000L),
                    )
                database.musicDao.addSongsToPlaylist(
                    listOf(
                        PlaylistSongCrossRef(playlistId = playlistId, songId = staleSongId, position = 0),
                    ),
                )

                repository.migrateStorageAndSdUris()

                val expectedUri =
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                        .buildUpon()
                        .appendPath("1001")
                        .build()
                        .toString()
                val migrated = database.musicDao.getSongById(staleSongId)!!
                assertEquals(expectedUri, migrated.uriString)
                assertEquals(relinkFile.absolutePath, migrated.folderPath)
                val playlistSongs = database.musicDao.getPlaylistSongsOrdered(playlistId)
                assertEquals(listOf(staleSongId), playlistSongs.map { it.id })
            } finally {
                RelinkMediaStoreProvider.entries = emptyList()
                controller.shutdown()
            }
        }

    @Test
    fun pruneUnplayableCorruptSongs_preservesUnmountedZeroDurationPlaceholderSong() =
        runTest {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)
            val unmountedStore =
                AndroidRepositoryFileStore(
                    MusicFileStore(
                        context = app,
                        pathVolumeMounted = { false },
                        safVolumeMounted = { _, _ -> false },
                    ),
                )
            val repository =
                MusicRepository(
                    context = app,
                    database = database.database,
                    audioStore = unmountedStore,
                    metadataSource = NoNetworkRepositoryMetadata,
                    downloadRetryDelay = {},
                )
            database.musicDao.insertSong(
                Song(
                    title = "01",
                    artist = "Unknown Artist",
                    album = "Album",
                    genre = "Music",
                    durationMs = 0L,
                    uriString = "/storage/ABCD-1234/Music/01.mp3",
                    folderPath = "/storage/ABCD-1234/Music",
                    dateAdded = 1000L,
                ),
            )

            val pruned = repository.pruneUnplayableCorruptSongs(throttleDelayMs = 0L)

            assertTrue(pruned.isEmpty())
            assertEquals(1, database.musicDao.getAllSongs().size)
        }

    @Test
    fun migrateStorageAndSdUris_mergesTargetUriCollisionsAndRequiresPermissionForMediaStore() =
        runTest {
            val app = ApplicationProvider.getApplicationContext<Application>()
            Shadows.shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_AUDIO)
            val relinkFile = files.create("sd_collide.mp3", byteArrayOf(1, 2, 3, 4))
            val expectedUri =
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    .buildUpon()
                    .appendPath("1002")
                    .build()
                    .toString()
            RelinkMediaStoreProvider.entries = listOf(1002L to relinkFile.absolutePath)
            val controller =
                Robolectric
                    .buildContentProvider(RelinkMediaStoreProvider::class.java)
                    .create(MediaStore.AUTHORITY)
            try {
                val repository =
                    MusicRepository(
                        context = app,
                        database = database.database,
                        audioStore = TemporaryRepositoryFileStore(files.root),
                        metadataSource = NoNetworkRepositoryMetadata,
                        downloadRetryDelay = {},
                    )
                val staleId =
                    database.musicDao.insertSong(
                        Song(
                            title = "Relinked Track",
                            artist = "Artist",
                            album = "Album",
                            genre = "Rock",
                            durationMs = 0L,
                            uriString = "content://media/external/audio/media/888",
                            folderPath = relinkFile.absolutePath,
                            dateAdded = 1000L,
                        ),
                    )
                database.musicDao.insertSong(
                    Song(
                        title = "Relinked Track",
                        artist = "Artist",
                        album = "Album",
                        genre = "Rock",
                        durationMs = 180_000L,
                        uriString = expectedUri,
                        folderPath = "",
                        dateAdded = 1000L,
                    ),
                )
                val playlistId =
                    database.musicDao.insertPlaylist(
                        PlaylistEntity(name = "Collision Playlist", createdAt = 1000L),
                    )
                database.musicDao.addSongsToPlaylist(
                    listOf(PlaylistSongCrossRef(playlistId = playlistId, songId = staleId, position = 0)),
                )

                assertFalse(repository.migrateStorageAndSdUris())

                Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)
                assertTrue(repository.migrateStorageAndSdUris())

                val allSongs = database.musicDao.getAllSongs()
                assertEquals(1, allSongs.size)
                assertEquals(expectedUri, allSongs.single().uriString)
                assertEquals(180_000L, allSongs.single().durationMs)
                assertEquals(listOf(allSongs.single().id), database.musicDao.getPlaylistSongsOrdered(playlistId).map { it.id })
            } finally {
                RelinkMediaStoreProvider.entries = emptyList()
                controller.shutdown()
            }
        }
}

private class RelinkMediaStoreProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val cols = projection ?: arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATA)
        return MatrixCursor(cols).apply {
            entries.forEach { (id, path) ->
                addRow(
                    cols.map { col ->
                        when (col) {
                            MediaStore.Audio.Media._ID -> id
                            MediaStore.Audio.Media.DATA -> path
                            else -> null
                        }
                    },
                )
            }
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/audio"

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

    companion object {
        var entries: List<Pair<Long, String>> = emptyList()
    }
}
