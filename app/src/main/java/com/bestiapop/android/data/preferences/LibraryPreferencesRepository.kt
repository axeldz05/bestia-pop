package com.bestiapop.android.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.libraryDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "library_settings",
)

/**
 * Library disk-import flags plus persisted display + UI navigation snapshot.
 * Survives app updates; cleared on uninstall / clear data.
 */
class LibraryPreferencesRepository(
    private val context: Context,
) {
    val displaySettingsFlow: Flow<LibraryDisplaySettings> =
        context.libraryDataStore.data.map { prefs ->
            val sortOptionName =
                LibraryUiPreferencesCodec.sanitizeSortOptionName(
                    prefs[Keys.SORT_OPTION],
                )
            LibraryDisplaySettings(
                sortOptionName = sortOptionName,
                sortDirectionName =
                    LibraryUiPreferencesCodec.sanitizeSortDirectionName(
                        prefs[Keys.SORT_DIRECTION],
                        sortOptionName,
                    ),
                viewModeName =
                    LibraryUiPreferencesCodec.sanitizeViewModeName(
                        prefs[Keys.VIEW_MODE],
                    ),
            )
        }

    val navSnapshotFlow: Flow<UiNavSnapshot> =
        context.libraryDataStore.data.map { prefs ->
            LibraryUiPreferencesCodec.sanitizeNavSnapshot(
                navIndex = prefs[Keys.NAV_INDEX],
                browseFilterName = prefs[Keys.LIBRARY_BROWSE_FILTER],
                libraryTab = prefs[Keys.LIBRARY_TAB],
                libraryArtistName = prefs[Keys.LIBRARY_ARTIST],
                libraryAlbumName = prefs[Keys.LIBRARY_ALBUM],
                libraryGenreName = prefs[Keys.LIBRARY_GENRE],
                playlistDetailKind = prefs[Keys.PLAYLIST_DETAIL_KIND],
                playlistLocalId = prefs[Keys.PLAYLIST_LOCAL_ID],
                playlistLbMbid = prefs[Keys.PLAYLIST_LB_MBID],
            )
        }

    val initialScanCompletedFlow: Flow<Boolean> =
        context.libraryDataStore.data.map { prefs ->
            prefs[Keys.INITIAL_SCAN_COMPLETED] ?: false
        }

    suspend fun isInitialScanCompleted(): Boolean = initialScanCompletedFlow.first()

    suspend fun setInitialScanCompleted(completed: Boolean = true) {
        context.libraryDataStore.put(Keys.INITIAL_SCAN_COMPLETED, completed)
    }

    /**
     * Highest Room schema version this install has ever opened. Lives outside the database on purpose:
     * a destructive downgrade wipes Room, so the only way to tell the user why their playlists are
     * gone is a marker that survives it.
     */
    suspend fun highestDbVersionSeen(): Int =
        context.libraryDataStore.data
            .map { prefs ->
                prefs[Keys.HIGHEST_DB_VERSION] ?: 0
            }.first()

    suspend fun setHighestDbVersionSeen(version: Int) {
        context.libraryDataStore.put(Keys.HIGHEST_DB_VERSION, version)
    }

    suspend fun isLegacyYouTubeMusicMigrated(): Boolean =
        context.libraryDataStore.data
            .map { prefs ->
                prefs[Keys.LEGACY_YTM_MIGRATED] ?: false
            }.first()

    suspend fun setLegacyYouTubeMusicMigrated() {
        context.libraryDataStore.put(Keys.LEGACY_YTM_MIGRATED, true)
    }

    suspend fun isDeviceDateAddedMigrated(): Boolean =
        context.libraryDataStore.data
            .map { prefs ->
                prefs[Keys.DEVICE_DATE_ADDED_MIGRATED] ?: false
            }.first()

    suspend fun setDeviceDateAddedMigrated() {
        context.libraryDataStore.put(Keys.DEVICE_DATE_ADDED_MIGRATED, true)
    }

    suspend fun isCanonicalAudioUrisMigrated(): Boolean =
        context.libraryDataStore.data
            .map { prefs ->
                prefs[Keys.CANONICAL_AUDIO_URIS_MIGRATED] ?: false
            }.first()

    suspend fun setCanonicalAudioUrisMigrated() {
        context.libraryDataStore.put(Keys.CANONICAL_AUDIO_URIS_MIGRATED, true)
    }

    suspend fun isSdStorageUrisMigrated(): Boolean =
        context.libraryDataStore.data
            .map { prefs ->
                prefs[Keys.SD_STORAGE_URIS_MIGRATED] ?: false
            }.first()

    suspend fun setSdStorageUrisMigrated() {
        context.libraryDataStore.put(Keys.SD_STORAGE_URIS_MIGRATED, true)
    }

    suspend fun isDuplicateRemoteSongsReconciled(): Boolean =
        context.libraryDataStore.data
            .map { prefs ->
                prefs[Keys.DUPLICATE_REMOTE_SONGS_RECONCILED] ?: false
            }.first()

    suspend fun setDuplicateRemoteSongsReconciled() {
        context.libraryDataStore.put(Keys.DUPLICATE_REMOTE_SONGS_RECONCILED, true)
    }

    suspend fun isEmbeddedFileTagsMigrated(): Boolean =
        context.libraryDataStore.data
            .map { prefs ->
                prefs[Keys.EMBEDDED_FILE_TAGS_MIGRATED] ?: false
            }.first()

    suspend fun setEmbeddedFileTagsMigrated() {
        context.libraryDataStore.put(Keys.EMBEDDED_FILE_TAGS_MIGRATED, true)
    }

    suspend fun setSortOptionName(name: String) {
        val clean = LibraryUiPreferencesCodec.sanitizeSortOptionName(name)
        context.libraryDataStore.edit { prefs ->
            prefs[Keys.SORT_OPTION] = clean
            prefs[Keys.SORT_DIRECTION] =
                LibraryUiPreferencesCodec.defaultSortDirectionName(clean)
        }
    }

    suspend fun setSortDirectionName(
        name: String,
        sortOptionName: String,
    ) {
        context.libraryDataStore.put(
            Keys.SORT_DIRECTION,
            LibraryUiPreferencesCodec.sanitizeSortDirectionName(name, sortOptionName),
        )
    }

    suspend fun setViewModeName(name: String) {
        context.libraryDataStore.put(
            Keys.VIEW_MODE,
            LibraryUiPreferencesCodec.sanitizeViewModeName(name),
        )
    }

    val discoverSourceFlow: Flow<DiscoverSourcePreference> =
        context.libraryDataStore.data.map { prefs ->
            parseDiscoverSourcePreference(prefs[Keys.DISCOVER_SOURCE])
        }

    suspend fun setDiscoverSourcePreference(preference: DiscoverSourcePreference) {
        context.libraryDataStore.put(Keys.DISCOVER_SOURCE, preference.name)
    }

    suspend fun setNavSnapshot(snapshot: UiNavSnapshot) {
        val clean =
            LibraryUiPreferencesCodec.sanitizeNavSnapshot(
                navIndex = snapshot.navIndex,
                browseFilterName = snapshot.browseFilterName,
                libraryArtistName = snapshot.libraryArtistName,
                libraryAlbumName = snapshot.libraryAlbumName,
                libraryGenreName = snapshot.libraryGenreName,
                playlistDetailKind = snapshot.playlistDetailKind,
                playlistLocalId = snapshot.playlistLocalId,
                playlistLbMbid = snapshot.playlistLbMbid,
            )
        context.libraryDataStore.edit { prefs ->
            prefs[Keys.NAV_INDEX] = clean.navIndex
            prefs[Keys.LIBRARY_BROWSE_FILTER] = clean.browseFilterName
            // Keep legacy int in sync so older builds / mid-upgrade reads stay coherent.
            prefs[Keys.LIBRARY_TAB] =
                LibraryUiPreferencesCodec.browseFilterNameToLegacyTab(clean.browseFilterName)
            prefs[Keys.LIBRARY_ARTIST] = clean.libraryArtistName.orEmpty()
            prefs[Keys.LIBRARY_ALBUM] = clean.libraryAlbumName.orEmpty()
            prefs[Keys.LIBRARY_GENRE] = clean.libraryGenreName.orEmpty()
            prefs[Keys.PLAYLIST_DETAIL_KIND] = clean.playlistDetailKind
            val localId = clean.playlistLocalId
            if (localId != null) {
                prefs[Keys.PLAYLIST_LOCAL_ID] = localId
            } else {
                prefs.remove(Keys.PLAYLIST_LOCAL_ID)
            }
            prefs[Keys.PLAYLIST_LB_MBID] = clean.playlistLbMbid.orEmpty()
        }
    }

    val libraryBlobsSettingsFlow: Flow<LibraryBlobsSettings> =
        context.libraryDataStore.data.map { prefs ->
            LibraryUiPreferencesCodec.decodeBlobsSettings(prefs[Keys.LIBRARY_BLOBS_SETTINGS])
        }

    suspend fun setLibraryBlobsSettings(settings: LibraryBlobsSettings) {
        context.libraryDataStore.put(
            Keys.LIBRARY_BLOBS_SETTINGS,
            LibraryUiPreferencesCodec.encodeBlobsSettings(settings),
        )
    }

    val fastScrollSettingsFlow: Flow<FastScrollSettings> =
        context.libraryDataStore.data.map { prefs ->
            val enabled = prefs[Keys.FAST_SCROLL_ENABLED] ?: true
            val side =
                when (prefs[Keys.FAST_SCROLL_SIDE]?.uppercase()) {
                    "LEFT" -> FastScrollSide.LEFT
                    else -> FastScrollSide.RIGHT
                }
            FastScrollSettings(enabled = enabled, side = side)
        }

    suspend fun setFastScrollEnabled(enabled: Boolean) {
        context.libraryDataStore.put(Keys.FAST_SCROLL_ENABLED, enabled)
    }

    suspend fun setFastScrollSide(side: FastScrollSide) {
        context.libraryDataStore.put(Keys.FAST_SCROLL_SIDE, side.name)
    }

    val submenuGestureSettingsFlow: Flow<SubmenuGestureSettings> =
        context.libraryDataStore.data.map { prefs ->
            val swipeBackEnabled = prefs[Keys.SUBMENU_SWIPE_BACK_ENABLED] ?: true
            val actionName = prefs[Keys.SUBMENU_SWIPE_LEFT_ACTION]
            val action =
                SubmenuSwipeAction.entries.find { it.name.equals(actionName, ignoreCase = true) }
                    ?: SubmenuSwipeAction.ENQUEUE_ALL
            SubmenuGestureSettings(swipeBackEnabled = swipeBackEnabled, swipeLeftAction = action)
        }

    suspend fun setSubmenuSwipeBackEnabled(enabled: Boolean) {
        context.libraryDataStore.put(Keys.SUBMENU_SWIPE_BACK_ENABLED, enabled)
    }

    suspend fun setSubmenuSwipeLeftAction(action: SubmenuSwipeAction) {
        context.libraryDataStore.put(Keys.SUBMENU_SWIPE_LEFT_ACTION, action.name)
    }

    val enqueueLibraryOnSearchFlow: Flow<Boolean> =
        context.libraryDataStore.data.map { prefs ->
            prefs[Keys.ENQUEUE_LIBRARY_ON_SEARCH] ?: true
        }

    suspend fun setEnqueueLibraryOnSearch(enabled: Boolean) {
        context.libraryDataStore.put(Keys.ENQUEUE_LIBRARY_ON_SEARCH, enabled)
    }

    private object Keys {
        val INITIAL_SCAN_COMPLETED = booleanPreferencesKey("initial_library_scan_completed")
        val LEGACY_YTM_MIGRATED = booleanPreferencesKey("legacy_ytm_album_migrated")
        val DEVICE_DATE_ADDED_MIGRATED = booleanPreferencesKey("device_date_added_migrated")
        val CANONICAL_AUDIO_URIS_MIGRATED = booleanPreferencesKey("canonical_audio_uris_migrated")
        val SD_STORAGE_URIS_MIGRATED = booleanPreferencesKey("sd_storage_uris_migrated_v1")
        val DUPLICATE_REMOTE_SONGS_RECONCILED = booleanPreferencesKey("duplicate_remote_songs_reconciled")
        val EMBEDDED_FILE_TAGS_MIGRATED = booleanPreferencesKey("embedded_file_tags_migrated_v4")
        val HIGHEST_DB_VERSION = intPreferencesKey("highest_db_version_seen")
        val SORT_OPTION = stringPreferencesKey("library_sort_option")
        val SORT_DIRECTION = stringPreferencesKey("library_sort_direction")
        val VIEW_MODE = stringPreferencesKey("library_view_mode")
        val NAV_INDEX = intPreferencesKey("ui_nav_index")
        val LIBRARY_TAB = intPreferencesKey("library_tab")
        val LIBRARY_BROWSE_FILTER = stringPreferencesKey("library_browse_filter")
        val LIBRARY_ARTIST = stringPreferencesKey("library_artist_name")
        val LIBRARY_ALBUM = stringPreferencesKey("library_album_name")
        val LIBRARY_GENRE = stringPreferencesKey("library_genre_name")
        val PLAYLIST_DETAIL_KIND = stringPreferencesKey("playlist_detail_kind")
        val PLAYLIST_LOCAL_ID = longPreferencesKey("playlist_local_id")
        val PLAYLIST_LB_MBID = stringPreferencesKey("playlist_lb_mbid")
        val DISCOVER_SOURCE = stringPreferencesKey("discover_source_preference")
        val LIBRARY_BLOBS_SETTINGS = stringPreferencesKey("library_blobs_settings")
        val FAST_SCROLL_ENABLED = booleanPreferencesKey("fast_scroll_enabled")
        val FAST_SCROLL_SIDE = stringPreferencesKey("fast_scroll_side")
        val SUBMENU_SWIPE_BACK_ENABLED = booleanPreferencesKey("submenu_swipe_back_enabled")
        val SUBMENU_SWIPE_LEFT_ACTION = stringPreferencesKey("submenu_swipe_left_action")
        val ENQUEUE_LIBRARY_ON_SEARCH = booleanPreferencesKey("enqueue_library_on_search")
    }
}
