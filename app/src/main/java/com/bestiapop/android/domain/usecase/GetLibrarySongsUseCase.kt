package com.bestiapop.android.domain.usecase

import com.bestiapop.android.data.model.Album
import com.bestiapop.android.data.model.AlbumOverride
import com.bestiapop.android.data.model.Artist
import com.bestiapop.android.data.model.GenreGroup
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.firstArtworkUri
import com.bestiapop.android.data.model.isLocalArtworkUri
import com.bestiapop.android.data.model.isYouTubeArtworkUri
import com.bestiapop.android.domain.util.GenreTaxonomy
import com.bestiapop.android.domain.util.IdentifyQueryVariants
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.MetadataSplitter
import com.bestiapop.android.domain.util.NaturalTextOrder
import com.bestiapop.android.domain.util.PhoneticMatchHelper
import com.bestiapop.android.domain.util.SearchQueryParser
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.albumArtistKey
import com.bestiapop.android.domain.util.albumGroupingKey
import com.bestiapop.android.domain.util.albumIdentityKey
import com.bestiapop.android.domain.util.deduplicateLocalOverRemote
import com.bestiapop.android.domain.util.dominantNonBlank
import com.bestiapop.android.domain.util.preferredAlbumDisplayName
import com.bestiapop.android.domain.util.songsByAlbumBucket
import com.bestiapop.android.domain.util.songsMatchingAlbumBucket
import com.bestiapop.android.domain.util.sortedWithNaturalOrder
import com.bestiapop.android.domain.util.studioAlbumKeysByArtist
import com.bestiapop.android.ui.SortDirection
import com.bestiapop.android.ui.SortOption
import com.bestiapop.android.ui.components.formatSortRelevantInfo
import com.bestiapop.android.ui.state.LibraryAlbumSegment
import com.bestiapop.android.ui.state.LibraryBrowseFilter
import com.bestiapop.android.ui.state.LibraryListItem
import com.bestiapop.android.ui.state.LibraryListModel
import com.bestiapop.android.ui.state.LibraryViewMode
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap

class GetLibrarySongsUseCase {
    init {
        synchronized(activeInstances) {
            activeInstances.add(this)
        }
    }

    data class CatalogProjection(
        val songs: List<Song>,
        val albums: List<Album>,
        val list: LibraryListModel,
    ) {
        companion object {
            val EMPTY = CatalogProjection(emptyList(), emptyList(), LibraryListModel.EMPTY)
        }
    }

    private data class CachedProjection(
        val songsRef: Any,
        val songsSize: Int,
        val query: String,
        val sortOption: SortOption,
        val sortDirection: SortDirection,
        val overrides: Map<String, AlbumOverride>,
        val listMode: LibraryViewMode,
        val emphasizeLastPlayed: Boolean,
        val projection: CatalogProjection,
    )

    private data class CachedGroupedAlbums(
        val songsRef: Any,
        val songsSize: Int,
        val grouped: Map<String, List<Song>>,
        val inheritedArtwork: Map<Long, String>,
    )

    private data class CachedHaystack(
        val songsRef: Any,
        val songsSize: Int,
        val haystack: Map<Long, String>,
    )

    private data class CachedArtists(
        val songsRef: Any,
        val songsSize: Int,
        val photosRef: Any,
        val sortOption: SortOption,
        val sortDirection: SortDirection,
        val artists: List<Artist>,
    )

    private data class CachedGenres(
        val songsRef: Any,
        val songsSize: Int,
        val sortOption: SortOption,
        val sortDirection: SortDirection,
        val genres: List<GenreGroup>,
    )

    @Volatile
    private var lastCachedProjection: CachedProjection? = null

    @Volatile
    private var lastCachedGrouped: CachedGroupedAlbums? = null

    @Volatile
    private var lastCachedHaystack: CachedHaystack? = null

    @Volatile
    private var lastCachedArtists: CachedArtists? = null

    @Volatile
    private var lastCachedArtistsSecondary: CachedArtists? = null

    private val haystackPruneLock = Any()

    @Volatile
    private var lastCachedGenres: CachedGenres? = null

    private data class CachedSongHaystack(
        val title: String,
        val artist: String,
        val album: String,
        val genre: String,
        val year: Int,
        val haystack: String,
    )

    private val perSongHaystack = ConcurrentHashMap<Long, CachedSongHaystack>()

    fun clearCache() {
        lastCachedProjection = null
        lastCachedGrouped = null
        lastCachedHaystack = null
        lastCachedArtists = null
        lastCachedGenres = null
        perSongHaystack.clear()
    }

    fun getOrBuildHaystack(songs: List<Song>): Map<Long, String> {
        val cached = lastCachedHaystack
        if (cached != null && cached.songsRef === songs) {
            return cached.haystack
        }
        val map = HashMap<Long, String>(songs.size * 2)
        for (song in songs) {
            val entry = perSongHaystack[song.id]
            val h =
                if (entry != null &&
                    entry.title == song.title &&
                    entry.artist == song.artist &&
                    entry.album == song.album &&
                    entry.genre == song.genre &&
                    entry.year == song.year
                ) {
                    entry.haystack
                } else {
                    val computed = searchHaystack(song)
                    perSongHaystack[song.id] =
                        CachedSongHaystack(
                            title = song.title,
                            artist = song.artist,
                            album = song.album,
                            genre = song.genre,
                            year = song.year,
                            haystack = computed,
                        )
                    computed
                }
            map[song.id] = h
        }
        if (perSongHaystack.size > maxOf(songs.size * 2 + 100, 2000)) {
            val currentIds = songs.mapTo(HashSet()) { it.id }
            synchronized(haystackPruneLock) {
                if (perSongHaystack.size > maxOf(songs.size * 2 + 100, 2000)) {
                    perSongHaystack.keys.retainAll(currentIds)
                }
            }
        }
        lastCachedHaystack = CachedHaystack(songs, songs.size, map)
        return map
    }

    fun execute(
        songs: List<Song>,
        query: String,
        sortOption: SortOption,
        sortDirection: SortDirection = SortDirection.defaultFor(sortOption),
        haystackById: Map<Long, String>? = null,
    ): List<Song> = filterAndSort(songs, query, sortOption, sortDirection, haystackById)

    fun projectCatalog(
        songs: List<Song>,
        query: String,
        sortOption: SortOption,
        sortDirection: SortDirection,
        overrides: Map<String, AlbumOverride>,
        listMode: LibraryViewMode,
        emphasizeLastPlayed: Boolean = false,
        haystackById: Map<Long, String>? = null,
    ): CatalogProjection {
        val cached = lastCachedProjection
        if (cached != null &&
            cached.songsRef === songs &&
            cached.songsSize == songs.size &&
            cached.query == query &&
            cached.sortOption == sortOption &&
            cached.sortDirection == sortDirection &&
            cached.overrides == overrides &&
            cached.listMode == listMode &&
            cached.emphasizeLastPlayed == emphasizeLastPlayed
        ) {
            return cached.projection
        }

        val filtered = filterSongs(songs, query, haystackById)
        if (filtered.isEmpty()) {
            return CatalogProjection.EMPTY
        }
        // ALBUM_GROUPS visual order is album blocks + track number, not a global title sort.
        val pool =
            if (listMode == LibraryViewMode.FLAT) {
                sortSongs(filtered, sortOption, sortDirection)
            } else {
                filtered
            }

        val cachedGrouped = lastCachedGrouped
        val grouped =
            if (cachedGrouped != null &&
                cachedGrouped.songsRef === filtered &&
                cachedGrouped.songsSize == filtered.size
            ) {
                cachedGrouped.grouped
            } else {
                songsByAlbumBucket(pool, IdentifyRanking::isGenericAlbum)
            }

        val albums = albumsFromGrouped(grouped, overrides, sortOption, sortDirection)
        val inherited = albumArtworkBySongId(pool, grouped, albums)
        lastCachedGrouped =
            CachedGroupedAlbums(
                songsRef = filtered,
                songsSize = filtered.size,
                grouped = grouped,
                inheritedArtwork = inherited,
            )
        val projection =
            CatalogProjection(
                songs = pool,
                albums = albums,
                list =
                    listModelFrom(
                        songs = pool,
                        grouped = grouped,
                        albums = albums,
                        viewMode = listMode,
                        sortOption = sortOption,
                        emphasizeLastPlayed = emphasizeLastPlayed,
                        inheritedArtwork = inherited,
                    ),
            )

        lastCachedProjection =
            CachedProjection(
                songsRef = songs,
                songsSize = songs.size,
                query = query,
                sortOption = sortOption,
                sortDirection = sortDirection,
                overrides = overrides,
                listMode = listMode,
                emphasizeLastPlayed = emphasizeLastPlayed,
                projection = projection,
            )
        return projection
    }

    fun recentSongs(
        songs: List<Song>,
        query: String,
        lastPlayedAtById: Map<Long, Long> = emptyMap(),
    ): List<Song> {
        val stamped = ArrayList<Song>()
        for (song in songs) {
            val ts = lastPlayedAtById[song.id] ?: song.lastPlayedAt
            if (ts <= 0L) continue
            stamped += if (song.lastPlayedAt == ts) song else song.copy(lastPlayedAt = ts)
        }
        return filterSongs(stamped, query, haystackById = null)
            .sortedByDescending { it.lastPlayedAt }
    }

    fun frequentSongs(
        songs: List<Song>,
        query: String = "",
        playCountsById: Map<Long, Int> = emptyMap(),
        lastPlayedAtById: Map<Long, Long> = emptyMap(),
        minPlays: Int = 1,
        limit: Int = 20,
    ): List<Song> {
        val stamped = ArrayList<Song>()
        for (song in songs) {
            val count = playCountsById[song.id] ?: 0
            if (count < minPlays) continue
            val ts = lastPlayedAtById[song.id] ?: song.lastPlayedAt
            stamped += if (song.lastPlayedAt == ts) song else song.copy(lastPlayedAt = ts)
        }
        val filtered = if (query.isNotBlank()) filterSongs(stamped, query, haystackById = null) else stamped
        return filtered
            .sortedWith(
                compareByDescending<Song> { playCountsById[it.id] ?: 0 }
                    .thenByDescending { it.lastPlayedAt },
            ).take(limit)
    }

    fun songsInOrder(
        pool: List<Song>,
        ids: List<Long>,
    ): List<Song> {
        if (ids.isEmpty() || pool.isEmpty()) return emptyList()
        val targetIds = ids.toHashSet()
        val byId = HashMap<Long, Song>(targetIds.size)
        for (song in pool) {
            if (song.id in targetIds) {
                byId[song.id] = song
                if (byId.size == targetIds.size) break
            }
        }
        return ids.mapNotNull { byId[it] }
    }

    private fun filterAndSort(
        songs: List<Song>,
        query: String,
        sortOption: SortOption,
        sortDirection: SortDirection,
        haystackById: Map<Long, String>? = null,
    ): List<Song> = sortSongs(filterSongs(songs, query, haystackById), sortOption, sortDirection)

    private fun filterSongs(
        songs: List<Song>,
        query: String,
        haystackById: Map<Long, String>?,
    ): List<Song> {
        if (query.isBlank()) return songs
        val normalizedQuery = TrackMatchKeys.normalize(query)
        if (normalizedQuery.isEmpty()) return emptyList()
        val parsed = SearchQueryParser.parse(query)
        val textTokens = if (parsed.textTokens.isNotEmpty()) parsed.textTokens else normalizedQuery.split(' ').filter { it.isNotEmpty() }
        val effectiveTextQuery = parsed.textQuery.ifEmpty { normalizedQuery }
        val foldedQuery = TrackMatchKeys.foldRomajiVowels(effectiveTextQuery)
        val meaningfulTokens = if (textTokens.size > 1) textTokens.filterNot { it in TrackMatchKeys.SEARCH_STOP_WORDS } else emptyList()

        val rawNormalizedTokens =
            if (parsed.hasYearConstraint) {
                normalizedQuery.split(' ').filter { it.isNotEmpty() }
            } else {
                textTokens
            }

        // 1. Ultra-fast primary haystack matching (direct substring check on pre-normalized haystack)
        val primaryMatches =
            songs.filter { song ->
                val haystack = haystackById?.get(song.id) ?: searchHaystack(song)
                if (TrackMatchKeys.matchesNormalizedHaystack(
                        haystack = haystack,
                        normalizedQuery = normalizedQuery,
                        queryTokens = rawNormalizedTokens,
                        foldedQuery = if (parsed.hasYearConstraint) null else foldedQuery,
                        meaningfulTokens = if (parsed.hasYearConstraint) null else meaningfulTokens,
                    )
                ) {
                    return@filter true
                }
                if (parsed.hasYearConstraint && parsed.textTokens.isEmpty()) {
                    return@filter parsed.matchesYear(song.year)
                }
                val matchesText =
                    TrackMatchKeys.matchesNormalizedHaystack(
                        haystack,
                        effectiveTextQuery,
                        textTokens,
                        foldedQuery,
                        meaningfulTokens,
                    )
                if (!matchesText) return@filter false
                if (parsed.hasYearConstraint) {
                    return@filter parsed.matchesYear(song.year)
                }
                true
            }
        if (primaryMatches.isNotEmpty()) return primaryMatches

        // 2. Secondary fallback: Lyrics search (if multi-word or long phrase candidate)
        if (parsed.isLyricSearchCandidate) {
            val lyricMatches =
                songs.filter { song ->
                    val lyrics = song.lyrics?.trim()
                    if (lyrics.isNullOrBlank() || lyrics.equals("null", ignoreCase = true)) {
                        false
                    } else {
                        val normLyrics = TrackMatchKeys.normalize(lyrics)
                        textTokens.all { normLyrics.contains(it) }
                    }
                }
            if (lyricMatches.isNotEmpty()) return lyricMatches
        }

        // 3. Secondary fallback: Fast fuzzy token & word prefix search (only for queries length >= 3)
        if (textTokens.isNotEmpty() && normalizedQuery.length >= 3) {
            val fuzzyMatches =
                songs.filter { song ->
                    val haystack = haystackById?.get(song.id) ?: searchHaystack(song)
                    haystackMatchesFuzzyTokens(haystack, textTokens)
                }
            if (fuzzyMatches.isNotEmpty()) return fuzzyMatches
        }

        // 4. Acoustic phonetic fallback: Handles homophones (only for queries length >= 4)
        if (textTokens.isNotEmpty() && normalizedQuery.length >= 4) {
            val queryFolded = PhoneticMatchHelper.fold(effectiveTextQuery)
            val queryTokens = queryFolded.split(' ').filter { it.length >= 2 }
            val phoneticMatches =
                songs.filter { song ->
                    PhoneticMatchHelper.matchesPhoneticallyFolded(
                        queryFolded,
                        "${song.artist} ${song.title}",
                        queryTokens = queryTokens,
                    ) ||
                        PhoneticMatchHelper.matchesPhoneticallyFolded(
                            queryFolded,
                            song.title,
                            queryTokens = queryTokens,
                        ) ||
                        PhoneticMatchHelper.matchesPhoneticallyFolded(
                            queryFolded,
                            song.artist,
                            queryTokens = queryTokens,
                        )
                }
            if (phoneticMatches.isNotEmpty()) return phoneticMatches
        }

        return emptyList()
    }

    private fun haystackMatchesFuzzyTokens(
        haystack: String,
        tokens: List<String>,
    ): Boolean =
        tokens.all { qToken ->
            var start = 0
            val len = haystack.length
            var matched = false
            while (start < len) {
                while (start < len && haystack[start] == ' ') start++
                if (start >= len) break
                var end = start
                while (end < len && haystack[end] != ' ') end++
                val word = haystack.substring(start, end)
                if (PhoneticMatchHelper.matchesFuzzyToken(qToken, word)) {
                    matched = true
                    break
                }
                start = end + 1
            }
            matched
        }

    fun filterSongsWithRelevance(
        songs: List<Song>,
        query: String,
        haystackById: Map<Long, String>? = null,
    ): List<Song> {
        val filtered = filterSongs(songs, query, haystackById)
        if (filtered.size <= 1 || query.isBlank()) return filtered
        return rankSongsByRelevance(filtered, query, haystackById)
    }

    fun rankSongsByRelevance(
        songs: List<Song>,
        query: String,
        haystackById: Map<Long, String>? = null,
    ): List<Song> {
        if (songs.size <= 1 || query.isBlank()) return songs
        val normalizedQuery = TrackMatchKeys.normalize(query)
        if (normalizedQuery.isEmpty()) return songs
        val tokens = normalizedQuery.split(' ').filter { it.isNotEmpty() }

        val scores = HashMap<Long, Int>(songs.size * 2)
        for (song in songs) {
            val h = haystackById?.get(song.id) ?: searchHaystack(song)
            scores[song.id] = calculateRelevanceScore(song, normalizedQuery, tokens, h)
        }
        return songs.sortedWith { a, b ->
            val sa = scores[a.id] ?: 0
            val sb = scores[b.id] ?: 0
            if (sa != sb) {
                sb.compareTo(sa)
            } else {
                NaturalTextOrder.toSortKey(a.title).compareTo(NaturalTextOrder.toSortKey(b.title))
            }
        }
    }

    private fun calculateRelevanceScore(
        song: Song,
        normalizedQuery: String,
        tokens: List<String>,
        haystack: String,
    ): Int {
        val normTitle = TrackMatchKeys.normalize(song.title)
        val normArtist = TrackMatchKeys.normalize(song.artist)
        val normAlbum = TrackMatchKeys.normalize(song.album)
        val normGenre = TrackMatchKeys.normalize(song.genre)

        var score = 0
        if (normTitle == normalizedQuery) {
            score += 10_000
        } else if (normTitle.startsWith(normalizedQuery)) {
            score += 5_000
        } else if (normTitle.contains(normalizedQuery)) {
            score += 2_000
        }

        if (normArtist == normalizedQuery) {
            score += 4_000
        } else if (normArtist.startsWith(normalizedQuery)) {
            score += 3_000
        } else if (normArtist.contains(normalizedQuery)) {
            score += 1_200
        }

        if (normAlbum == normalizedQuery) {
            score += 2_500
        } else if (normAlbum.startsWith(normalizedQuery)) {
            score += 1_500
        } else if (normAlbum.contains(normalizedQuery)) {
            score += 1_000
        }

        if (normGenre == normalizedQuery) {
            score += 800
        } else if (normGenre.contains(normalizedQuery)) {
            score += 500
        }

        if (tokens.isNotEmpty()) {
            if (tokens.all { normTitle.contains(it) }) score += 1_500
            if (tokens.all { normArtist.contains(it) }) score += 1_200
            if (tokens.all { normAlbum.contains(it) }) score += 800
            val titleAndArtist = "$normTitle $normArtist"
            if (tokens.all { titleAndArtist.contains(it) }) score += 1_000
            if (tokens.all { haystack.contains(it) }) score += 400
        }

        return score
    }

    private fun sortSongs(
        songs: List<Song>,
        sortOption: SortOption,
        sortDirection: SortDirection,
    ): List<Song> {
        if (songs.size <= 1) return songs
        val ascending = sortDirection == SortDirection.ASC
        return when (sortOption) {
            SortOption.TITLE -> {
                songs.sortedByText(ascending) { it.title }
            }

            SortOption.ARTIST -> {
                songs.sortedByText(ascending) { it.artist }
            }

            SortOption.ALBUM -> {
                songs.sortedByText(ascending) { it.album }
            }

            SortOption.GENRE -> {
                songs.sortedByText(ascending) { it.genre }
            }

            SortOption.DATE_ADDED -> {
                if (ascending) songs.sortedBy { it.dateAdded } else songs.sortedByDescending { it.dateAdded }
            }
        }
    }

    private fun List<Song>.sortedByText(
        ascending: Boolean,
        selector: (Song) -> String,
    ): List<Song> = sortedWithNaturalOrder(ascending, selector)

    fun compareSongsWithinAlbum(
        a: Song,
        b: Song,
    ): Int =
        com.bestiapop.android.data.util
            .compareSongsWithinAlbum(a, b)

    fun sortSongsWithinAlbum(songs: List<Song>): List<Song> = songs.sortedWith(::compareSongsWithinAlbum)

    fun songsFromListItems(items: List<LibraryListItem>): List<Song> = items.mapNotNull { (it as? LibraryListItem.SongRow)?.song }

    /**
     * Compact list index: optional album segments + visual song order.
     * ALBUM_GROUPS orders album blocks with the same keys as [extractAlbums];
     * songs inside each album stay by track number (unknown tracks last).
     */
    fun buildListModel(
        songs: List<Song>,
        viewMode: LibraryViewMode,
        overrides: Map<String, AlbumOverride> = emptyMap(),
        sortOption: SortOption = SortOption.TITLE,
        sortDirection: SortDirection = SortDirection.ASC,
        emphasizeLastPlayed: Boolean = false,
    ): LibraryListModel {
        if (songs.isEmpty()) return LibraryListModel.EMPTY
        val grouped = songsByAlbumBucket(songs, IdentifyRanking::isGenericAlbum)
        val albums = albumsFromGrouped(grouped, overrides, sortOption, sortDirection)
        val albumArtworks = albumArtworkBySongId(songs, grouped, albums)
        return listModelFrom(songs, grouped, albums, viewMode, sortOption, emphasizeLastPlayed, albumArtworks)
    }

    fun buildListItems(
        songs: List<Song>,
        viewMode: LibraryViewMode,
        overrides: Map<String, AlbumOverride> = emptyMap(),
        sortOption: SortOption = SortOption.TITLE,
        sortDirection: SortDirection = SortDirection.ASC,
        emphasizeLastPlayed: Boolean = false,
    ): List<LibraryListItem> =
        buildListModel(songs, viewMode, overrides, sortOption, sortDirection, emphasizeLastPlayed)
            .toListItems()

    internal fun searchHaystack(song: Song): String {
        val yearPart = if (song.year > 0) " ${song.year}" else ""
        val genreAliases = GenreTaxonomy.expandAliases(song.genre).joinToString(" ")
        val genrePart = if (genreAliases.isNotEmpty()) " $genreAliases" else ""
        MetadataSplitter.extractAndRegisterAliases(song.artist)
        val artistAliases = MetadataSplitter.artistAliases(song.artist).joinToString(" ")
        val artistPart = if (artistAliases.isNotEmpty()) " $artistAliases" else ""
        val raw = "${song.title} ${song.artist}$artistPart ${song.album} ${song.genre}$yearPart$genrePart"
        val base = TrackMatchKeys.normalize(IdentifyQueryVariants.searchTokens(raw))
        // Expand with transliterated Latin for non-Latin artist/title/album names
        val transliterated =
            NaturalTextOrder.transliterateToLatin(
                "${song.title} ${song.artist}$artistPart ${song.album}",
            )
        val transNorm = TrackMatchKeys.normalize(transliterated)
        return if (transNorm != base && transNorm.isNotBlank()) "$base $transNorm" else base
    }

    private fun albumArtworkBySongId(
        songs: List<Song>,
        grouped: Map<String, List<Song>>,
        albums: List<Album>,
    ): Map<Long, String> {
        val albumArtByKey = HashMap<String, String>(albums.size * 3)

        fun putArt(
            key: String,
            art: String,
        ) {
            val existing = albumArtByKey[key]
            if (existing == null ||
                (!isLocalArtworkUri(existing) && isLocalArtworkUri(art)) ||
                (isYouTubeArtworkUri(existing) && !isYouTubeArtworkUri(art))
            ) {
                albumArtByKey[key] = art
            }
        }
        for (album in albums) {
            val art = album.artworkUri
            if (!art.isNullOrBlank()) {
                val artistKey = albumArtistKey(album.artist, album.name)
                putArt(artistKey, art)
                putArt(album.groupingKey, art)
                putArt(album.name, art)
            }
        }
        val out = HashMap<Long, String>(songs.size)
        for ((bucketKey, albumSongs) in grouped) {
            val isGeneric = albumSongs.all { IdentifyRanking.isGenericAlbum(it.album) }
            if (isGeneric) {
                // Generic/Unknown albums do not inherit covers across unrelated tracks
                for (song in albumSongs) {
                    val art = song.artworkUri?.takeIf(String::isNotBlank)
                    if (art != null) out[song.id] = art
                }
                continue
            }
            val candidatesArt = albumSongs.firstArtworkUri()
            val dominantArtist = dominantArtistFromSongs(albumSongs, "")
            val albumArt =
                albumArtByKey[albumArtistKey(dominantArtist, bucketKey)]
                    ?: albumArtByKey[bucketKey]
            val art =
                when {
                    isLocalArtworkUri(albumArt) -> albumArt
                    isLocalArtworkUri(candidatesArt) -> candidatesArt
                    !albumArt.isNullOrBlank() && !isYouTubeArtworkUri(albumArt) -> albumArt
                    !candidatesArt.isNullOrBlank() && !isYouTubeArtworkUri(candidatesArt) -> candidatesArt
                    !albumArt.isNullOrBlank() -> albumArt
                    else -> candidatesArt
                } ?: continue
            for (song in albumSongs) {
                out[song.id] = art
            }
        }
        return out
    }

    private fun listModelFrom(
        songs: List<Song>,
        grouped: Map<String, List<Song>>,
        albums: List<Album>,
        viewMode: LibraryViewMode,
        sortOption: SortOption,
        emphasizeLastPlayed: Boolean,
        inheritedArtwork: Map<Long, String>,
    ): LibraryListModel =
        when (viewMode) {
            LibraryViewMode.FLAT -> {
                LibraryListModel.of(
                    songsVisual = songs,
                    inheritedArtworkBySongId = inheritedArtwork,
                    sortOption = sortOption,
                    emphasizeLastPlayed = emphasizeLastPlayed,
                )
            }

            LibraryViewMode.ALBUM_GROUPS -> {
                val visual = ArrayList<Song>(songs.size)
                val segments = ArrayList<LibraryAlbumSegment>(albums.size)
                albums.forEach { album ->
                    val albumSongs = songsInGroupedAlbum(grouped, album.groupingKey)
                    val start = visual.size
                    visual.addAll(albumSongs)
                    val songCount = albumSongs.size
                    val ids = ArrayList<Long>(songCount)
                    for (i in 0 until songCount) {
                        ids.add(albumSongs[i].id)
                    }
                    segments +=
                        LibraryAlbumSegment(
                            albumName = album.name,
                            displayName = album.displayName,
                            artistName = album.artist,
                            artworkUri = album.artworkUri,
                            groupingKey = album.groupingKey,
                            sortHint =
                                formatSortRelevantInfo(
                                    sortOption = sortOption,
                                    genre = album.genre,
                                    dateAdded = album.dateAdded,
                                ),
                            start = start,
                            count = songCount,
                            songIds = ids,
                        )
                }
                LibraryListModel.of(
                    songsVisual = visual,
                    segments = segments,
                    inheritedArtworkBySongId = inheritedArtwork,
                    sortOption = sortOption,
                    emphasizeLastPlayed = emphasizeLastPlayed,
                )
            }
        }

    fun songsForAlbum(
        songs: List<Song>,
        albumKey: String,
        artistHint: String? = null,
    ): List<Song> {
        val bucket = songsMatchingAlbumBucket(songs, albumKey, IdentifyRanking::isGenericAlbum)
        val expectedArtist =
            artistHint
                ?.trim()
                ?.takeIf { it.isNotBlank() && !IdentifyRanking.isPlaceholderArtist(it) }
        val filtered =
            if (expectedArtist == null) {
                bucket
            } else {
                bucket
                    .filter { song ->
                        com.bestiapop.android.domain.util
                            .artistsCompatible(song.artist, expectedArtist) ||
                            com.bestiapop.android.domain.util.MetadataSplitter
                                .splitArtists(song.artist)
                                .any {
                                    com.bestiapop.android.domain.util
                                        .artistsCompatible(it, expectedArtist)
                                }
                    }.ifEmpty { bucket }
            }
        return sortSongsWithinAlbum(filtered.deduplicateLocalOverRemote())
    }

    fun extractAlbums(
        songs: List<Song>,
        overrides: Map<String, AlbumOverride> = emptyMap(),
        sortOption: SortOption = SortOption.TITLE,
        sortDirection: SortDirection = SortDirection.ASC,
    ): List<Album> =
        albumsFromGrouped(
            songsByAlbumBucket(songs, IdentifyRanking::isGenericAlbum),
            overrides,
            sortOption,
            sortDirection,
        )

    fun extractArtists(
        songs: List<Song>,
        artistPhotoMap: Map<String, String> = emptyMap(),
        sortOption: SortOption = SortOption.TITLE,
        sortDirection: SortDirection = SortDirection.ASC,
    ): List<Artist> {
        val cached =
            listOfNotNull(lastCachedArtists, lastCachedArtistsSecondary).firstOrNull { entry ->
                entry.songsRef === songs &&
                    entry.songsSize == songs.size &&
                    entry.photosRef == artistPhotoMap &&
                    entry.sortOption == sortOption &&
                    entry.sortDirection == sortDirection
            }
        if (cached != null) {
            return cached.artists
        }
        val ascending = sortDirection == SortDirection.ASC
        val candidateArtists =
            MetadataSplitter.buildCandidateArtists(
                songs,
                { it.artist },
                IdentifyRanking::isPlaceholderArtist,
            )
        // Group by identity key, collecting all variant names and songs per key
        val keyToVariants = LinkedHashMap<String, MutableSet<String>>()
        val keyToSongs = LinkedHashMap<String, MutableList<Song>>()
        for (song in songs) {
            val tokens = MetadataSplitter.splitArtists(song.artist, candidateArtists)
            if (tokens.isEmpty()) {
                val key = MetadataSplitter.artistIdentityKey("Unknown Artist")
                keyToVariants.getOrPut(key) { mutableSetOf() }.add("Unknown Artist")
                keyToSongs.getOrPut(key) { mutableListOf() }.add(song)
            } else {
                val keysForSong = mutableSetOf<String>()
                for (token in tokens) {
                    val key = MetadataSplitter.artistIdentityKey(token)
                    keyToVariants.getOrPut(key) { mutableSetOf() }.add(token)
                    if (keysForSong.add(key)) {
                        keyToSongs.getOrPut(key) { mutableListOf() }.add(song)
                    }
                }
            }
        }
        val artists =
            keyToSongs.map { (key, artistSongs) ->
                val variants = keyToVariants[key].orEmpty()
                val displayName = MetadataSplitter.preferredArtistDisplayName(variants)
                val studio = studioAlbumKeysByArtist(artistSongs, IdentifyRanking::isGenericAlbum)
                val distinctAlbumKeys = HashSet<String>(artistSongs.size)
                for (song in artistSongs) {
                    distinctAlbumKeys.add(
                        albumGroupingKey(song.album, song.artist, studio, IdentifyRanking::isGenericAlbum),
                    )
                }
                val photoArt =
                    artistPhotoMap[key]
                        ?: artistPhotoMap[displayName]
                        ?: variants.firstNotNullOfOrNull { artistPhotoMap[it] }
                        ?: variants.firstNotNullOfOrNull { artistPhotoMap[MetadataSplitter.artistIdentityKey(it)] }
                        ?: artistSongs.firstArtworkUri()
                Artist(
                    name = displayName,
                    songCount = artistSongs.size,
                    albumCount = distinctAlbumKeys.size,
                    photoUri = photoArt,
                    genre = dominantGenreFromSongs(artistSongs),
                    dateAdded = artistSongs.maxOfOrNull { it.dateAdded },
                )
            }
        val result =
            when (sortOption) {
                SortOption.TITLE, SortOption.ARTIST, SortOption.ALBUM -> {
                    artists.sortedAggregates(ascending) { it.name }
                }

                SortOption.GENRE -> {
                    artists.sortedAggregates(ascending) { it.genre ?: "" }
                }

                SortOption.DATE_ADDED -> {
                    artists.sortedAggregates(ascending, useLong = true, longKey = { it.dateAdded }) { it.name }
                }
            }
        lastCachedArtistsSecondary = lastCachedArtists
        lastCachedArtists =
            CachedArtists(
                songsRef = songs,
                songsSize = songs.size,
                photosRef = artistPhotoMap,
                sortOption = sortOption,
                sortDirection = sortDirection,
                artists = result,
            )
        return result
    }

    /**
     * Groups by genre label; blank → [Song.UNKNOWN_GENRE]. Known genres sorted; Unknown always last.
     */
    fun extractGenres(
        songs: List<Song>,
        sortOption: SortOption = SortOption.TITLE,
        sortDirection: SortDirection = SortDirection.ASC,
    ): List<GenreGroup> {
        if (songs.isEmpty()) return emptyList()
        val cached = lastCachedGenres
        if (cached != null &&
            cached.songsRef === songs &&
            cached.songsSize == songs.size &&
            cached.sortOption == sortOption &&
            cached.sortDirection == sortDirection
        ) {
            return cached.genres
        }
        val ascending = sortDirection == SortDirection.ASC
        // Group by identity key, collecting all variant names and songs per key
        val keyToVariants = LinkedHashMap<String, MutableSet<String>>()
        val keyToSongs = LinkedHashMap<String, MutableList<Song>>()
        for (song in songs) {
            val tokens = MetadataSplitter.splitGenres(song.genre)
            if (tokens.isEmpty()) {
                val unknownKey = MetadataSplitter.genreIdentityKey(Song.UNKNOWN_GENRE)
                keyToVariants.getOrPut(unknownKey) { mutableSetOf() }.add(Song.UNKNOWN_GENRE)
                keyToSongs.getOrPut(unknownKey) { mutableListOf() }.add(song)
            } else {
                val keysForSong = mutableSetOf<String>()
                for (token in tokens) {
                    val key = MetadataSplitter.genreIdentityKey(token)
                    keyToVariants.getOrPut(key) { mutableSetOf() }.add(token)
                    if (keysForSong.add(key)) {
                        keyToSongs.getOrPut(key) { mutableListOf() }.add(song)
                    }
                }
            }
        }
        val groups =
            keyToSongs.map { (key, genreSongs) ->
                val variants = keyToVariants[key].orEmpty()
                val displayName =
                    if (variants.any { it.equals(Song.UNKNOWN_GENRE, ignoreCase = true) }) {
                        Song.UNKNOWN_GENRE
                    } else {
                        MetadataSplitter.preferredGenreDisplayName(variants)
                    }
                GenreGroup(
                    name = displayName,
                    songCount = genreSongs.size,
                    artworkUri = genreSongs.firstArtworkUri(),
                    dateAdded = genreSongs.maxOfOrNull { it.dateAdded },
                )
            }
        val (unknown, known) = groups.partition { it.name.equals(Song.UNKNOWN_GENRE, ignoreCase = true) }
        val sortedKnown =
            when (sortOption) {
                SortOption.TITLE, SortOption.ARTIST, SortOption.ALBUM, SortOption.GENRE -> {
                    known.sortedAggregates(ascending) { it.name }
                }

                SortOption.DATE_ADDED -> {
                    known.sortedAggregates(ascending, useLong = true, longKey = { it.dateAdded }) { it.name }
                }
            }
        val result = sortedKnown + unknown
        lastCachedGenres =
            CachedGenres(
                songsRef = songs,
                songsSize = songs.size,
                sortOption = sortOption,
                sortDirection = sortDirection,
                genres = result,
            )
        return result
    }

    private fun <T> List<T>.sortedAggregates(
        ascending: Boolean,
        useLong: Boolean = false,
        longKey: ((T) -> Long?)? = null,
        stringKey: (T) -> String,
    ): List<T> =
        if (useLong && longKey != null) {
            if (ascending) sortedBy { longKey(it) ?: 0L } else sortedByDescending { longKey(it) ?: 0L }
        } else {
            sortedWithNaturalOrder(ascending, stringKey)
        }

    fun songsForArtist(
        songs: List<Song>,
        artistName: String,
    ): List<Song> {
        val targetKey = MetadataSplitter.artistIdentityKey(artistName)
        val candidateArtists = MetadataSplitter.buildCandidateArtists(songs, artistOf = { it.artist })
        return songs.filter { song ->
            MetadataSplitter.splitArtists(song.artist, candidateArtists).any {
                MetadataSplitter.artistIdentityKey(it) == targetKey
            }
        }
    }

    fun songsMatchingGenre(
        songs: List<Song>,
        genreName: String,
    ): List<Song> {
        val targetKey = MetadataSplitter.genreIdentityKey(genreName)
        return songs.filter { song ->
            val tokens = MetadataSplitter.splitGenres(song.genre)
            if (tokens.isEmpty()) {
                genreName.equals(Song.UNKNOWN_GENRE, ignoreCase = true)
            } else {
                tokens.any { MetadataSplitter.genreIdentityKey(it) == targetKey }
            }
        }
    }

    /**
     * Flattens the songs represented by the current browse projection (play-all / shuffle).
     */
    fun songsForBrowseProjection(
        filter: LibraryBrowseFilter,
        songs: List<Song>,
        viewMode: LibraryViewMode = LibraryViewMode.FLAT,
        albums: List<Album>? = null,
        artists: List<Artist>? = null,
        genres: List<GenreGroup>? = null,
        sortOption: SortOption = SortOption.TITLE,
        sortDirection: SortDirection = SortDirection.ASC,
        overrides: Map<String, AlbumOverride> = emptyMap(),
    ): List<Song> {
        if (songs.isEmpty()) return emptyList()
        return when (filter) {
            LibraryBrowseFilter.SONGS -> {
                buildListModel(songs, viewMode, overrides, sortOption, sortDirection).songsVisual
            }

            LibraryBrowseFilter.RECENT -> {
                songs.filter { it.lastPlayedAt > 0 }.sortedByDescending { it.lastPlayedAt }
            }

            LibraryBrowseFilter.ALBUMS -> {
                val grouped = songsByAlbumBucket(songs, IdentifyRanking::isGenericAlbum)
                val albumList = albums ?: albumsFromGrouped(grouped, emptyMap())
                albumList.flatMap { album -> songsInGroupedAlbum(grouped, album.groupingKey) }
            }

            LibraryBrowseFilter.ARTISTS -> {
                val artistList = artists ?: extractArtists(songs)
                val candidateArtists = MetadataSplitter.buildCandidateArtists(songs, artistOf = { it.artist })
                val keyToSongs = LinkedHashMap<String, MutableList<Song>>()
                for (song in songs) {
                    val tokens = MetadataSplitter.splitArtists(song.artist, candidateArtists)
                    val keys =
                        if (tokens.isEmpty()) {
                            listOf(MetadataSplitter.artistIdentityKey("Unknown Artist"))
                        } else {
                            tokens.map { MetadataSplitter.artistIdentityKey(it) }
                        }
                    for (k in keys.distinct()) {
                        keyToSongs.getOrPut(k) { mutableListOf() }.add(song)
                    }
                }
                artistList.flatMap { artist ->
                    keyToSongs[MetadataSplitter.artistIdentityKey(artist.name)].orEmpty()
                }
            }

            LibraryBrowseFilter.GENRES -> {
                val genreList = genres ?: extractGenres(songs)
                val keyToSongs = LinkedHashMap<String, MutableList<Song>>()
                for (song in songs) {
                    val tokens = MetadataSplitter.splitGenres(song.genre)
                    val keys =
                        if (tokens.isEmpty()) {
                            listOf(MetadataSplitter.genreIdentityKey(Song.UNKNOWN_GENRE))
                        } else {
                            tokens.map { MetadataSplitter.genreIdentityKey(it) }
                        }
                    for (k in keys.distinct()) {
                        keyToSongs.getOrPut(k) { mutableListOf() }.add(song)
                    }
                }
                genreList.flatMap { genre ->
                    keyToSongs[MetadataSplitter.genreIdentityKey(genre.name)].orEmpty()
                }
            }

            LibraryBrowseFilter.PLAYLISTS -> {
                emptyList()
            }
        }
    }

    private fun List<Song>.caseInsensitiveBuckets(keyOf: (Song) -> String): Map<String, List<Song>> {
        val buckets = TreeMap<String, MutableList<Song>>(String.CASE_INSENSITIVE_ORDER)
        for (song in this) {
            buckets.getOrPut(keyOf(song)) { ArrayList() }.add(song)
        }
        return buckets
    }

    private fun albumsFromGrouped(
        grouped: Map<String, List<Song>>,
        overrides: Map<String, AlbumOverride> = emptyMap(),
        sortOption: SortOption = SortOption.TITLE,
        sortDirection: SortDirection = SortDirection.ASC,
    ): List<Album> {
        val ascending = sortDirection == SortDirection.ASC
        val albums = ArrayList<Album>(grouped.size)
        for ((bucketKey, albumSongs) in grouped) {
            val albumName =
                preferredAlbumDisplayNameFromSongs(albumSongs).ifBlank {
                    albumSongs.first().album
                }
            val override = overrideForBucket(overrides, bucketKey, albumName)
            val firstArt = albumSongs.firstArtworkUri()
            val artistName = dominantArtistFromSongs(albumSongs, "Unknown Artist")
            var derivedYear = 0
            var maxDateAdded: Long? = null
            for (i in albumSongs.indices) {
                val song = albumSongs[i]
                if (derivedYear == 0 && song.year > 0) {
                    derivedYear = song.year
                }
                if (maxDateAdded == null || song.dateAdded > maxDateAdded) {
                    maxDateAdded = song.dateAdded
                }
            }
            val chosenArtworkUri =
                when {
                    override?.artworkUri?.isNotBlank() == true -> override.artworkUri
                    isLocalArtworkUri(firstArt) -> firstArt
                    else -> firstArt
                }
            albums.add(
                Album(
                    name = albumName,
                    displayName = override?.displayName?.takeIf { it.isNotBlank() } ?: albumName,
                    artist = override?.artist?.takeIf { it.isNotBlank() } ?: artistName,
                    songCount = albumSongs.size,
                    artworkUri = chosenArtworkUri,
                    genre =
                        override?.genre?.takeIf { it.isNotBlank() }
                            ?: dominantGenreFromSongs(albumSongs),
                    year = if (override != null && override.year > 0) override.year else derivedYear,
                    dateAdded = maxDateAdded,
                    groupingKey = bucketKey,
                ),
            )
        }
        return when (sortOption) {
            SortOption.TITLE, SortOption.ALBUM -> {
                albums.sortedAggregates(ascending) { it.displayName }
            }

            SortOption.ARTIST -> {
                albums.sortedAggregates(ascending) { it.artist }
            }

            SortOption.GENRE -> {
                albums.sortedAggregates(ascending) { it.genre ?: "" }
            }

            SortOption.DATE_ADDED -> {
                albums.sortedAggregates(ascending, useLong = true, longKey = { it.dateAdded }) { it.displayName }
            }
        }
    }

    private fun preferredAlbumDisplayNameFromSongs(songs: List<Song>): String {
        if (songs.isEmpty()) return ""
        if (songs.size == 1) return songs.first().album.trim()
        val names = ArrayList<String>(songs.size)
        for (i in songs.indices) {
            names.add(songs[i].album)
        }
        return preferredAlbumDisplayName(names)
    }

    private fun dominantArtistFromSongs(
        songs: List<Song>,
        default: String = "Unknown Artist",
    ): String = dominantNonBlank(songs.map { it.artist }, default)

    private fun songsInGroupedAlbum(
        grouped: Map<String, List<Song>>,
        albumKey: String,
    ): List<Song> {
        val bucket =
            grouped[albumKey]
                ?: run {
                    val target = albumIdentityKey(albumKey)
                    grouped[target]
                        ?: grouped.entries
                            .firstOrNull { (_, songs) ->
                                preferredAlbumDisplayNameFromSongs(songs).equals(albumKey, ignoreCase = true)
                            }?.value
                }
        return sortSongsWithinAlbum(bucket.orEmpty())
    }

    private fun overrideForBucket(
        overrides: Map<String, AlbumOverride>,
        bucketKey: String,
        preferredName: String,
    ): AlbumOverride? {
        if (overrides.isEmpty() || bucketKey.isEmpty()) return null
        overrides[preferredName]?.let { return it }
        return overrides.entries.firstOrNull { albumIdentityKey(it.key) == bucketKey }?.value
    }

    private fun dominantGenreFromSongs(songs: List<Song>): String? {
        if (songs.isEmpty()) return null
        val counts = HashMap<String, Int>(8)
        var maxGenre: String? = null
        var maxCount = 0
        for (i in songs.indices) {
            val genre = songs[i].genre
            if (genre.isBlank() || genre.equals(Song.UNKNOWN_GENRE, ignoreCase = true)) continue
            val count = (counts[genre] ?: 0) + 1
            counts[genre] = count
            if (count > maxCount) {
                maxCount = count
                maxGenre = genre
            }
        }
        return maxGenre
    }

    companion object {
        private val activeInstances =
            java.util.Collections.newSetFromMap(
                java.util.WeakHashMap<GetLibrarySongsUseCase, Boolean>(),
            )

        fun clearSharedCaches() {
            synchronized(activeInstances) {
                for (instance in activeInstances) {
                    instance.clearCache()
                }
            }
        }

        fun genreKey(song: Song): String = song.genre.trim().ifBlank { Song.UNKNOWN_GENRE }
    }
}
