package com.bestiapop.android.data.model

enum class RepeatMode {
    OFF,
    ONE,
    ALL,
}

enum class LibraryJobKind {
    IMPORT,
    IDENTIFY,
    TAG_WRITE,
}

/** In-progress library job (folder import / disk resync / batch identify). */
data class LibraryJobProgress(
    val kind: LibraryJobKind,
    val done: Int,
    val total: Int,
    val label: String,
) {
    val fraction: Float
        get() = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f)
}

sealed class IdentifyResult {
    data class Updated(
        val songId: Long,
    ) : IdentifyResult()

    data object NoMatch : IdentifyResult()

    data object Skipped : IdentifyResult()
}

/** One song + candidate + field mask for a batch identity apply. */
data class IdentifyApplyRequest(
    val songId: Long,
    val candidate: IdentifyCandidate,
    val fields: IdentifyApplyFields = IdentifyApplyFields.ALL,
)

/** Ranked catalog hit for identify (top-N after multi-signal scoring). */
data class IdentifyCandidate(
    val track: OnlineCatalogTrack,
    val score: Float,
    val reasons: List<String> = emptyList(),
) : TrackMeta by track {
    val provider: String get() = track.provider
    val year: Int get() = track.year
}

enum class IdentifyConfidence {
    HIGH,
    MEDIUM,
    LOW,
    NONE,
    ;

    val label: String
        get() =
            when (this) {
                HIGH -> "Alta"
                MEDIUM -> "Posible"
                LOW -> "Baja"
                NONE -> "Sin match"
            }
}

/**
 * Field selection for what metadata to identify/apply from internet catalog hits.
 */
data class IdentifyApplyFields(
    val artwork: Boolean = true,
    val title: Boolean = true,
    val artist: Boolean = true,
    val album: Boolean = true,
    val year: Boolean = true,
    val trackNumber: Boolean = true,
) {
    val hasAny: Boolean get() = artwork || title || artist || album || year || trackNumber
    val isAll: Boolean get() = artwork && title && artist && album && year && trackNumber

    companion object {
        val ALL = IdentifyApplyFields()
        val NONE =
            IdentifyApplyFields(
                artwork = false,
                title = false,
                artist = false,
                album = false,
                year = false,
                trackNumber = false,
            )
    }
}

/** One toggleable identify-apply field; [label] is setup copy, [chipLabel] is review chrome. */
enum class IdentifyApplyField(
    val label: String,
    val chipLabel: String,
) {
    ARTWORK("Portada", "Portada"),
    TITLE("Título / Nombre", "Título"),
    ARTIST("Artista", "Artista"),
    ALBUM("Álbum", "Álbum"),
    YEAR("Año", "Año"),
    TRACK_NUMBER("Número de pista", "Pista"),
}

fun IdentifyApplyFields.isEnabled(field: IdentifyApplyField): Boolean =
    when (field) {
        IdentifyApplyField.ARTWORK -> artwork
        IdentifyApplyField.TITLE -> title
        IdentifyApplyField.ARTIST -> artist
        IdentifyApplyField.ALBUM -> album
        IdentifyApplyField.YEAR -> year
        IdentifyApplyField.TRACK_NUMBER -> trackNumber
    }

fun IdentifyApplyFields.withField(
    field: IdentifyApplyField,
    enabled: Boolean,
): IdentifyApplyFields =
    when (field) {
        IdentifyApplyField.ARTWORK -> copy(artwork = enabled)
        IdentifyApplyField.TITLE -> copy(title = enabled)
        IdentifyApplyField.ARTIST -> copy(artist = enabled)
        IdentifyApplyField.ALBUM -> copy(album = enabled)
        IdentifyApplyField.YEAR -> copy(year = enabled)
        IdentifyApplyField.TRACK_NUMBER -> copy(trackNumber = enabled)
    }

/**
 * Optional refine fields for identify review search (alongside free-text query).
 * Blank / year≤0 = unset. Used for Deezer advanced query + ranking boosts.
 */
data class IdentifySearchFilters(
    val artist: String = "",
    val album: String = "",
    val year: Int = 0,
) {
    fun normalized(): IdentifySearchFilters =
        copy(
            artist = artist.trim(),
            album = album.trim(),
            year = year.coerceIn(0, 9999),
        )

    val hasAny: Boolean
        get() {
            val n = normalized()
            return n.artist.isNotEmpty() || n.album.isNotEmpty() || n.year > 0
        }
}

/**
 * Lookup result for one library song before apply / review.
 * [alreadyIdentified] = song did not need identify (artist+album usable).
 * [nextCatalogIndex] / [catalogMayHaveMore] support “mostrar más” pagination.
 */
data class IdentifyProposal(
    val songId: Long,
    val queryArtist: String,
    val queryTitle: String,
    val sourceHints: String? = null,
    val candidates: List<IdentifyCandidate> = emptyList(),
    val confidence: IdentifyConfidence = IdentifyConfidence.NONE,
    val suggested: IdentifyCandidate? = null,
    val alreadyIdentified: Boolean = false,
    /** True when ListenBrainz lookup ran and contributed a catalog track for this proposal. */
    val usedListenBrainz: Boolean = false,
    /** Deezer/iTunes `index` for the next catalog page (0 = first page). */
    val nextCatalogIndex: Int = 0,
    /** False when the last catalog page returned fewer than a full page. */
    val catalogMayHaveMore: Boolean = false,
    /** Import/WiFi: apply only missing/placeholder fields (do not overwrite real tags). */
    val fillGapsOnly: Boolean = false,
)

data class Album(
    /** Storage key matching [Song.album] for filtering/grouping. */
    val name: String,
    val artist: String,
    val songCount: Int,
    val artworkUri: String? = null,
    val genre: String? = null,
    val dateAdded: Long? = null,
    val year: Int = 0,
    /** UI label; may differ from [name] when an override renames without propagating to songs. */
    val displayName: String = name,
    /** Unique album-identity bucket; two albums can share [displayName] (e.g. session EPs). */
    val groupingKey: String = name,
)

enum class WifiTransferState {
    PENDING,
    UPLOADING,
    PROCESSING,
    DONE,
    ERROR,
}

/**
 * A file being received (or already received) via the WiFi sync web server.
 */
data class WifiTransferItem(
    val id: String,
    val fileName: String,
    val title: String,
    val artist: String,
    val state: WifiTransferState = WifiTransferState.PENDING,
    val progressPercent: Int = 0,
    val songId: Long? = null,
    val errorMessage: String? = null,
    val artworkUri: String? = null,
)

data class Artist(
    val name: String,
    val songCount: Int,
    val albumCount: Int,
    val photoUri: String? = null,
    val genre: String? = null,
    val dateAdded: Long? = null,
)

/** Aggregated library genre row for browse chips (not catalog [CatalogGenre]). */
data class GenreGroup(
    val name: String,
    val songCount: Int,
    val artworkUri: String? = null,
    val dateAdded: Long? = null,
)

data class Playlist(
    val id: Long = 0,
    val name: String,
    val description: String? = null,
    val coverUri: String? = null,
    val explicitCoverUri: String? = null,
    val songCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * Interleaves ordered local playlist entries with sparse [pending] entries positioned at their
 * respective [pendingPosition] slots without losing relative ordering.
 */
fun <L, P, R> interleaveOrderedPlaylistItems(
    locals: List<L>,
    pending: List<P>,
    pendingPosition: (P) -> Int,
    onPending: (position: Int, pending: P) -> R,
    onLocal: (position: Int, localIndex: Int, local: L) -> R,
): List<R> {
    if (pending.isEmpty()) {
        return locals.mapIndexed { idx, item -> onLocal(idx, idx, item) }
    }
    val pendingQueue = ArrayDeque(pending.sortedBy(pendingPosition))
    if (locals.isEmpty()) {
        return pendingQueue.map { item -> onPending(pendingPosition(item), item) }
    }
    val localQueue = ArrayDeque(locals.mapIndexed { idx, item -> idx to item })
    val result = ArrayList<R>(locals.size + pendingQueue.size)
    var pos = 0
    while (pendingQueue.isNotEmpty() || localQueue.isNotEmpty()) {
        val nextPending = pendingQueue.firstOrNull()
        if (nextPending != null && (localQueue.isEmpty() || pendingPosition(nextPending) <= pos)) {
            result.add(onPending(pos, pendingQueue.removeFirst()))
        } else if (localQueue.isNotEmpty()) {
            val (localIdx, item) = localQueue.removeFirst()
            result.add(onLocal(pos, localIdx, item))
        }
        pos++
    }
    return result
}

/** Metadata-only playlist member awaiting download (no audio file / no CDN URL). */
data class PlaylistPendingTrack(
    val identity: TrackIdentity,
    val id: Long = 0,
    val playlistId: Long,
    val recordingMbid: String? = null,
    val position: Int = 0,
) : TrackMeta by identity {
    fun toOnlineCatalogTrack(): OnlineCatalogTrack = identity.toListenBrainzCatalogTrack(recordingMbid)
}

data class ColorSchemeData(
    val primary: Long,
    val onPrimary: Long,
    val secondary: Long,
    val background: Long,
    val surface: Long,
    val surfaceVariant: Long,
    val accent: Long,
)

data class CustomTheme(
    val id: String,
    val name: String,
    val colors: ColorSchemeData,
    val isDark: Boolean = true,
)

data class OnlineCatalogTrack(
    val identity: TrackIdentity,
    val id: String,
    val audioUrl: String = "",
    val provider: String = "YouTube",
    val userAgent: String = DEFAULT_CATALOG_USER_AGENT,
    /** Catalog-only release year (Deezer/iTunes); not part of [TrackMeta] / Room identity. */
    val year: Int = 0,
) : TrackMeta by identity {
    companion object {
        /** L2: flat catalog construction (identity is Level 1). */
        operator fun invoke(
            id: String,
            title: String,
            artist: String,
            album: String = "",
            artworkUri: String? = null,
            durationMs: Long = 0L,
            audioUrl: String = "",
            provider: String = "YouTube",
            userAgent: String = DEFAULT_CATALOG_USER_AGENT,
            trackNumber: Int = 0,
            year: Int = 0,
        ): OnlineCatalogTrack =
            OnlineCatalogTrack(
                identity =
                    TrackIdentity(
                        title = title,
                        artist = artist,
                        album = album,
                        artworkUri = artworkUri,
                        durationMs = durationMs,
                        trackNumber = trackNumber,
                    ),
                id = id,
                audioUrl = audioUrl,
                provider = provider,
                userAgent = userAgent,
                year = year,
            )

        /** L2: minimal catalog track for direct link / URL downloads. */
        fun fromUrl(
            url: String,
            provider: String = "YouTube",
            title: String = "",
            artist: String = "",
        ): OnlineCatalogTrack =
            invoke(
                id = url,
                title = title,
                artist = artist,
                audioUrl = url,
                provider = provider,
            )
    }
}

fun catalogPreviewKeyFor(track: OnlineCatalogTrack): String =
    track.id.takeIf { it.isNotBlank() }
        ?: "${track.artist.trim().lowercase()}|${track.title.trim().lowercase()}"

enum class CatalogCategory {
    SONGS,
    ALBUMS,
    PLAYLISTS,
    GENRES,
    CHARTS,
}

/** Lightweight Deezer genre row for catalog browse (not a TrackIdentity). */
data class CatalogGenre(
    val id: Long,
    val name: String,
    val pictureUrl: String? = null,
)

data class CatalogAlbum(
    val id: String,
    val title: String,
    val artist: String,
    val coverUrl: String?,
    val trackCount: Int = 0,
    val releaseYear: String = "",
    val recordType: String = "",
)

data class CatalogPlaylist(
    val id: String,
    val title: String,
    val creator: String,
    val coverUrl: String?,
    val trackCount: Int = 0,
    val provider: String = "Deezer",
)

enum class CandidateDownloadState {
    IDLE,
    QUEUED,
    DOWNLOADING,
    SUCCESS,
    ERROR,
}

val CandidateDownloadState.isInFlight: Boolean
    get() =
        this == CandidateDownloadState.QUEUED ||
            this == CandidateDownloadState.DOWNLOADING

val CandidateDownloadState.isFailed: Boolean
    get() = this == CandidateDownloadState.ERROR

data class CatalogTrackCandidate(
    val identity: TrackIdentity,
    val candidates: List<OnlineCatalogTrack>,
    val currentCandidateIndex: Int = 0,
    val isSelected: Boolean = true,
) : TrackMeta by identity {
    val currentTrack: OnlineCatalogTrack?
        get() = candidates.getOrNull(currentCandidateIndex)

    val effectiveTrack: OnlineCatalogTrack
        get() = currentTrack ?: identity.toCatalogTrack(provider = "YouTube")
}

enum class ActiveDownloadSource {
    CATALOG,
    LINK,
    SAVE_WHILE_LISTENING,
    BATCH,
    LB_IMPORT,

    /** Manual download of a streamed Remote (Para Ti / Recomendados / Now Playing). */
    DISCOVER,
}

enum class DownloadLane {
    EXPLICIT,
    AUTOSAVE,
}

val ActiveDownloadSource.lane: DownloadLane
    get() =
        if (this == ActiveDownloadSource.SAVE_WHILE_LISTENING) {
            DownloadLane.AUTOSAVE
        } else {
            DownloadLane.EXPLICIT
        }

/** How to resolve a title+artist collision when downloading. */
sealed class DownloadConflictPolicy {
    data class Overwrite(
        val existingSongId: Long,
    ) : DownloadConflictPolicy()

    data class SaveAs(
        val newTitle: String,
    ) : DownloadConflictPolicy()
}

val DownloadConflictPolicy?.overwriteTargetSongIdOrNull: Long?
    get() = (this as? DownloadConflictPolicy.Overwrite)?.existingSongId

val DownloadConflictPolicy?.saveAsTitleOrNull: String?
    get() = (this as? DownloadConflictPolicy.SaveAs)?.newTitle

/** Thrown when a download would duplicate an existing library song and no [DownloadConflictPolicy] was provided. */
class DuplicateSongException(
    val existing: Song,
    val track: OnlineCatalogTrack,
) : Exception("La canción ya está en la biblioteca: ${existing.artist} — ${existing.title}")

/** Pending user decision for a download that collides with the library. */
data class DownloadConflict(
    val downloadId: String,
    val source: ActiveDownloadSource,
    val track: OnlineCatalogTrack,
    val existing: Song,
    val candidates: List<OnlineCatalogTrack>,
    val currentCandidateIndex: Int,
    val targetPlaylistId: Long? = null,
    val playlistTargets: List<DownloadPlaylistDestination> = emptyList(),
    val batchId: String? = null,
    val applyToRemainingBatch: Boolean = false,
    val lookupIdentity: TrackIdentity? = null,
)

data class DownloadPlaylistDestination(
    val playlistId: Long,
    val identity: TrackIdentity,
)

fun resolveDownloadPlaylistDestinations(
    destinations: List<DownloadPlaylistDestination>,
    legacyPlaylistId: Long?,
    fallbackIdentity: TrackIdentity,
): List<DownloadPlaylistDestination> =
    destinations.ifEmpty {
        legacyPlaylistId
            ?.let { playlistId ->
                listOf(DownloadPlaylistDestination(playlistId, fallbackIdentity))
            }.orEmpty()
    }

/**
 * Unified in-memory download job for the Descargas center.
 * Shows QUEUED / DOWNLOADING / ERROR / IDLE (conflict) / SUCCESS (kept until dismissed).
 * Display metadata is [currentTrack] ([TrackMeta]); do not clone title/artist/art beside it.
 * [targetPlaylistId] — when set (e.g. LB_IMPORT / catalog playlist), success adds the song to that playlist.
 * [resultSongId] — set on SUCCESS so the UI can play the local song.
 */
data class ActiveDownload(
    val id: String,
    val source: ActiveDownloadSource,
    val candidates: List<OnlineCatalogTrack>,
    val currentCandidateIndex: Int = 0,
    val state: CandidateDownloadState = CandidateDownloadState.DOWNLOADING,
    val progressMessage: String? = null,
    val progressPercent: Int = 0,
    val errorMessage: String? = null,
    val targetPlaylistId: Long? = null,
    val playlistTargets: List<DownloadPlaylistDestination> = emptyList(),
    val resultSongId: Long? = null,
    /** Stable catalog identity used for duplicate claims/checks when the YouTube hit differs. */
    val lookupIdentity: TrackIdentity? = null,
    /** Persisted marker: this transfer was active when its process stopped and may auto-resume. */
    val interrupted: Boolean = false,
    /** True once duplicate checks passed and the transfer/storage pipeline began. */
    val downloadStarted: Boolean = false,
    /** Room/file commit completed; resume may reconcile instead of downloading bytes again. */
    val storageCommitted: Boolean = false,
    /** Durable Overwrite policy; Save As reuses [titleOverride]. */
    val overwriteTargetSongId: Long? = null,
    /** Process/persisted group key for "apply to remaining" conflict policy. */
    val batchId: String? = null,
    /** Save As (or legacy displayTitle); never written into Room song identity. */
    val titleOverride: String? = null,
) : TrackMeta {
    val currentTrack: OnlineCatalogTrack?
        get() = candidates.getOrNull(currentCandidateIndex)

    override val title: String get() = currentTrack?.title.orEmpty()
    override val artist: String get() = currentTrack?.artist.orEmpty()
    override val album: String get() = currentTrack?.album.orEmpty()
    override val artworkUri: String? get() = currentTrack?.artworkUri
    override val durationMs: Long get() = currentTrack?.durationMs ?: 0L
    override val trackNumber: Int get() = currentTrack?.trackNumber ?: 0

    /** UI/notif label; never persist this into [TrackIdentity] that goes to Room. */
    val displayLabel: String
        get() =
            titleOverride?.takeIf { it.isNotBlank() }
                ?: title.ifBlank {
                    if (source == ActiveDownloadSource.LINK) "Enlace YouTube" else "Descarga"
                }

    fun withCurrentIdentity(transform: TrackIdentity.() -> TrackIdentity): ActiveDownload {
        val idx = currentCandidateIndex
        val track = currentTrack ?: return this
        return copy(
            candidates =
                candidates.mapIndexed { i, t ->
                    if (i == idx) track.withIdentity(transform) else t
                },
        )
    }

    fun asError(
        message: String?,
        interrupted: Boolean = false,
    ): ActiveDownload =
        copy(
            state = CandidateDownloadState.ERROR,
            progressMessage = null,
            progressPercent = 0,
            errorMessage = message,
            interrupted = interrupted,
        )

    fun asDownloading(
        progressMessage: String = DownloadMessages.starting,
        progressPercent: Int = 20,
    ): ActiveDownload =
        copy(
            state = CandidateDownloadState.DOWNLOADING,
            progressMessage = progressMessage,
            progressPercent = progressPercent,
            errorMessage = null,
            interrupted = false,
            downloadStarted = true,
        )

    fun asConflict(): ActiveDownload =
        copy(
            state = CandidateDownloadState.IDLE,
            progressMessage = DownloadMessages.conflictInLibrary,
            progressPercent = 0,
            errorMessage = null,
            interrupted = false,
        )

    fun asSuccess(song: Song): ActiveDownload {
        val idx = currentCandidateIndex.coerceIn(0, (candidates.size - 1).coerceAtLeast(0))
        val merged =
            candidates.mapIndexed { index, track ->
                if (index != idx) {
                    track
                } else {
                    track.copy(identity = song.toIdentity().mergePreferring(track.identity))
                }
            }
        return copy(
            candidates = merged,
            currentCandidateIndex = idx,
            state = CandidateDownloadState.SUCCESS,
            progressMessage = DownloadMessages.downloadedShort,
            progressPercent = 100,
            errorMessage = null,
            resultSongId = song.id,
            interrupted = false,
            downloadStarted = true,
            storageCommitted = true,
        )
    }

    fun restoredConflictPolicy(): DownloadConflictPolicy? =
        when {
            overwriteTargetSongId != null -> DownloadConflictPolicy.Overwrite(overwriteTargetSongId)
            !titleOverride.isNullOrBlank() -> DownloadConflictPolicy.SaveAs(titleOverride)
            else -> null
        }

    companion object {
        fun queued(
            id: String,
            source: ActiveDownloadSource,
            candidates: List<OnlineCatalogTrack>,
            currentCandidateIndex: Int = 0,
            targetPlaylistId: Long? = null,
            playlistTargets: List<DownloadPlaylistDestination> = emptyList(),
            resultSongId: Long? = null,
            lookupIdentity: TrackIdentity? = null,
            downloadStarted: Boolean = false,
            storageCommitted: Boolean = false,
            overwriteTargetSongId: Long? = null,
            batchId: String? = null,
            titleOverride: String? = null,
        ): ActiveDownload =
            ActiveDownload(
                id = id,
                source = source,
                candidates = candidates,
                currentCandidateIndex = currentCandidateIndex,
                state = CandidateDownloadState.QUEUED,
                progressMessage = DownloadMessages.queued,
                progressPercent = 0,
                errorMessage = null,
                targetPlaylistId = targetPlaylistId,
                playlistTargets = playlistTargets,
                resultSongId = resultSongId,
                lookupIdentity = lookupIdentity,
                downloadStarted = downloadStarted,
                storageCommitted = storageCommitted,
                overwriteTargetSongId = overwriteTargetSongId,
                batchId = batchId,
                titleOverride = titleOverride,
            )

        /** Advance to the next YouTube match; expands via [newCandidates] when the list was a single placeholder. */
        fun withCycledCandidate(
            download: ActiveDownload,
            newCandidates: List<OnlineCatalogTrack>,
        ): ActiveDownload {
            if (newCandidates.isEmpty()) return download
            val nextIndex =
                if (download.candidates.size <= 1 && newCandidates.size > 1) {
                    val currentId = download.currentTrack?.id
                    val alt = newCandidates.indexOfFirst { it.id != currentId }.takeIf { it >= 0 } ?: 0
                    alt
                } else {
                    (download.currentCandidateIndex + 1) % newCandidates.size
                }
            val stillFailed = download.state.isFailed
            return download.copy(
                candidates =
                    newCandidates.mapIndexed { i, t ->
                        if (i == nextIndex) t.preferMetaFrom(download) else t
                    },
                currentCandidateIndex = nextIndex,
                state = if (stillFailed) CandidateDownloadState.ERROR else CandidateDownloadState.IDLE,
                progressMessage = null,
                progressPercent = 0,
                errorMessage = if (stillFailed) "Match actualizado — tocá Reintentar" else null,
                titleOverride = null,
            )
        }
    }
}

fun ActiveDownload.matchesLane(lane: DownloadLane): Boolean = source.lane == lane

fun List<ActiveDownload>.forLane(lane: DownloadLane): List<ActiveDownload> = filter { it.matchesLane(lane) }
