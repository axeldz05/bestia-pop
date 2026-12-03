package com.bestiapop.android.ui.state

import com.bestiapop.android.data.model.Artist
import com.bestiapop.android.data.model.CatalogCategory
import com.bestiapop.android.data.model.CatalogPlaylist
import com.bestiapop.android.data.model.IdentifySearchFilters
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.network.MetadataFetcher
import com.bestiapop.android.data.network.YouTubeExtractor
import com.bestiapop.android.domain.util.CollectionUtils
import com.bestiapop.android.domain.util.GenreTaxonomy
import com.bestiapop.android.domain.util.IdentifyCatalogQuery
import com.bestiapop.android.domain.util.MetadataSplitter
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.matchKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordinator for online catalog searches, debouncing, draft filtering, and category navigation.
 * Keeps [com.bestiapop.android.ui.MusicPlayerViewModel] lean while preserving UI facade API.
 */
class CatalogSearchCoordinator(
    private val scope: CoroutineScope,
    private val isOnline: () -> Boolean,
    private val onNotifyToast: (String) -> Unit,
    private val onSaveRecentSearch: (String) -> Unit,
    private val onDiscoveredGenres: ((List<String>) -> Unit)? = null,
) {
    private val _state = MutableStateFlow(CatalogSearchUiState())
    val state: StateFlow<CatalogSearchUiState> = _state.asStateFlow()

    private var catalogSearchJob: Job? = null
    private var catalogDebounceJob: Job? = null
    private var catalogSearchMoreJob: Job? = null
    private var catalogSearchGeneration: Long = 0L
    private var deezerTrackOffset: Int = 0

    var lastQuery: String = ""
        private set
    var lastFilters: IdentifySearchFilters = IdentifySearchFilters()
        private set

    fun setCategory(category: CatalogCategory) {
        _state.update { it.copy(category = category) }
        if (!isOnline()) return
        search(lastQuery, lastFilters, saveToRecent = false)
    }

    fun setDraft(query: String) {
        _state.update { current ->
            if (current.searchQueryDraft != query) {
                current.copy(
                    searchQueryDraft = query,
                    isSearching = query.isNotBlank(),
                    tracks = emptyList(),
                    albums = emptyList(),
                    artists = emptyList(),
                    playlists = emptyList(),
                )
            } else {
                current
            }
        }
    }

    fun setFilterArtist(artist: String) {
        _state.update { it.copy(searchFilterArtist = artist) }
    }

    fun setFilterAlbum(album: String) {
        _state.update { it.copy(searchFilterAlbum = album) }
    }

    fun setFilterYear(year: String) {
        _state.update { it.copy(searchFilterYear = year) }
    }

    fun setFilters(filters: IdentifySearchFilters) {
        _state.update { it.withSearchFilters(filters) }
    }

    fun toggleFilters(show: Boolean? = null) {
        _state.update { current ->
            val next = show ?: !current.showSearchFilters
            current.copy(showSearchFilters = next)
        }
    }

    fun clearFilters() {
        _state.update {
            it.copy(
                searchFilterArtist = "",
                searchFilterAlbum = "",
                searchFilterYear = "",
            )
        }
    }

    fun updateTracks(transform: (List<OnlineCatalogTrack>) -> List<OnlineCatalogTrack>) {
        _state.update { it.copy(tracks = transform(it.tracks)) }
    }

    fun searchDebounced(
        query: String = _state.value.searchQueryDraft,
        filters: IdentifySearchFilters = _state.value.searchFilters,
        debounceMs: Long = 450L,
    ) {
        catalogDebounceJob?.cancel()
        val cleanQ = query.trim()
        if (cleanQ.isEmpty()) {
            cancelSearch()
            return
        }
        if (debounceMs <= 0L) {
            search(query = cleanQ, filters = filters, saveToRecent = false)
            return
        }
        catalogDebounceJob =
            scope.launch {
                delay(debounceMs)
                search(query = cleanQ, filters = filters, saveToRecent = false)
            }
    }

    fun cancelSearch(clearResults: Boolean = true) {
        catalogDebounceJob?.cancel()
        catalogSearchJob?.cancel()
        catalogSearchMoreJob?.cancel()
        catalogSearchGeneration++
        deezerTrackOffset = 0
        lastQuery = ""
        _state.update {
            if (clearResults) {
                it.copy(
                    isSearching = false,
                    isLoadingMore = false,
                    canLoadMore = false,
                    tracks = emptyList(),
                    albums = emptyList(),
                    artists = emptyList(),
                    playlists = emptyList(),
                )
            } else {
                it.copy(
                    isSearching = false,
                    isLoadingMore = false,
                )
            }
        }
    }

    fun submitSearch(
        query: String = _state.value.searchQueryDraft,
        filters: IdentifySearchFilters = _state.value.searchFilters,
    ) {
        search(query = query, filters = filters, saveToRecent = true)
    }

    fun recordDraftToRecent() {
        val cleanQ = _state.value.searchQueryDraft.trim()
        if (cleanQ.isNotBlank()) {
            onSaveRecentSearch(cleanQ)
        }
    }

    fun search(
        query: String = _state.value.searchQueryDraft,
        filters: IdentifySearchFilters = _state.value.searchFilters,
        saveToRecent: Boolean = false,
    ) {
        catalogDebounceJob?.cancel()
        catalogSearchMoreJob?.cancel()
        lastQuery = query
        lastFilters = filters
        val cleanQ = query.trim()
        if (saveToRecent && cleanQ.isNotBlank()) {
            onSaveRecentSearch(cleanQ)
        }
        val normalizedFilters = filters.normalized()
        val effectiveQuery = IdentifyCatalogQuery.build(cleanQ, normalizedFilters)
        val generation = ++catalogSearchGeneration
        deezerTrackOffset = 0
        val category = _state.value.category
        catalogSearchJob?.cancel()
        catalogSearchJob =
            scope.launch {
                _state.update {
                    it.copy(
                        isSearching = true,
                        canLoadMore = true,
                        isLoadingMore = false,
                        tracks = emptyList(),
                        albums = emptyList(),
                        artists = emptyList(),
                        playlists = emptyList(),
                    )
                }
                when (category) {
                    CatalogCategory.SONGS -> {
                        if (effectiveQuery.isEmpty() && !normalizedFilters.hasAny) {
                            val tracks = MetadataFetcher.getFeaturedDemoCatalog()
                            updateIfCurrent(generation) {
                                it.copy(
                                    tracks = tracks,
                                    albums = emptyList(),
                                    artists = emptyList(),
                                    playlists = emptyList(),
                                    canLoadMore = tracks.isNotEmpty(),
                                )
                            }
                        } else {
                            coroutineScope {
                                launch {
                                    val rawArtists = MetadataFetcher.searchArtists(cleanQ)
                                    if (rawArtists.isNotEmpty()) {
                                        updateIfCurrent(generation) { current ->
                                            current.copy(
                                                artists = MetadataSplitter.deduplicateArtists(current.artists + rawArtists),
                                            )
                                        }
                                    }
                                }
                                launch {
                                    val albumQuery = if (effectiveQuery.isNotEmpty()) effectiveQuery else cleanQ
                                    val albums = MetadataFetcher.searchAlbums(albumQuery).distinctBy { it.id }
                                    if (albums.isNotEmpty()) {
                                        val normCleanQ = TrackMatchKeys.normalize(cleanQ)
                                        val queryTokens = normCleanQ.split(' ').filter { it.isNotEmpty() }
                                        updateIfCurrent(generation) { current ->
                                            val extraArtists =
                                                albums
                                                    .map { it.artist }
                                                    .filter { name ->
                                                        name.isNotBlank() &&
                                                            !name.equals("Artista", ignoreCase = true) &&
                                                            (
                                                                normCleanQ.isEmpty() ||
                                                                    TrackMatchKeys.matchesQuery(name, normCleanQ, queryTokens)
                                                            )
                                                    }.take(6)
                                                    .map { Artist(name = it, songCount = 0, albumCount = 0) }
                                            current.copy(
                                                albums = albums,
                                                artists = MetadataSplitter.deduplicateArtists(current.artists + extraArtists),
                                            )
                                        }
                                    }
                                }
                                launch {
                                    val playlistQuery = if (cleanQ.isNotEmpty()) cleanQ else effectiveQuery
                                    val playlists = searchOnlinePlaylists(playlistQuery)
                                    if (playlists.isNotEmpty()) {
                                        updateIfCurrent(generation) { current ->
                                            current.copy(playlists = playlists)
                                        }
                                    }
                                }
                                launch {
                                    val rawTracks = MetadataFetcher.searchOnlineCatalog(effectiveQuery)
                                    val seenIds = HashSet<String>(rawTracks.size * 2)
                                    val seenKeys = HashSet<String>(rawTracks.size * 2)
                                    val uniqueTracks =
                                        rawTracks.filter { track ->
                                            if (!seenIds.add(track.id)) return@filter false
                                            val key = track.identity.matchKey()
                                            key.isBlank() || seenKeys.add(key)
                                        }
                                    val deezerHits = rawTracks.count { it.provider.equals("Deezer", ignoreCase = true) }
                                    val normCleanQ = TrackMatchKeys.normalize(cleanQ)
                                    val queryTokens = normCleanQ.split(' ').filter { it.isNotEmpty() }
                                    updateIfCurrent(generation) { current ->
                                        deezerTrackOffset = deezerHits
                                        val extraArtists =
                                            uniqueTracks
                                                .map { it.artist }
                                                .filter { name ->
                                                    name.isNotBlank() &&
                                                        !name.equals("Artista", ignoreCase = true) &&
                                                        (normCleanQ.isEmpty() || TrackMatchKeys.matchesQuery(name, normCleanQ, queryTokens))
                                                }.take(6)
                                                .map { Artist(name = it, songCount = 0, albumCount = 0) }
                                        current.copy(
                                            tracks = uniqueTracks,
                                            artists = MetadataSplitter.deduplicateArtists(current.artists + extraArtists),
                                            canLoadMore = uniqueTracks.isNotEmpty(),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    CatalogCategory.ALBUMS -> {
                        val albumQuery = if (effectiveQuery.isNotEmpty()) effectiveQuery else cleanQ
                        val results = MetadataFetcher.searchAlbums(albumQuery).distinctBy { it.id }
                        updateIfCurrent(generation) { it.copy(albums = results, canLoadMore = results.isNotEmpty()) }
                    }

                    CatalogCategory.PLAYLISTS -> {
                        val playlistQuery = if (cleanQ.isNotEmpty()) cleanQ else effectiveQuery
                        val results = searchOnlinePlaylists(playlistQuery)
                        updateIfCurrent(generation) { it.copy(playlists = results, canLoadMore = results.isNotEmpty()) }
                    }

                    CatalogCategory.GENRES -> {
                        val genres = MetadataFetcher.listGenres()
                        val results =
                            if (cleanQ.isEmpty()) {
                                genres
                            } else {
                                genres.filter {
                                    TrackMatchKeys.containsNormalized(it.name, cleanQ) ||
                                        GenreTaxonomy.matchesGenre(it.name, cleanQ)
                                }
                            }
                        updateIfCurrent(generation) { it.copy(genres = results) }
                        if (genres.isNotEmpty()) {
                            onDiscoveredGenres?.invoke(genres.map { it.name })
                        }
                    }

                    CatalogCategory.CHARTS -> {
                        val results = MetadataFetcher.fetchChartTracks()
                        updateIfCurrent(generation) { it.copy(tracks = results) }
                    }
                }
                updateIfCurrent(generation) { it.copy(isSearching = false) }
                if (_state.value.currentResultsAreEmpty() && !isOnline()) {
                    onNotifyToast("Sin conexión: no se pudo buscar en el catálogo")
                }
            }
    }

    fun searchMore() {
        val current = _state.value
        if (current.isSearching || current.isLoadingMore || !current.canLoadMore) return
        if (!isOnline()) {
            onNotifyToast("Sin conexión: no se pudo buscar más resultados")
            return
        }
        val cleanQ = lastQuery.trim()
        val normalizedFilters = lastFilters.normalized()
        val effectiveQuery = IdentifyCatalogQuery.build(cleanQ, normalizedFilters)
        if (effectiveQuery.isBlank() && cleanQ.isBlank()) return

        val category = current.category
        val generation = catalogSearchGeneration
        catalogSearchMoreJob?.cancel()
        catalogSearchMoreJob =
            scope.launch {
                _state.update { it.copy(isLoadingMore = true) }
                when (category) {
                    CatalogCategory.SONGS -> {
                        val existingTracks = _state.value.tracks
                        val existingIds = existingTracks.mapTo(HashSet(existingTracks.size * 2)) { it.id }
                        val existingKeys = existingTracks.mapTo(HashSet(existingTracks.size * 2)) { it.identity.matchKey() }
                        val newTracks = mutableListOf<OnlineCatalogTrack>()

                        fun appendDeduplicated(source: Iterable<OnlineCatalogTrack>) {
                            for (track in source) {
                                val key = track.identity.matchKey()
                                if (key.isNotBlank() && track.id !in existingIds && existingKeys.add(key)) {
                                    existingIds.add(track.id)
                                    newTracks.add(track)
                                }
                            }
                        }

                        // 1. Next page from Deezer (only when Deezer produced results on prior page)
                        if (deezerTrackOffset > 0) {
                            val nextPage =
                                MetadataFetcher.searchOnlineCatalog(
                                    effectiveQuery,
                                    limit = 25,
                                    index = deezerTrackOffset,
                                )
                            deezerTrackOffset += nextPage.size
                            appendDeduplicated(nextPage)
                        }

                        // 2. Also search YouTube and iTunes for deep search if Deezer provided few or none
                        if (newTracks.size < 10) {
                            val ytTracks =
                                com.bestiapop.android.data.network.YouTubeExtractor
                                    .searchYouTube(effectiveQuery)
                            appendDeduplicated(ytTracks)

                            val itunesTracks = MetadataFetcher.searchItunesSongs(effectiveQuery, limit = 20)
                            appendDeduplicated(itunesTracks)
                        }

                        updateIfCurrent(generation) { s ->
                            s.copy(
                                tracks = s.tracks + newTracks,
                                isLoadingMore = false,
                                canLoadMore = newTracks.isNotEmpty(),
                            )
                        }
                    }

                    CatalogCategory.ALBUMS -> {
                        val albumQuery = if (effectiveQuery.isNotEmpty()) effectiveQuery else cleanQ
                        val existingAlbums = _state.value.albums
                        val existingIds = existingAlbums.mapTo(HashSet(existingAlbums.size * 2)) { it.id }
                        val existingKeys = existingAlbums.mapTo(HashSet(existingAlbums.size * 2)) { it.matchKey() }
                        val nextAlbums = MetadataFetcher.searchAlbums(albumQuery, limit = 15, index = existingAlbums.size)
                        val newAlbums =
                            nextAlbums.filter { album ->
                                album.id !in existingIds && existingKeys.add(album.matchKey()) && existingIds.add(album.id)
                            }
                        updateIfCurrent(generation) { s ->
                            s.copy(
                                albums = s.albums + newAlbums,
                                isLoadingMore = false,
                                canLoadMore = newAlbums.isNotEmpty(),
                            )
                        }
                    }

                    CatalogCategory.PLAYLISTS -> {
                        val playlistQuery = if (effectiveQuery.isNotEmpty()) effectiveQuery else cleanQ
                        val existingPlaylists = _state.value.playlists
                        val existingIds = existingPlaylists.map { it.id }.toMutableSet()
                        val nextPage = MetadataFetcher.searchPlaylists(playlistQuery, limit = 15, index = existingPlaylists.size)
                        val newPlaylists = nextPage.filter { existingIds.add(it.id) }
                        updateIfCurrent(generation) { s ->
                            s.copy(
                                playlists = s.playlists + newPlaylists,
                                isLoadingMore = false,
                                canLoadMore = newPlaylists.isNotEmpty(),
                            )
                        }
                    }

                    else -> {
                        updateIfCurrent(generation) { it.copy(isLoadingMore = false, canLoadMore = false) }
                    }
                }
            }
    }

    private inline fun updateIfCurrent(
        generation: Long,
        crossinline transform: (CatalogSearchUiState) -> CatalogSearchUiState,
    ) {
        if (generation == catalogSearchGeneration) {
            _state.update { transform(it) }
        }
    }

    private suspend fun searchOnlinePlaylists(query: String): List<CatalogPlaylist> =
        coroutineScope {
            val cleanQ = query.trim()
            if (cleanQ.isEmpty()) return@coroutineScope emptyList()
            val deezerDeferred = async { MetadataFetcher.searchPlaylists(cleanQ) }
            val ytDeferred = async { YouTubeExtractor.searchYouTubePlaylists(cleanQ) }
            val deezer = deezerDeferred.await()
            val yt = ytDeferred.await()

            val interleaved = CollectionUtils.interleaveEquitable(yt, deezer, limit = yt.size + deezer.size)
            val seen = mutableSetOf<String>()
            interleaved.filter { seen.add(it.id) }
        }
}
