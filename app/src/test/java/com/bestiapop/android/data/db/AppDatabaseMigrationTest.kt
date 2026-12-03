package com.bestiapop.android.data.db

import android.app.Application
import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.model.AlbumOverride
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.testutil.MediumTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@Category(MediumTest::class)
class AppDatabaseMigrationTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        resetAppDatabaseSingleton()
        context.deleteDatabase(DATABASE_NAME)
    }

    @After
    fun tearDown() {
        resetAppDatabaseSingleton()
        context.deleteDatabase(DATABASE_NAME)
    }

    @Test
    fun migration8To10_preservesStateAndMovesLastPlayedToPlayStats() =
        runTest {
            createLegacyDatabase(version = 8, schema = ::createVersion8Schema) { db ->
                db.execSQL(
                    """
                    INSERT INTO songs (
                        id, uriString, title, artist, album, genre, durationMs, year, trackNumber,
                        artworkUri, lyrics, folderPath, dateAdded
                    ) VALUES (
                        7, '/music/before.mp3', 'Before migration', 'Artist', 'Album', 'Rock',
                        123000, 2020, 4, 'file:///cover.jpg', 'lyrics', '/music', 111
                    )
                    """.trimIndent(),
                )
                db.execSQL("UPDATE songs SET lastPlayedAt = 555 WHERE id = 7")
                db.execSQL(
                    "INSERT INTO playlists (playlistId, name, description, coverUri, createdAt) " +
                        "VALUES (3, 'Kept playlist', 'Description', 'file:///playlist.jpg', 222)",
                )
                db.execSQL(
                    "INSERT INTO playlist_song_cross_ref (playlistId, songId, position) VALUES (3, 7, 5)",
                )
                db.execSQL(
                    """
                    INSERT INTO pending_listens (
                        id, listenedAt, trackName, artistName, releaseName, durationMs,
                        createdAt, attempts, lastError
                    ) VALUES (9, 333, 'Pending', 'Artist', 'Album', 123000, 444, 2, 'offline')
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO playlist_pending_tracks (
                        id, playlistId, title, artist, releaseName, recordingMbid, position
                    ) VALUES (11, 3, 'Remote', 'Remote Artist', 'Remote Album', 'recording-id', 6)
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO album_overrides (
                        albumKey, displayName, artist, genre, year, artworkUri
                    ) VALUES ('Album', 'Display Album', 'Artist', 'Rock', 2020, 'file:///album.jpg')
                    """.trimIndent(),
                )
            }

            val database = AppDatabase.getDatabase(context)
            val musicDao = database.musicDao()
            val migratedSong = musicDao.getSongById(7L)

            assertEquals("Before migration", migratedSong?.title)
            assertEquals(555L, migratedSong?.lastPlayedAt)
            assertEquals(555L, musicDao.getPlayStat(7L))
            assertEquals(listOf(3L), musicDao.getPlaylistIdsForSong(7L))
            assertEquals("Description", musicDao.getPlaylistById(3L)?.description)
            val migratedPending = musicDao.getPlaylistPendingTracksFlow(3L).first().single()
            assertEquals("Remote Album", migratedPending.releaseName)
            assertEquals(0, migratedPending.trackNumber)
            assertNull(migratedPending.artworkUri)
            assertEquals("Display Album", musicDao.getAlbumOverride("Album")?.displayName)
            assertEquals(
                "offline",
                database
                    .pendingListenDao()
                    .getOldest(10)
                    .single()
                    .lastError,
            )

            musicDao.updateLastPlayedAt(7L, 9_999L)
            assertEquals(555L, musicDao.getSongById(7L)?.lastPlayedAt)
            assertEquals(9_999L, musicDao.getPlayStat(7L))
            assertEquals(
                0L,
                musicDao
                    .getAllSongsFlow()
                    .first()
                    .single { it.id == 7L }
                    .lastPlayedAt,
            )
        }

    @Test
    fun migration10To11_createsIndexesOnSongsTable() =
        runTest {
            createLegacyDatabase(version = 10, schema = ::createVersion10Schema) { db ->
                db.execSQL(
                    """
                    INSERT INTO songs (
                        id, uriString, title, artist, album, genre, durationMs, year, trackNumber,
                        artworkUri, lyrics, folderPath, dateAdded, lastPlayedAt
                    ) VALUES (
                        1, '/music/song1.mp3', 'Song 1', 'Artist A', 'Album X', 'Pop',
                        200000, 2022, 1, NULL, NULL, '/music', 123456, 0
                    )
                    """.trimIndent(),
                )
            }

            val database = AppDatabase.getDatabase(context)
            val musicDao = database.musicDao()
            val songs = musicDao.getAllSongs()
            assertEquals(1, songs.size)
            assertEquals("Song 1", songs[0].title)

            val helper =
                FrameworkSQLiteOpenHelperFactory().create(
                    SupportSQLiteOpenHelper.Configuration
                        .builder(context)
                        .name(DATABASE_NAME)
                        .callback(
                            object : SupportSQLiteOpenHelper.Callback(AppDatabase.VERSION) {
                                override fun onCreate(db: SupportSQLiteDatabase) {}

                                override fun onUpgrade(
                                    db: SupportSQLiteDatabase,
                                    oldVersion: Int,
                                    newVersion: Int,
                                ) {}
                            },
                        ).build(),
                )
            val db = helper.readableDatabase
            val cursor = db.query("PRAGMA index_list('songs')")
            val indexNames = mutableListOf<String>()
            while (cursor.moveToNext()) {
                indexNames.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
            cursor.close()
            helper.close()

            assertTrue(indexNames.contains("index_songs_album"))
            assertTrue(indexNames.contains("index_songs_dateAdded"))
            assertTrue(indexNames.contains("index_songs_artist_album"))
        }

    @Test
    fun migration11To12_createsTitleIndexOnSongsTable() =
        runTest {
            createLegacyDatabase(version = 11, schema = ::createVersion11Schema) { db ->
                db.execSQL(
                    """
                    INSERT INTO songs (
                        id, uriString, title, artist, album, genre, durationMs, year, trackNumber,
                        artworkUri, lyrics, folderPath, dateAdded, lastPlayedAt
                    ) VALUES (
                        1, '/music/song1.mp3', 'Song 1', 'Artist A', 'Album X', 'Pop',
                        200000, 2022, 1, NULL, NULL, '/music', 123456, 0
                    )
                    """.trimIndent(),
                )
            }

            val database = AppDatabase.getDatabase(context)
            val musicDao = database.musicDao()
            val songs = musicDao.getAllSongs()
            assertEquals(1, songs.size)
            assertEquals("Song 1", songs[0].title)

            val helper =
                FrameworkSQLiteOpenHelperFactory().create(
                    SupportSQLiteOpenHelper.Configuration
                        .builder(context)
                        .name(DATABASE_NAME)
                        .callback(
                            object : SupportSQLiteOpenHelper.Callback(AppDatabase.VERSION) {
                                override fun onCreate(db: SupportSQLiteDatabase) {}

                                override fun onUpgrade(
                                    db: SupportSQLiteDatabase,
                                    oldVersion: Int,
                                    newVersion: Int,
                                ) {}
                            },
                        ).build(),
                )
            val db = helper.readableDatabase
            val cursor = db.query("PRAGMA index_list('songs')")
            val indexNames = mutableListOf<String>()
            while (cursor.moveToNext()) {
                indexNames.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
            cursor.close()
            helper.close()

            assertTrue(indexNames.contains("index_songs_title"))
        }

    @Test
    fun migration12To13_createsArtistAlbumIndexOnSongsTable() =
        runTest {
            createLegacyDatabase(version = 12, schema = ::createVersion12Schema) { db ->
                db.execSQL(
                    """
                    INSERT INTO songs (
                        id, uriString, title, artist, album, genre, durationMs, year, trackNumber,
                        artworkUri, lyrics, folderPath, dateAdded, lastPlayedAt
                    ) VALUES (
                        1, '/music/song1.mp3', 'Song 1', 'Artist A', 'Album X', 'Pop',
                        200000, 2022, 1, NULL, NULL, '/music', 123456, 0
                    )
                    """.trimIndent(),
                )
            }

            val database = AppDatabase.getDatabase(context)
            val musicDao = database.musicDao()
            val songs = musicDao.getAllSongs()
            assertEquals(1, songs.size)
            assertEquals("Song 1", songs[0].title)

            val helper =
                FrameworkSQLiteOpenHelperFactory().create(
                    SupportSQLiteOpenHelper.Configuration
                        .builder(context)
                        .name(DATABASE_NAME)
                        .callback(
                            object : SupportSQLiteOpenHelper.Callback(AppDatabase.VERSION) {
                                override fun onCreate(db: SupportSQLiteDatabase) {}

                                override fun onUpgrade(
                                    db: SupportSQLiteDatabase,
                                    oldVersion: Int,
                                    newVersion: Int,
                                ) {}
                            },
                        ).build(),
                )
            val db = helper.readableDatabase
            val cursor = db.query("PRAGMA index_list('songs')")
            val indexNames = mutableListOf<String>()
            while (cursor.moveToNext()) {
                indexNames.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
            cursor.close()
            helper.close()

            assertTrue(indexNames.contains("index_songs_artist_album"))
            assertFalse(indexNames.contains("index_songs_artist"))
        }

    @Test
    fun migration16To17_addsPlayCountColumnToSongPlayStats() =
        runTest {
            createLegacyDatabase(version = 10, schema = ::createVersion10Schema) { db ->
                db.execSQL(
                    legacySongInsert(
                        id = 42,
                        uri = "/music/stat_test.mp3",
                        title = "Stat Song",
                    ),
                )
                db.execSQL(
                    "INSERT INTO song_play_stats (songId, lastPlayedAt) VALUES (42, 123456)",
                )
            }

            val database = AppDatabase.getDatabase(context)
            val musicDao = database.musicDao()

            val initialStat = musicDao.getSongPlayStat(42L)
            assertEquals(123456L, initialStat?.lastPlayedAt)
            assertEquals(0, initialStat?.playCount)

            musicDao.updateLastPlayedAt(42L, 999999L)
            val updatedStat = musicDao.getSongPlayStat(42L)
            assertEquals(999999L, updatedStat?.lastPlayedAt)
            assertEquals(1, updatedStat?.playCount)

            musicDao.updateLastPlayedAt(42L, 1000000L)
            val secondUpdate = musicDao.getSongPlayStat(42L)
            assertEquals(2, secondUpdate?.playCount)
        }

    @Test
    fun migration17To18_preservesSongsAndCrossReferences() =
        runTest {
            createLegacyDatabase(version = 17, schema = ::createVersion17Schema) { db ->
                db.execSQL(
                    """
                    INSERT INTO songs (
                        id, uriString, title, artist, album, genre, durationMs, year, trackNumber,
                        artworkUri, lyrics, folderPath, dateAdded, lastPlayedAt
                    ) VALUES (
                        101, '/music/yesterday.mp3', 'Yesterday', 'The Beatles', 'Help!', 'Rock',
                        125000, 1965, 1, 'file:///art.jpg', 'lyrics text', '/music', 1000, 5000
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "INSERT INTO artists (id, name, normalizedName) VALUES (1, 'The Beatles', 'the beatles')",
                )
                db.execSQL(
                    "INSERT INTO song_artist_cross_ref (songId, artistId, isPrimary, position) VALUES (101, 1, 1, 0)",
                )
                db.execSQL(
                    "INSERT INTO genres (id, name, normalizedName) VALUES (1, 'Rock', 'rock')",
                )
                db.execSQL(
                    "INSERT INTO song_genre_cross_ref (songId, genreId) VALUES (101, 1)",
                )
            }

            val database = AppDatabase.getDatabase(context)
            val musicDao = database.musicDao()

            val songs = musicDao.getAllSongs()
            assertEquals(1, songs.size)
            assertEquals("Yesterday", songs[0].title)
            assertEquals("The Beatles", songs[0].artist)
            assertEquals("Help!", songs[0].album)

            val artistSongs = musicDao.getSongsForArtistNormalized("the beatles")
            assertEquals(1, artistSongs.size)
            assertEquals(101L, artistSongs[0].id)

            val genreSongs = musicDao.getSongsForGenreNormalized("rock")
            assertEquals(1, genreSongs.size)
            assertEquals(101L, genreSongs[0].id)

            val albumSongs = musicDao.getSongsForAlbum("help!")
            assertEquals(1, albumSongs.size)
            assertEquals("Yesterday", albumSongs[0].title)
        }

    @Test
    fun migration18To19_createsIdentifyReviewTables() =
        runTest {
            createLegacyDatabase(version = 18, schema = ::createVersion18Schema) { _ -> }

            val database = AppDatabase.getDatabase(context)
            val reviewDao = database.identifyReviewDao()

            assertEquals(emptyList<IdentifyReviewItemEntity>(), reviewDao.getItems())
            assertEquals(null, reviewDao.getMeta())

            reviewDao.upsertItems(
                listOf(
                    IdentifyReviewItemEntity(
                        songId = 7L,
                        position = 0,
                        queryArtist = "Muse",
                        queryTitle = "Hysteria",
                        sourceHints = null,
                        confidence = "MEDIUM",
                        usedListenBrainz = false,
                        fillGapsOnly = false,
                        candidatesJson = "[]",
                    ),
                ),
            )
            reviewDao.upsertMeta(IdentifyReviewMetaEntity(id = 0, phase = "Overview"))

            assertEquals(listOf(7L), reviewDao.getPendingSongIds())
            assertEquals("Overview", reviewDao.getMeta()?.phase)
        }

    @Test
    fun migration1To13_runsWholeChainAndKeepsLegacyLibraryDataUsable() =
        runTest {
            createLegacyDatabase(version = 1, schema = ::createVersion1Schema) { db ->
                db.execSQL(
                    legacySongInsert(
                        id = 1,
                        uri = "/music/duplicate.mp3",
                        title = "Duplicate kept",
                    ),
                )
                db.execSQL(
                    legacySongInsert(
                        id = 2,
                        uri = "/music/duplicate.mp3",
                        title = "Duplicate removed",
                    ),
                )
                db.execSQL(
                    legacySongInsert(
                        id = 3,
                        uri = "/music/playlist.mp3",
                        title = "Playlist song",
                    ),
                )
                db.execSQL(
                    "INSERT INTO playlists (playlistId, name, createdAt) VALUES (5, 'Legacy playlist', 555)",
                )
                db.execSQL(
                    "INSERT INTO playlist_song_cross_ref (playlistId, songId, position) VALUES (5, 3, 2)",
                )
            }

            val database = AppDatabase.getDatabase(context)
            val musicDao = database.musicDao()
            val songs = musicDao.getAllSongs()

            assertEquals(2, songs.size)
            assertEquals(1, songs.count { it.uriString == "/music/duplicate.mp3" })
            assertEquals(
                "Duplicate kept",
                songs.single { it.uriString == "/music/duplicate.mp3" }.title,
            )
            assertEquals(0L, songs.single { it.id == 3L }.lastPlayedAt)
            assertEquals(listOf(5L), musicDao.getPlaylistIdsForSong(3L))
            assertEquals("Legacy playlist", musicDao.getPlaylistById(5L)?.name)
            assertNull(musicDao.getPlaylistById(5L)?.description)
            assertEquals(
                -1L,
                musicDao.insertSong(
                    Song(
                        uriString = "/music/playlist.mp3",
                        title = "Must not replace",
                        artist = "Other",
                    ),
                ),
            )

            musicDao.upsertAlbumOverride(
                AlbumOverride(albumKey = "Legacy Album", displayName = "Restored Album"),
            )
            musicDao.insertPlaylistPendingTracks(
                listOf(
                    PlaylistPendingTrackEntity(
                        playlistId = 5L,
                        title = "Pending remote",
                        artist = "Remote Artist",
                        releaseName = "Remote Album",
                        trackNumber = 5,
                    ),
                ),
            )
            database.pendingListenDao().insert(
                PendingListenEntity(
                    listenedAt = 777L,
                    trackName = "Queued listen",
                    artistName = "Artist",
                    createdAt = 888L,
                ),
            )

            assertEquals("Restored Album", musicDao.getAlbumOverride("Legacy Album")?.displayName)
            assertEquals(
                "Pending remote",
                musicDao
                    .getPlaylistPendingTracksFlow(5L)
                    .first()
                    .single()
                    .title,
            )
            assertEquals(
                5,
                musicDao
                    .getPlaylistPendingTracksFlow(5L)
                    .first()
                    .single()
                    .trackNumber,
            )
            assertEquals(1, database.pendingListenDao().count())
        }

    private fun createLegacyDatabase(
        version: Int,
        schema: (SupportSQLiteDatabase) -> Unit,
        seed: (SupportSQLiteDatabase) -> Unit,
    ) {
        val helper =
            FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration
                    .builder(context)
                    .name(DATABASE_NAME)
                    .callback(
                        object : SupportSQLiteOpenHelper.Callback(version) {
                            override fun onCreate(db: SupportSQLiteDatabase) {
                                schema(db)
                                seed(db)
                            }

                            override fun onUpgrade(
                                db: SupportSQLiteDatabase,
                                oldVersion: Int,
                                newVersion: Int,
                            ) {
                                error("Unexpected legacy helper upgrade $oldVersion->$newVersion")
                            }
                        },
                    ).build(),
            )
        try {
            helper.writableDatabase
        } finally {
            helper.close()
        }
    }

    private fun createVersion1Schema(db: SupportSQLiteDatabase) {
        createSongsTableWithoutLastPlayed(db)
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlists (
                playlistId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                name TEXT NOT NULL,
                createdAt INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        createPlaylistCrossRefTable(db)
    }

    private fun createVersion7Schema(db: SupportSQLiteDatabase) {
        createSongsTableWithoutLastPlayed(db)
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS index_songs_uriString ON songs (uriString)",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlists (
                playlistId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                name TEXT NOT NULL,
                description TEXT,
                coverUri TEXT,
                createdAt INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        createPlaylistCrossRefTable(db)
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_playlist_song_cross_ref_songId " +
                "ON playlist_song_cross_ref (songId)",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_listens (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                listenedAt INTEGER NOT NULL,
                trackName TEXT NOT NULL,
                artistName TEXT NOT NULL,
                releaseName TEXT,
                durationMs INTEGER,
                createdAt INTEGER NOT NULL,
                attempts INTEGER NOT NULL,
                lastError TEXT
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_pending_listens_listenedAt " +
                "ON pending_listens (listenedAt)",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlist_pending_tracks (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                playlistId INTEGER NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                releaseName TEXT,
                recordingMbid TEXT,
                position INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_playlist_pending_tracks_playlistId " +
                "ON playlist_pending_tracks (playlistId)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_playlist_pending_tracks_playlistId_artist_title " +
                "ON playlist_pending_tracks (playlistId, artist, title)",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS album_overrides (
                albumKey TEXT NOT NULL PRIMARY KEY,
                displayName TEXT NOT NULL,
                artist TEXT,
                genre TEXT,
                year INTEGER NOT NULL,
                artworkUri TEXT
            )
            """.trimIndent(),
        )
    }

    private fun createVersion8Schema(db: SupportSQLiteDatabase) {
        createVersion7Schema(db)
        db.execSQL(
            "ALTER TABLE songs ADD COLUMN lastPlayedAt INTEGER NOT NULL DEFAULT 0",
        )
    }

    private fun createVersion10Schema(db: SupportSQLiteDatabase) {
        createVersion8Schema(db)
        db.execSQL(
            "ALTER TABLE playlist_pending_tracks ADD COLUMN trackNumber INTEGER NOT NULL DEFAULT 0",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS song_play_stats (
                songId INTEGER NOT NULL,
                lastPlayedAt INTEGER NOT NULL,
                PRIMARY KEY(songId)
            )
            """.trimIndent(),
        )
    }

    private fun createVersion11Schema(db: SupportSQLiteDatabase) {
        createVersion10Schema(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_album` ON `songs` (`album`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_artist` ON `songs` (`artist`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_dateAdded` ON `songs` (`dateAdded`)")
    }

    private fun createVersion12Schema(db: SupportSQLiteDatabase) {
        createVersion11Schema(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_title` ON `songs` (`title`)")
    }

    private fun createVersion17Schema(db: SupportSQLiteDatabase) {
        createVersion12Schema(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_artist_album` ON `songs` (`artist`, `album`)")
        db.execSQL("DROP INDEX IF EXISTS `index_songs_artist`")
        db.execSQL("DROP TABLE IF EXISTS `playlist_song_cross_ref`")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `playlist_song_cross_ref` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `playlistId` INTEGER NOT NULL,
                `songId` INTEGER NOT NULL,
                `position` INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_song_cross_ref_playlistId` ON `playlist_song_cross_ref` (`playlistId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_song_cross_ref_songId` ON `playlist_song_cross_ref` (`songId`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `artists` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `name` TEXT NOT NULL,
                `normalizedName` TEXT NOT NULL,
                `photoUri` TEXT
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_artists_normalizedName` ON `artists` (`normalizedName`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_artists_name` ON `artists` (`name`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `genres` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `name` TEXT NOT NULL,
                `normalizedName` TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_genres_normalizedName` ON `genres` (`normalizedName`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_genres_name` ON `genres` (`name`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `song_artist_cross_ref` (
                `songId` INTEGER NOT NULL,
                `artistId` INTEGER NOT NULL,
                `isPrimary` INTEGER NOT NULL DEFAULT 1,
                `position` INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(`songId`, `artistId`),
                FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON DELETE CASCADE,
                FOREIGN KEY(`artistId`) REFERENCES `artists`(`id`) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_artist_cross_ref_songId` ON `song_artist_cross_ref` (`songId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_artist_cross_ref_artistId` ON `song_artist_cross_ref` (`artistId`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `song_genre_cross_ref` (
                `songId` INTEGER NOT NULL,
                `genreId` INTEGER NOT NULL,
                PRIMARY KEY(`songId`, `genreId`),
                FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) ON DELETE CASCADE,
                FOREIGN KEY(`genreId`) REFERENCES `genres`(`id`) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_genre_cross_ref_songId` ON `song_genre_cross_ref` (`songId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_song_genre_cross_ref_genreId` ON `song_genre_cross_ref` (`genreId`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `album_artist_cross_ref` (
                `albumKey` TEXT NOT NULL,
                `artistId` INTEGER NOT NULL,
                PRIMARY KEY(`albumKey`, `artistId`),
                FOREIGN KEY(`artistId`) REFERENCES `artists`(`id`) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_album_artist_cross_ref_albumKey` ON `album_artist_cross_ref` (`albumKey`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_album_artist_cross_ref_artistId` ON `album_artist_cross_ref` (`artistId`)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `album_genre_cross_ref` (
                `albumKey` TEXT NOT NULL,
                `genreId` INTEGER NOT NULL,
                PRIMARY KEY(`albumKey`, `genreId`),
                FOREIGN KEY(`genreId`) REFERENCES `genres`(`id`) ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_album_genre_cross_ref_albumKey` ON `album_genre_cross_ref` (`albumKey`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_album_genre_cross_ref_genreId` ON `album_genre_cross_ref` (`genreId`)")

        db.execSQL("ALTER TABLE `playlist_pending_tracks` ADD COLUMN `artworkUri` TEXT DEFAULT NULL")
        db.execSQL("ALTER TABLE `song_play_stats` ADD COLUMN `playCount` INTEGER NOT NULL DEFAULT 0")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `favorites` (
                `songId` INTEGER NOT NULL,
                `addedAt` INTEGER NOT NULL,
                PRIMARY KEY(`songId`)
            )
            """.trimIndent(),
        )
    }

    private fun createVersion18Schema(db: SupportSQLiteDatabase) {
        createVersion17Schema(db)
        db.execSQL("DROP TABLE IF EXISTS `songs`")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `songs` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `uriString` TEXT NOT NULL,
                `title` TEXT NOT NULL COLLATE NOCASE,
                `artist` TEXT NOT NULL COLLATE NOCASE,
                `album` TEXT NOT NULL COLLATE NOCASE,
                `genre` TEXT NOT NULL,
                `durationMs` INTEGER NOT NULL,
                `year` INTEGER NOT NULL,
                `trackNumber` INTEGER NOT NULL,
                `artworkUri` TEXT,
                `lyrics` TEXT,
                `folderPath` TEXT NOT NULL,
                `dateAdded` INTEGER NOT NULL,
                `lastPlayedAt` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_songs_uriString` ON `songs` (`uriString`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_title` ON `songs` (`title`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_album` ON `songs` (`album`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_artist_album` ON `songs` (`artist`, `album`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_dateAdded` ON `songs` (`dateAdded`)")
    }

    private fun createSongsTableWithoutLastPlayed(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS songs (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                uriString TEXT NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                album TEXT NOT NULL,
                genre TEXT NOT NULL,
                durationMs INTEGER NOT NULL,
                year INTEGER NOT NULL,
                trackNumber INTEGER NOT NULL,
                artworkUri TEXT,
                lyrics TEXT,
                folderPath TEXT NOT NULL,
                dateAdded INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createPlaylistCrossRefTable(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlist_song_cross_ref (
                playlistId INTEGER NOT NULL,
                songId INTEGER NOT NULL,
                position INTEGER NOT NULL,
                PRIMARY KEY (playlistId, songId)
            )
            """.trimIndent(),
        )
    }

    private fun legacySongInsert(
        id: Long,
        uri: String,
        title: String,
    ): String =
        """
        INSERT INTO songs (
            id, uriString, title, artist, album, genre, durationMs, year, trackNumber,
            artworkUri, lyrics, folderPath, dateAdded
        ) VALUES (
            $id, '$uri', '$title', 'Legacy Artist', 'Legacy Album', 'Rock',
            180000, 2010, 1, NULL, NULL, '/music', 123
        )
        """.trimIndent()

    private fun resetAppDatabaseSingleton() {
        val instanceField = AppDatabase::class.java.getDeclaredField("instance")
        instanceField.isAccessible = true
        (instanceField.get(null) as? AppDatabase)?.close()
        instanceField.set(null, null)
    }

    private companion object {
        const val DATABASE_NAME = "bestiapop_music_db"
    }
}
