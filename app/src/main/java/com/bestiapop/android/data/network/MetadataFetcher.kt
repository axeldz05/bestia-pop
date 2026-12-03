package com.bestiapop.android.data.network

import com.bestiapop.android.data.model.Artist
import com.bestiapop.android.data.model.ArtistDiscography
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.CatalogGenre
import com.bestiapop.android.data.model.CatalogPlaylist
import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.model.mergePreferring
import com.bestiapop.android.data.model.toCatalogTrack
import com.bestiapop.android.data.model.youtubeSearchQuery
import com.bestiapop.android.data.util.encodeAlbumTrack
import com.bestiapop.android.domain.repository.LyricsLookupResult
import com.bestiapop.android.domain.util.IdentifyQueryVariants
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.LyricCandidateMatcher
import com.bestiapop.android.domain.util.MetadataSplitter
import com.bestiapop.android.domain.util.NaturalTextOrder
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.boundedLruMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class DeezerArtistHit(
    val id: Long,
    val pictureUrl: String?,
    val name: String? = null,
)

internal data class MetadataFetcherEndpoints(
    val deezerBaseUrl: String = "https://api.deezer.com",
    val itunesBaseUrl: String = "https://itunes.apple.com",
    val lyricsBaseUrl: String = "https://lrclib.net",
)

object MetadataFetcher {
    private val AUDIO_EXTENSIONS_REGEX = Regex("\\.(mp3|flac|m4a|wav|ogg|aac)$", RegexOption.IGNORE_CASE)
    private val NON_ALPHANUMERIC_REGEX = Regex("[^\\p{L}\\p{Nd}]+")
    private val PLAYLIST_NEXT_INDEX_REGEX = Regex("[?&]index=(\\d+)")
    private const val EMPTY_SEARCH_CACHE_TTL_MS = 60_000L
    private const val ONLINE_CATALOG_CACHE_TTL_MS = 15 * 60_000L

    private val defaultClient =
        HttpClients.api
            .newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()

    @Volatile
    private var client: OkHttpClient = defaultClient

    @Volatile
    private var endpoints = MetadataFetcherEndpoints()

    internal fun configureForTest(
        http: OkHttpClient,
        endpoints: MetadataFetcherEndpoints,
    ) {
        client = http
        this.endpoints = endpoints
    }

    internal fun resetTestOverrides() {
        client = defaultClient
        endpoints = MetadataFetcherEndpoints()
        clearCaches()
    }

    private fun endpoint(
        baseUrl: String,
        pathAndQuery: String,
    ): String = "${baseUrl.trimEnd('/')}/${pathAndQuery.trimStart('/')}"

    private fun cleanString(raw: String): String =
        raw
            .replace(AUDIO_EXTENSIONS_REGEX, "")
            .replace("_", " ")
            .trim()

    private fun cleanArtist(artist: String): String = if (artist.equals("Unknown Artist", ignoreCase = true)) "" else cleanString(artist)

    private fun buildQueryText(
        artist: String,
        titleOrAlbum: String,
    ): String? {
        val cleanTitle = cleanString(titleOrAlbum)
        val cleanArtist = cleanArtist(artist)
        val queryText = if (cleanArtist.isNotEmpty()) "$cleanArtist $cleanTitle" else cleanTitle
        return queryText.ifEmpty { null }
    }

    private fun encodeQuery(queryText: String): String = URLEncoder.encode(queryText, StandardCharsets.UTF_8.name())

    private fun deezerAlbumTrackNumber(obj: JSONObject): Int =
        encodeAlbumTrack(obj.optInt("track_position", 0), obj.optInt("disk_number", 0))

    // --- L1: artwork / JSON primitives (kept accessible) ---

    fun normalizeItunesArtwork(
        artworkUrl100: String?,
        dimension: Int = 400,
    ): String? {
        if (artworkUrl100.isNullOrBlank()) return null
        return artworkUrl100.replace("100x100bb", "${dimension}x${dimension}bb")
    }

    fun pickCoverUrl(
        coverXl: String?,
        coverBig: String?,
    ): String? = coverXl?.ifBlank { null } ?: coverBig?.ifBlank { null }

    fun pickTrackCoverUrl(
        coverMedium: String?,
        coverBig: String?,
        coverXl: String?,
    ): String? =
        coverMedium?.ifBlank { null }
            ?: coverBig?.ifBlank { null }
            ?: coverXl?.ifBlank { null }

    suspend fun getJson(
        url: String,
        userAgent: String = "BestiaPop/1.0",
    ): JSONObject? {
        var attempts = 0
        while (attempts < 3) {
            currentCoroutineContext().ensureActive()
            attempts++
            try {
                val request =
                    Request
                        .Builder()
                        .url(url)
                        .header("User-Agent", userAgent)
                        .build()
                val (statusCode, bodyString, retryAfterSec) =
                    client.newCall(request).useCancellable { response ->
                        val retrySec = response.header("Retry-After")?.toLongOrNull()
                        Triple(response.code, if (response.isSuccessful) response.body?.string() else null, retrySec)
                    }
                if (statusCode == 429 && attempts < 3) {
                    val waitMs = (retryAfterSec?.times(1000L) ?: 500L).coerceIn(250L, 1500L)
                    delay(waitMs)
                    continue
                }
                if (bodyString == null) return null
                return JSONObject(bodyString)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is java.net.UnknownHostException) {
                    // Host cannot be resolved / offline; fail fast without sleeping or retrying
                    return null
                }
                if (attempts >= 3) {
                    e.printStackTrace()
                    return null
                }
            }
        }
        return null
    }

    private fun JSONObject.toDeezerTrackIdentity(
        requireTitleArtist: Boolean = false,
        defaultTitle: String = "Canción",
        defaultArtist: String = "Artista",
        defaultAlbum: String = "Álbum",
        defaultDurationSec: Long = 180L,
    ): TrackIdentity? {
        val rawTitle = optString("title")
        val title =
            rawTitle.ifBlank {
                if (requireTitleArtist) return null else defaultTitle
            }
        val artistName =
            optJSONObject("artist")?.optString("name")?.ifBlank { null }
                ?: if (requireTitleArtist) return null else defaultArtist
        val albumObj = optJSONObject("album")
        val albumTitle =
            albumObj?.optString("title")?.ifBlank { null }
                ?: if (requireTitleArtist) "" else defaultAlbum
        val cover =
            pickTrackCoverUrl(
                albumObj?.optString("cover_medium"),
                albumObj?.optString("cover_big"),
                albumObj?.optString("cover_xl"),
            )
        val durationSec = optLong("duration", defaultDurationSec)
        return TrackIdentity(
            title = title,
            artist = artistName,
            album = albumTitle,
            artworkUri = cover,
            durationMs = if (durationSec > 0L) durationSec * 1000L else 0L,
            trackNumber = deezerAlbumTrackNumber(this),
        )
    }

    private fun JSONObject.toItunesTrackIdentity(
        defaultTitle: String = "Canción",
        defaultArtist: String = "Artista",
        defaultAlbum: String = "Álbum",
    ): TrackIdentity =
        TrackIdentity(
            title = optString("trackName", defaultTitle),
            artist = optString("artistName", defaultArtist),
            album = optString("collectionName", defaultAlbum),
            artworkUri = normalizeItunesArtwork(optString("artworkUrl100"), dimension = 300),
            durationMs = optLong("trackTimeMillis", 180000L),
            trackNumber = encodeAlbumTrack(optInt("trackNumber", 0), optInt("discNumber", 0)),
        )

    fun parseDeezerTrackArray(data: JSONArray?): List<TrackIdentity> {
        if (data == null || data.length() == 0) return emptyList()
        val out = ArrayList<TrackIdentity>(data.length())
        for (i in 0 until data.length()) {
            data
                .getJSONObject(i)
                .toDeezerTrackIdentity(
                    requireTitleArtist = true,
                    defaultDurationSec = 0L,
                )?.let { out.add(it) }
        }
        return out
    }

    // --- L2: compressed parsers / search helpers ---

    fun parseDeezerSearchTracks(
        data: JSONArray?,
        provider: String = "Deezer/YouTube",
    ): List<OnlineCatalogTrack> {
        if (data == null || data.length() == 0) return emptyList()
        val tracks = ArrayList<OnlineCatalogTrack>(data.length())
        val seenIds = HashSet<String>(data.length())
        for (i in 0 until data.length()) {
            val obj = data.getJSONObject(i)
            val identity = obj.toDeezerTrackIdentity() ?: continue
            val id = obj.optString("id").ifBlank { "${identity.youtubeSearchQuery()}#$i" }
            if (!seenIds.add(id)) continue
            tracks.add(
                OnlineCatalogTrack(
                    identity = identity,
                    id = id,
                    audioUrl = identity.youtubeSearchQuery(),
                    provider = provider,
                    year = parseReleaseYear(obj.optJSONObject("album")?.optString("release_date")),
                ),
            )
        }
        return tracks
    }

    fun parseItunesSongResults(
        results: JSONArray?,
        provider: String = "iTunes/YouTube",
        limit: Int = Int.MAX_VALUE,
        defaultTitle: String = "Canción",
        defaultArtist: String = "Artista",
        defaultAlbum: String = "Álbum",
    ): List<OnlineCatalogTrack> {
        if (results == null || results.length() == 0 || limit <= 0) return emptyList()
        val tracks = ArrayList<OnlineCatalogTrack>(minOf(limit, results.length()))
        val seenIds = HashSet<String>(minOf(limit, results.length()))
        for (i in 0 until results.length()) {
            if (tracks.size >= limit) break
            val obj = results.getJSONObject(i)
            val identity = obj.toItunesTrackIdentity(defaultTitle, defaultArtist, defaultAlbum)
            val id =
                obj.optString("trackId").ifBlank {
                    "${identity.youtubeSearchQuery()}#${obj.optString("collectionId", "$i")}"
                }
            if (!seenIds.add(id)) continue
            tracks.add(
                OnlineCatalogTrack(
                    identity = identity,
                    id = id,
                    audioUrl = identity.youtubeSearchQuery(),
                    provider = provider,
                    year = parseReleaseYear(obj.optString("releaseDate")),
                ),
            )
        }
        return tracks
    }

    fun toCatalogCandidate(track: OnlineCatalogTrack): CatalogTrackCandidate =
        CatalogTrackCandidate(identity = track.identity, candidates = listOf(track))

    fun parseDeezerAlbums(
        data: JSONArray?,
        defaultArtist: String? = null,
    ): List<CatalogAlbum> {
        if (data == null || data.length() == 0) return emptyList()
        val albums = ArrayList<CatalogAlbum>(data.length())
        val seenIds = HashSet<String>(data.length())
        for (i in 0 until data.length()) {
            val obj = data.getJSONObject(i)
            val id = obj.optLong("id").toString()
            if (!seenIds.add(id)) continue
            val title = obj.optString("title", "").trim().ifEmpty { obj.optString("name", "Álbum") }
            val artistObj = obj.optJSONObject("artist")
            val artistFromJson = artistObj?.optString("name", "")?.trim()?.takeIf { it.isNotEmpty() }
            val artist = artistFromJson ?: defaultArtist?.ifBlank { null } ?: "Artista"
            val recordType = obj.optString("record_type", "").lowercase().trim()
            val releaseDate = obj.optString("release_date", "")
            val year = releaseDate.take(4).takeIf { it.length == 4 } ?: ""
            albums.add(
                CatalogAlbum(
                    id = id,
                    title = title,
                    artist = artist,
                    coverUrl = pickTrackCoverUrl(null, obj.optString("cover_big"), obj.optString("cover_xl")),
                    trackCount = obj.optInt("nb_tracks", 0),
                    releaseYear = year,
                    recordType = recordType,
                ),
            )
        }
        return albums
    }

    fun parseItunesAlbums(
        results: JSONArray?,
        limit: Int = Int.MAX_VALUE,
    ): List<CatalogAlbum> {
        if (results == null || results.length() == 0 || limit <= 0) return emptyList()
        val albums = ArrayList<CatalogAlbum>(minOf(limit, results.length()))
        val seenIds = HashSet<String>(minOf(limit, results.length()))
        for (i in 0 until results.length()) {
            if (albums.size >= limit) break
            val obj = results.getJSONObject(i)
            val id = obj.optLong("collectionId").toString()
            if (!seenIds.add(id)) continue
            val releaseDate = obj.optString("releaseDate", "")
            val year = releaseDate.take(4).takeIf { it.length == 4 } ?: ""
            albums.add(
                CatalogAlbum(
                    id = id,
                    title = obj.optString("collectionName", "Álbum"),
                    artist = obj.optString("artistName", "Artista"),
                    coverUrl = normalizeItunesArtwork(obj.optString("artworkUrl100")),
                    trackCount = obj.optInt("trackCount", 0),
                    releaseYear = year,
                    recordType = "album",
                ),
            )
        }
        return albums
    }

    private data class CachedOptionalTrack(
        val identity: TrackIdentity?,
    )

    private data class CachedArtistHit(
        val hit: DeezerArtistHit?,
    )

    internal data class ArtistPhotoLookup(
        val confirmedByServer: Boolean,
        val url: String?,
    )

    private data class TimedCatalogTracks(
        val tracks: List<OnlineCatalogTrack>,
        val cachedAtMs: Long = System.currentTimeMillis(),
    )

    private val deezerArtistCache = boundedLruMap<String, CachedArtistHit>(500)
    private val onlineCatalogCache = boundedLruMap<String, TimedCatalogTracks>(500)
    private val emptyCatalogCache = boundedLruMap<String, Long>(250)
    private val albumSearchCache = boundedLruMap<String, List<CatalogAlbum>>(200)
    private val artistSearchCache = boundedLruMap<String, List<Artist>>(200)
    private val playlistSearchCache = boundedLruMap<String, List<CatalogPlaylist>>(200)
    private val albumTracksCache = boundedLruMap<String, List<CatalogTrackCandidate>>(200)
    private val playlistTracksCache = boundedLruMap<String, List<CatalogTrackCandidate>>(100)
    private val artistDiscographyCache = boundedLruMap<String, ArtistDiscography>(100)
    private val fullTrackMetadataCache = boundedLruMap<String, CachedOptionalTrack>(200)
    private val albumArtCache = boundedLruMap<String, String>(200)
    private val inFlightArtistDiscographies = java.util.concurrent.ConcurrentHashMap<String, Deferred<ArtistDiscography>>()
    private val singleFlightScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun getCachedAlbumTrackCandidates(
        albumId: String = "",
        albumTitle: String = "",
        artistName: String = "",
    ): List<CatalogTrackCandidate>? {
        val idKey = if (albumId.isNotBlank()) "id:$albumId" else null
        val cleanArtist = cleanArtist(artistName)
        val cleanAlbum = albumTitle.trim()
        val nameKey =
            if (cleanArtist.isNotBlank() && cleanAlbum.isNotBlank()) {
                "name:${cleanArtist.lowercase()}|${cleanAlbum.lowercase()}"
            } else {
                null
            }
        return idKey?.let { albumTracksCache[it] } ?: nameKey?.let { albumTracksCache[it] }
    }

    fun getCachedPlaylistTrackCandidates(playlistId: String): List<CatalogTrackCandidate>? {
        val cleanId =
            playlistId
                .removePrefix("VL")
                .substringAfter("list=")
                .substringBefore("&")
                .trim()
        if (cleanId.isBlank()) return null
        return playlistTracksCache["playlist:$cleanId"]
    }

    fun getCachedArtistDiscography(
        artistName: String,
        deezerArtistId: Long? = null,
    ): ArtistDiscography? {
        val cleanArtist = cleanArtist(artistName)
        if (cleanArtist.isEmpty()) return null
        val nameKey = "name:${cleanArtist.lowercase()}"
        val idKey = if (deezerArtistId != null && deezerArtistId > 0L) "id:$deezerArtistId" else null
        return idKey?.let { artistDiscographyCache[it] } ?: artistDiscographyCache[nameKey]
    }

    fun clearCaches() {
        deezerArtistCache.clear()
        onlineCatalogCache.clear()
        emptyCatalogCache.clear()
        albumSearchCache.clear()
        artistSearchCache.clear()
        playlistSearchCache.clear()
        albumTracksCache.clear()
        playlistTracksCache.clear()
        artistDiscographyCache.clear()
        fullTrackMetadataCache.clear()
        albumArtCache.clear()
        inFlightArtistDiscographies.values.forEach { it.cancel() }
        inFlightArtistDiscographies.clear()
    }

    internal fun setCachedAlbumTracksForTest(
        key: String,
        candidates: List<CatalogTrackCandidate>,
    ) {
        albumTracksCache[key] = candidates
    }

    internal fun setCachedPlaylistTracksForTest(
        key: String,
        candidates: List<CatalogTrackCandidate>,
    ) {
        playlistTracksCache[key] = candidates
    }

    /** Deezer artist search hit (id + picture). Shared by photo URL and artist-id resolve. */
    suspend fun searchDeezerArtist(name: String): DeezerArtistHit? = searchDeezerArtistDetailed(name).second

    private suspend fun searchDeezerArtistDetailed(name: String): Pair<Boolean, DeezerArtistHit?> {
        val cleanArtistName = cleanArtist(name)
        if (cleanArtistName.isEmpty()) return true to null
        val cacheKey = cleanArtistName.lowercase()
        deezerArtistCache[cacheKey]?.let { return true to it.hit }

        val url =
            endpoint(
                endpoints.deezerBaseUrl,
                "search/artist?q=${encodeQuery(cleanArtistName)}&limit=10",
            )
        val json = getJson(url) ?: return false to null
        val data = json.optJSONArray("data") ?: return true to null
        val hit = if (data.length() == 0) null else selectBestArtistHit(data, cleanArtistName)
        deezerArtistCache[cacheKey] = CachedArtistHit(hit)
        return true to hit
    }

    internal fun selectBestArtistHit(
        data: JSONArray,
        queryName: String,
    ): DeezerArtistHit? {
        val cleanQuery = cleanArtist(queryName).trim()
        var bestHit: DeezerArtistHit? = null
        var bestScore = Double.NEGATIVE_INFINITY

        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val id = item.optLong("id", 0L)
            if (id <= 0L) continue
            val candidateName = item.optString("name", "").trim()
            if (candidateName.isEmpty()) continue

            val cleanCand = cleanArtist(candidateName).trim()
            val nbFan = item.optInt("nb_fan", 0)
            val nbAlbum = item.optInt("nb_album", 0)

            val isExact = cleanCand.equals(cleanQuery, ignoreCase = true)
            val isExactCase = candidateName == queryName.trim()

            var score = 0.0
            if (isExact) {
                score += 1000.0
                if (isExactCase) score += 50.0
            } else if (cleanCand.startsWith(cleanQuery, ignoreCase = true) || cleanQuery.startsWith(cleanCand, ignoreCase = true)) {
                score += 200.0
            } else {
                val transQuery = NaturalTextOrder.transliterateToLatin(cleanQuery)
                val transCand = NaturalTextOrder.transliterateToLatin(cleanCand)
                if (transQuery.isNotBlank() && transCand.isNotBlank() && transQuery.equals(transCand, ignoreCase = true)) {
                    score += 500.0
                }
            }

            score += maxOf(0.0, 50.0 - (i * 5.0))
            score += kotlin.math.ln((nbFan + 1).toDouble()) * 20.0
            score += minOf(nbAlbum, 100) * 2.0

            if (score > bestScore) {
                bestScore = score
                bestHit =
                    DeezerArtistHit(
                        id = id,
                        pictureUrl = pickCoverUrl(item.optString("picture_xl"), item.optString("picture_big")),
                        name = candidateName.takeIf { it.isNotBlank() },
                    )
            }
        }
        return bestHit
    }

    private suspend fun searchDeezerTrack(queryText: String): TrackIdentity? {
        val url =
            endpoint(
                endpoints.deezerBaseUrl,
                "search?q=${encodeQuery(queryText)}&limit=1",
            )
        val json = getJson(url) ?: return null
        return parseDeezerTrackArray(json.optJSONArray("data")).firstOrNull()
    }

    private suspend fun searchItunesSong(queryText: String): TrackIdentity? {
        val url =
            endpoint(
                endpoints.itunesBaseUrl,
                "search?term=${encodeQuery(queryText)}&entity=song&limit=1",
            )
        val json = getJson(url) ?: return null
        val track =
            parseItunesSongResults(
                json.optJSONArray("results"),
                limit = 1,
                defaultTitle = "",
                defaultArtist = "",
                defaultAlbum = "",
            ).firstOrNull() ?: return null
        if (track.title.isBlank()) return null
        return track.identity
    }

    private suspend fun searchDeezerAlbumArt(queryText: String): String? {
        val url =
            endpoint(
                endpoints.deezerBaseUrl,
                "search/album?q=${encodeQuery(queryText)}&limit=1",
            )
        val json = getJson(url) ?: return null
        val data = json.optJSONArray("data") ?: return null
        if (data.length() == 0) return null
        val item = data.getJSONObject(0)
        return pickTrackCoverUrl(null, item.optString("cover_big"), item.optString("cover_xl"))
    }

    suspend fun getFeaturedDemoCatalog(): List<OnlineCatalogTrack> =
        withContext(Dispatchers.IO) {
            val tracks = searchOnlineCatalog("rock hits")
            if (tracks.isNotEmpty()) {
                return@withContext tracks
            }
            return@withContext searchOnlineCatalog("top songs")
        }

    fun parseCatalogGenres(data: JSONArray?): List<CatalogGenre> {
        if (data == null || data.length() == 0) return emptyList()
        val genres = ArrayList<CatalogGenre>(data.length())
        for (i in 0 until data.length()) {
            val obj = data.getJSONObject(i)
            val id = obj.optLong("id", -1L)
            // Deezer id 0 is the synthetic "All" row — skip.
            if (id <= 0L) continue
            val name = obj.optString("name").trim()
            if (name.isEmpty()) continue
            genres.add(
                CatalogGenre(
                    id = id,
                    name = name,
                    pictureUrl =
                        pickCoverUrl(
                            obj.optString("picture_xl"),
                            obj.optString("picture_big").ifBlank { obj.optString("picture_medium") },
                        ),
                ),
            )
        }
        return genres
    }

    /** Deezer genre browse list (`GET /genre`). */
    suspend fun listGenres(): List<CatalogGenre> =
        withContext(Dispatchers.IO) {
            try {
                val json =
                    getJson(
                        endpoint(endpoints.deezerBaseUrl, "genre"),
                        userAgent = "Mozilla/5.0",
                    )
                return@withContext parseCatalogGenres(json?.optJSONArray("data"))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
                emptyList()
            }
        }

    /** Global Deezer chart tracks (`GET /chart/0/tracks`). */
    suspend fun fetchChartTracks(limit: Int = 25): List<OnlineCatalogTrack> =
        withContext(Dispatchers.IO) {
            fetchDeezerChartTracks(chartId = 0L, limit = limit)
        }

    /** Global Deezer chart albums (`GET /chart/0/albums`). */
    suspend fun fetchChartAlbums(limit: Int = 20): List<CatalogAlbum> =
        withContext(Dispatchers.IO) {
            try {
                val url =
                    endpoint(
                        endpoints.deezerBaseUrl,
                        "chart/0/albums?limit=$limit",
                    )
                val data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
                parseDeezerAlbums(data)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
                emptyList()
            }
        }

    /**
     * Tracks for a Deezer genre: chart-by-genre first, then `search?q=genre:"Name"`.
     * Reuses [parseDeezerSearchTracks] — same download path as song search.
     */
    suspend fun searchTracksByGenre(
        genreId: Long,
        genreName: String,
        limit: Int = 25,
    ): List<OnlineCatalogTrack> =
        withContext(Dispatchers.IO) {
            if (genreId > 0L) {
                val chartTracks = fetchDeezerChartTracks(chartId = genreId, limit = limit)
                if (chartTracks.isNotEmpty()) return@withContext chartTracks
            }
            val cleanName = genreName.trim()
            if (cleanName.isEmpty() || limit <= 0) return@withContext emptyList()
            try {
                val q = "genre:\"$cleanName\""
                val url =
                    endpoint(
                        endpoints.deezerBaseUrl,
                        "search?q=${encodeQuery(q)}&limit=$limit",
                    )
                return@withContext parseDeezerSearchTracks(
                    getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data"),
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
                emptyList()
            }
        }

    private suspend fun fetchDeezerChartTracks(
        chartId: Long,
        limit: Int,
    ): List<OnlineCatalogTrack> {
        if (limit <= 0) return emptyList()
        return try {
            val url =
                endpoint(
                    endpoints.deezerBaseUrl,
                    "chart/$chartId/tracks?limit=$limit",
                )
            parseDeezerSearchTracks(
                getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data"),
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            e.printStackTrace()
            emptyList()
        }
    }

    suspend fun searchOnlineCatalog(
        query: String,
        limit: Int = 25,
        index: Int = 0,
    ): List<OnlineCatalogTrack> =
        withContext(Dispatchers.IO) {
            val cleanQ = query.trim()
            if (cleanQ.isEmpty()) {
                return@withContext if (index > 0) emptyList() else getFeaturedDemoCatalog()
            }
            val pageLimit = limit.coerceIn(1, 100)
            val pageIndex = index.coerceAtLeast(0)
            val cacheKey = "${cleanQ.lowercase()}|$pageLimit|$pageIndex"
            onlineCatalogCache[cacheKey]?.let { entry ->
                if (System.currentTimeMillis() - entry.cachedAtMs < ONLINE_CATALOG_CACHE_TTL_MS) {
                    return@withContext entry.tracks
                }
                onlineCatalogCache.remove(cacheKey)
            }
            emptyCatalogCache[cacheKey]?.let { cachedAt ->
                if (System.currentTimeMillis() - cachedAt < EMPTY_SEARCH_CACHE_TTL_MS) {
                    return@withContext emptyList()
                }
                emptyCatalogCache.remove(cacheKey)
            }

            // 1. Deezer Song Search API
            val deezerUrl =
                endpoint(
                    endpoints.deezerBaseUrl,
                    "search?q=${encodeQuery(cleanQ)}&limit=$pageLimit&index=$pageIndex",
                )
            val deezerJson = getJson(deezerUrl, userAgent = "Mozilla/5.0")
            val deezerTracks = parseDeezerSearchTracks(deezerJson?.optJSONArray("data"))
            if (deezerTracks.isNotEmpty()) {
                onlineCatalogCache[cacheKey] = TimedCatalogTracks(deezerTracks)
                return@withContext deezerTracks
            }

            // 2. Fallback to iTunes Song Search API (no offset; skip on subsequent pages)
            if (pageIndex > 0) {
                if (deezerJson != null) emptyCatalogCache[cacheKey] = System.currentTimeMillis()
                return@withContext emptyList()
            }
            val itunesUrl =
                endpoint(
                    endpoints.itunesBaseUrl,
                    "search?term=${encodeQuery(cleanQ)}&entity=song&limit=$pageLimit",
                )
            val itunesJson = getJson(itunesUrl, userAgent = "Mozilla/5.0")
            val itunesTracks = parseItunesSongResults(itunesJson?.optJSONArray("results"))
            if (itunesTracks.isNotEmpty()) {
                onlineCatalogCache[cacheKey] = TimedCatalogTracks(itunesTracks)
                return@withContext itunesTracks
            }

            // 3. Fallback to YouTube Search API
            val ytTracks = YouTubeExtractor.searchYouTube(cleanQ)
            if (ytTracks.isNotEmpty()) {
                onlineCatalogCache[cacheKey] = TimedCatalogTracks(ytTracks)
            } else if (deezerJson != null && itunesJson != null) {
                emptyCatalogCache[cacheKey] = System.currentTimeMillis()
            }
            return@withContext ytTracks
        }

    /**
     * Identify-only: Deezer often returns unrelated fuzzy hits for romanized leftover
     * titles, which skips iTunes/YouTube/MusicBrainz. Fetch those providers anyway.
     */
    suspend fun searchIdentifyFallbacks(
        query: String,
        limit: Int = 25,
        durationMs: Long = 0L,
    ): List<OnlineCatalogTrack> =
        withContext(Dispatchers.IO) {
            val cleanQ = query.trim()
            if (cleanQ.isEmpty()) return@withContext emptyList()
            val pageLimit = limit.coerceIn(1, 100)
            val fetchItunes: suspend () -> List<OnlineCatalogTrack> = {
                buildList {
                    addAll(this@MetadataFetcher.searchItunesSongs(cleanQ, pageLimit, country = null))
                    if (IdentifyQueryVariants.hasHangul(cleanQ)) {
                        addAll(this@MetadataFetcher.searchItunesSongs(cleanQ, pageLimit, country = "KR"))
                    } else {
                        addAll(this@MetadataFetcher.searchItunesSongs(cleanQ, pageLimit, country = "JP"))
                    }
                    if (IdentifyQueryVariants.hasHan(cleanQ)) {
                        addAll(this@MetadataFetcher.searchItunesSongs(cleanQ, pageLimit, country = "TW"))
                    }
                }
            }
            val fetchMb: suspend () -> List<OnlineCatalogTrack> = {
                try {
                    MusicBrainzClient.searchRecordings(
                        query = cleanQ,
                        durationMs = durationMs.takeIf { it > 0L },
                        limit = pageLimit,
                    )
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    e.printStackTrace()
                    emptyList()
                }
            }
            if (endpoints.itunesBaseUrl.startsWith("https://")) {
                coroutineScope {
                    val itunesDeferred = async { fetchItunes() }
                    val mbDeferred = async { fetchMb() }
                    val ytDeferred = async { YouTubeExtractor.searchYouTube(cleanQ) }
                    itunesDeferred.await() + mbDeferred.await() + ytDeferred.await()
                }
            } else {
                buildList {
                    addAll(fetchItunes())
                    addAll(fetchMb())
                    addAll(YouTubeExtractor.searchYouTube(cleanQ))
                }
            }
        }

    internal suspend fun searchItunesSongs(
        query: String,
        limit: Int,
        country: String? = null,
    ): List<OnlineCatalogTrack> {
        val countryParam = if (country.isNullOrBlank()) "" else "&country=$country"
        val itunesUrl =
            endpoint(
                endpoints.itunesBaseUrl,
                "search?term=${encodeQuery(query)}&entity=song&limit=$limit$countryParam",
            )
        return parseItunesSongResults(
            getJson(itunesUrl, userAgent = "Mozilla/5.0")?.optJSONArray("results"),
        )
    }

    /** First 4-digit year from ISO-ish release strings (`2012-03-01`, `2012`). */
    fun parseReleaseYear(raw: String?): Int {
        val s = raw?.trim().orEmpty()
        if (s.length < 4) return 0
        val y = s.take(4).toIntOrNull() ?: return 0
        return if (y in 1000..9999) y else 0
    }

    suspend fun fetchArtistPhotoUrl(artist: String): String? = fetchArtistPhotoLookup(artist).url

    internal suspend fun fetchArtistPhotoLookup(artist: String): ArtistPhotoLookup =
        withContext(Dispatchers.IO) {
            val (confirmed, hit) = searchDeezerArtistDetailed(artist)
            ArtistPhotoLookup(confirmedByServer = confirmed, url = hit?.pictureUrl)
        }

    /** Deezer artist id for radio / related lookups. */
    suspend fun resolveDeezerArtistId(artist: String): Long? =
        withContext(Dispatchers.IO) {
            searchDeezerArtist(artist)?.id
        }

    /** Tracks from Deezer artist radio mix. */
    suspend fun fetchDeezerArtistRadio(artistId: Long): List<TrackIdentity> =
        withContext(Dispatchers.IO) {
            if (artistId <= 0L) return@withContext emptyList()
            val url = endpoint(endpoints.deezerBaseUrl, "artist/$artistId/radio")
            val json = getJson(url) ?: return@withContext emptyList()
            return@withContext parseDeezerTrackArray(json.optJSONArray("data"))
        }

    /** Related Deezer artist ids (for diversity). */
    suspend fun fetchDeezerRelatedArtistIds(
        artistId: Long,
        limit: Int = 5,
    ): List<Long> =
        withContext(Dispatchers.IO) {
            if (artistId <= 0L || limit <= 0) return@withContext emptyList()
            val url =
                endpoint(
                    endpoints.deezerBaseUrl,
                    "artist/$artistId/related?limit=$limit",
                )
            val json = getJson(url) ?: return@withContext emptyList()
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            val ids = ArrayList<Long>(minOf(limit, data.length()))
            for (i in 0 until data.length()) {
                if (ids.size >= limit) break
                val id = data.getJSONObject(i).optLong("id", 0L)
                if (id > 0L) ids.add(id)
            }
            ids
        }

    /** Top tracks for a Deezer artist. */
    suspend fun fetchDeezerArtistTop(
        artistId: Long,
        limit: Int = 5,
    ): List<TrackIdentity> =
        withContext(Dispatchers.IO) {
            if (artistId <= 0L || limit <= 0) return@withContext emptyList()
            val url =
                endpoint(
                    endpoints.deezerBaseUrl,
                    "artist/$artistId/top?limit=$limit",
                )
            val json = getJson(url) ?: return@withContext emptyList()
            return@withContext parseDeezerTrackArray(json.optJSONArray("data"))
        }

    /**
     * Same-artist songs from iTunes (secondary fill when Deezer remotes are short).
     */
    suspend fun fetchItunesArtistSongs(
        artist: String,
        limit: Int = 25,
    ): List<TrackIdentity> =
        withContext(Dispatchers.IO) {
            val cleanArtistName = cleanArtist(artist)
            if (cleanArtistName.isEmpty() || limit <= 0) return@withContext emptyList()
            val url =
                endpoint(
                    endpoints.itunesBaseUrl,
                    "search?term=${encodeQuery(cleanArtistName)}&entity=song&limit=$limit",
                )
            val json = getJson(url) ?: return@withContext emptyList()
            return@withContext parseItunesSongResults(
                json.optJSONArray("results"),
                limit = limit,
                defaultAlbum = "",
            ).mapNotNull { track ->
                if (track.title.isBlank()) return@mapNotNull null
                track.identity.copy(
                    artist = track.artist.ifBlank { cleanArtistName },
                    album = track.album,
                )
            }
        }

    suspend fun fetchAlbumArtUrl(
        artist: String,
        titleOrAlbum: String,
    ): String? =
        withContext(Dispatchers.IO) {
            val queryText = buildQueryText(artist, titleOrAlbum) ?: return@withContext null
            val cacheKey = queryText.lowercase()
            albumArtCache[cacheKey]?.let { return@withContext it.ifEmpty { null } }
            val resolved =
                searchDeezerAlbumArt(queryText)
                    ?: searchItunesSong(queryText)?.artworkUri
            albumArtCache[cacheKey] = resolved.orEmpty()
            resolved
        }

    suspend fun fetchTrackArtwork(track: TrackMeta): String? =
        fetchTrackArtwork(artist = track.artist, album = track.album, title = track.title)

    suspend fun fetchTrackArtwork(
        artist: String,
        album: String? = null,
        title: String? = null,
    ): String? {
        val cleanArtistName = cleanArtist(artist)
        if (cleanArtistName.isBlank()) return null
        val cleanAlbum = album?.trim()?.takeUnless { it.isBlank() || it.equals("Unknown Album", ignoreCase = true) }.orEmpty()
        val cleanTitle = title?.trim().orEmpty()
        val primaryQuery = cleanAlbum.ifBlank { cleanTitle }
        if (primaryQuery.isBlank()) return null
        var art = fetchAlbumArtUrl(cleanArtistName, primaryQuery)
        if (art.isNullOrBlank() && primaryQuery != cleanTitle && cleanTitle.isNotBlank()) {
            art = fetchAlbumArtUrl(cleanArtistName, cleanTitle)
        }
        return art
    }

    suspend fun fetchFullTrackMetadata(
        artist: String,
        title: String,
    ): TrackIdentity? =
        withContext(Dispatchers.IO) {
            val queryText = buildQueryText(artist, title) ?: return@withContext null
            val cacheKey = queryText.lowercase()
            fullTrackMetadataCache[cacheKey]?.let { return@withContext it.identity }
            val deezer = searchDeezerTrack(queryText)
            val deezerComplete =
                deezer != null &&
                    !deezer.artworkUri.isNullOrBlank() &&
                    !IdentifyRanking.isGenericAlbum(deezer.album) &&
                    deezer.durationMs > 0L &&
                    deezer.trackNumber > 0
            val merged =
                if (deezerComplete) {
                    deezer
                } else {
                    val itunes = searchItunesSong(queryText)
                    when {
                        deezer == null -> itunes
                        itunes == null -> deezer
                        else -> deezer.mergePreferring(itunes)
                    }
                }
            fullTrackMetadataCache[cacheKey] = CachedOptionalTrack(merged)
            merged
        }

    suspend fun fetchLyrics(
        artist: String,
        title: String,
    ): String? = (fetchLyricsResult(artist, title) as? LyricsLookupResult.Found)?.lyrics

    suspend fun fetchLyricsResult(
        artist: String,
        title: String,
    ): LyricsLookupResult =
        withContext(Dispatchers.IO) {
            var hadNetworkError = false
            try {
                val cleanTitle = cleanString(title)
                val cleanArtistName = cleanArtist(artist)
                val primaryArtist =
                    MetadataSplitter.splitArtists(cleanArtistName).firstOrNull() ?: cleanArtistName

                var exactLyrics: String? = null
                if (cleanArtistName.isNotEmpty()) {
                    val artistsToTry = listOfNotNull(cleanArtistName, primaryArtist.takeIf { it != cleanArtistName })
                    for (art in artistsToTry) {
                        val artistEnc = encodeQuery(art)
                        val trackEnc = encodeQuery(cleanTitle)
                        val url =
                            endpoint(
                                endpoints.lyricsBaseUrl,
                                "api/get?artist_name=$artistEnc&track_name=$trackEnc",
                            )
                        val request =
                            Request
                                .Builder()
                                .url(url)
                                .header("User-Agent", "BestiaPop/1.0")
                                .build()

                        client.newCall(request).useCancellable { response ->
                            if (response.isSuccessful) {
                                val body = response.body?.string() ?: ""
                                val json = JSONObject(body)
                                val syncedLyrics = json.optNullableLyrics("syncedLyrics")
                                val plainLyrics = json.optNullableLyrics("plainLyrics")
                                exactLyrics = syncedLyrics ?: plainLyrics
                            } else if (response.code != 404) {
                                hadNetworkError = true
                            }
                        }
                        if (!exactLyrics.isNullOrBlank()) break
                    }
                }

                if (!exactLyrics.isNullOrBlank() &&
                    LyricCandidateMatcher.isValidExactMatch(exactLyrics!!, cleanTitle, cleanArtistName)
                ) {
                    return@withContext LyricsLookupResult.Found(exactLyrics!!)
                }

                val titleVariants = IdentifyQueryVariants.expand(cleanTitle)
                val queriesToTry =
                    buildList {
                        val baseArtist = primaryArtist.ifEmpty { cleanArtistName }
                        if (baseArtist.isNotEmpty()) {
                            add("$baseArtist $cleanTitle")
                            if (cleanArtistName != baseArtist) {
                                add("$cleanArtistName $cleanTitle")
                            }
                        } else {
                            add(cleanTitle)
                        }
                        for (variant in titleVariants) {
                            if (!variant.equals(cleanTitle, ignoreCase = true)) {
                                if (baseArtist.isNotEmpty()) {
                                    add("$baseArtist $variant")
                                } else {
                                    add(variant)
                                }
                            }
                        }
                    }.distinct().take(4)

                val allCandidates = mutableListOf<LyricCandidateMatcher.Candidate>()
                for (queryText in queriesToTry) {
                    val q = encodeQuery(queryText)
                    val searchUrl = endpoint(endpoints.lyricsBaseUrl, "api/search?q=$q")
                    val searchReq =
                        Request
                            .Builder()
                            .url(searchUrl)
                            .header("User-Agent", "BestiaPop/1.0")
                            .build()

                    client.newCall(searchReq).useCancellable { response ->
                        if (response.isSuccessful) {
                            val body = response.body?.string() ?: ""
                            val array = JSONArray(body)
                            for (i in 0 until array.length()) {
                                val item = array.optJSONObject(i) ?: continue
                                val synced = item.optNullableLyrics("syncedLyrics")
                                val plain = item.optNullableLyrics("plainLyrics")
                                val text = synced ?: plain ?: continue
                                allCandidates.add(
                                    LyricCandidateMatcher.Candidate(
                                        lyrics = text,
                                        isSynced = synced != null,
                                        trackName = item.optString("trackName", ""),
                                        albumName = item.optString("albumName", ""),
                                    ),
                                )
                            }
                        } else if (response.code != 404) {
                            hadNetworkError = true
                        }
                    }
                    val currentBest = LyricCandidateMatcher.selectBest(allCandidates, cleanTitle, cleanArtistName)
                    if (currentBest != null) {
                        val score =
                            LyricCandidateMatcher.scoreCandidate(
                                candidate = currentBest,
                                cleanTitle = cleanTitle,
                                expectedScripts = LyricCandidateMatcher.nonLatinScripts("$cleanArtistName $cleanTitle"),
                                queryLangTags = LyricCandidateMatcher.extractLanguageTags(cleanTitle),
                                queryModifiers = LyricCandidateMatcher.extractModifierTags(cleanTitle),
                            )
                        if (score >= 150) {
                            return@withContext LyricsLookupResult.Found(currentBest.lyrics)
                        }
                    }
                }

                val finalBest = LyricCandidateMatcher.selectBest(allCandidates, cleanTitle, cleanArtistName)
                if (finalBest != null) return@withContext LyricsLookupResult.Found(finalBest.lyrics)

                if (!exactLyrics.isNullOrBlank()) {
                    return@withContext LyricsLookupResult.Found(exactLyrics!!)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                hadNetworkError = true
            }
            return@withContext if (hadNetworkError) LyricsLookupResult.NetworkError else LyricsLookupResult.NotFound
        }

    private fun JSONObject.optNullableLyrics(name: String): String? {
        if (isNull(name)) return null
        val str = optString(name, "").trim()
        return str.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
    }

    suspend fun fetchTrackDurationMs(
        artist: String,
        title: String,
    ): Long =
        withContext(Dispatchers.IO) {
            fetchFullTrackMetadata(artist, title)?.durationMs ?: 0L
        }

    suspend fun searchAlbums(
        query: String,
        limit: Int = 15,
        index: Int = 0,
    ): List<CatalogAlbum> =
        withContext(Dispatchers.IO) {
            val cleanQ = query.trim().ifEmpty { "rock hits" }
            val pageLimit = limit.coerceIn(1, 50)
            val pageIndex = index.coerceAtLeast(0)
            val cacheKey = "${cleanQ.lowercase()}|$pageLimit|$pageIndex"
            albumSearchCache[cacheKey]?.let { return@withContext it }
            val list = mutableListOf<CatalogAlbum>()
            try {
                val url =
                    endpoint(
                        endpoints.deezerBaseUrl,
                        "search/album?q=${encodeQuery(cleanQ)}&limit=$pageLimit&index=$pageIndex",
                    )
                val data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
                list.addAll(parseDeezerAlbums(data))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
            }

            // Fallback to iTunes if Deezer returned empty
            if (list.isEmpty() && pageIndex == 0) {
                try {
                    val url =
                        endpoint(
                            endpoints.itunesBaseUrl,
                            "search?term=${encodeQuery(cleanQ)}&entity=album&limit=$pageLimit",
                        )
                    val results = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("results")
                    list.addAll(parseItunesAlbums(results, limit = pageLimit))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
            if (list.isNotEmpty()) {
                albumSearchCache[cacheKey] = list
            }
            return@withContext list
        }

    suspend fun searchArtists(
        query: String,
        limit: Int = 10,
    ): List<Artist> =
        withContext(Dispatchers.IO) {
            val cleanQ = cleanArtist(query)
            if (cleanQ.isEmpty()) return@withContext emptyList()
            val cacheKey = "${cleanQ.lowercase()}|$limit"
            artistSearchCache[cacheKey]?.let { return@withContext it }
            val list = mutableListOf<Artist>()
            try {
                val url =
                    endpoint(
                        endpoints.deezerBaseUrl,
                        "search/artist?q=${encodeQuery(cleanQ)}&limit=$limit",
                    )
                val data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val item = data.getJSONObject(i)
                        val name = item.optString("name").trim()
                        if (name.isNotEmpty()) {
                            val picture = pickTrackCoverUrl(null, item.optString("picture_big"), item.optString("picture_xl"))
                            val albumCount = item.optInt("nb_album", 0)
                            list.add(
                                Artist(
                                    name = name,
                                    albumCount = albumCount,
                                    songCount = 0,
                                    photoUri = picture,
                                ),
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
            }
            val result =
                com.bestiapop.android.domain.util.MetadataSplitter
                    .deduplicateArtists(list)
            if (result.isNotEmpty()) {
                artistSearchCache[cacheKey] = result
            }
            return@withContext result
        }

    /**
     * Unified artist discography fetcher.
     * Partitions releases into primary studio albums, singles & EPs, and appearances/collaborations ("Apareció en"),
     * along with verified popular tracks.
     */
    suspend fun fetchArtistDiscography(
        artistName: String,
        deezerArtistId: Long? = null,
    ): ArtistDiscography =
        withContext(Dispatchers.IO) {
            val cleanArtist = cleanArtist(artistName)
            if (cleanArtist.isEmpty()) return@withContext ArtistDiscography()
            val nameKey = "name:${cleanArtist.lowercase()}"
            val idKey = if (deezerArtistId != null && deezerArtistId > 0L) "id:$deezerArtistId" else null
            val cached = idKey?.let { artistDiscographyCache[it] } ?: artistDiscographyCache[nameKey]
            if (cached != null) return@withContext cached

            val requestKey = idKey ?: nameKey
            val existing = idKey?.let { inFlightArtistDiscographies[it] } ?: inFlightArtistDiscographies[nameKey]
            val deferred =
                if (existing != null) {
                    existing
                } else {
                    val created =
                        singleFlightScope.async(start = CoroutineStart.LAZY) {
                            fetchArtistDiscographyUncached(cleanArtist, deezerArtistId, nameKey, idKey)
                        }
                    val winner = inFlightArtistDiscographies.putIfAbsent(requestKey, created)
                    if (winner != null) {
                        created.cancel()
                        winner
                    } else {
                        if (requestKey != nameKey) {
                            inFlightArtistDiscographies.putIfAbsent(nameKey, created)
                        }
                        created.invokeOnCompletion {
                            inFlightArtistDiscographies.remove(requestKey, created)
                            inFlightArtistDiscographies.remove(nameKey, created)
                        }
                        created
                    }
                }
            return@withContext try {
                deferred.await()
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                fetchArtistDiscographyUncached(cleanArtist, deezerArtistId, nameKey, idKey)
            }
        }

    private suspend fun fetchArtistDiscographyUncached(
        cleanArtist: String,
        deezerArtistId: Long?,
        nameKey: String,
        idKey: String?,
    ): ArtistDiscography {
        val artistHit =
            if (deezerArtistId != null && deezerArtistId > 0L) {
                DeezerArtistHit(id = deezerArtistId, pictureUrl = null, name = cleanArtist)
            } else {
                searchDeezerArtist(cleanArtist)
            }
        val artistId = artistHit?.id

        val (rawAlbums, topTracks) =
            coroutineScope {
                val albumsDeferred =
                    async {
                        val albumsList = mutableListOf<CatalogAlbum>()
                        if (artistId != null && artistId > 0L) {
                            try {
                                val url =
                                    endpoint(
                                        endpoints.deezerBaseUrl,
                                        "artist/$artistId/albums?limit=50",
                                    )
                                val data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
                                albumsList.addAll(parseDeezerAlbums(data, defaultArtist = cleanArtist))
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                e.printStackTrace()
                            }
                        }
                        if (albumsList.isEmpty()) {
                            albumsList.addAll(searchAlbums("artist:\"$cleanArtist\"", limit = 30))
                            if (albumsList.isEmpty()) {
                                albumsList.addAll(searchAlbums(cleanArtist, limit = 20))
                            }
                        }
                        albumsList
                    }

                val topDeferred =
                    async {
                        val tracksList = mutableListOf<OnlineCatalogTrack>()
                        if (artistId != null && artistId > 0L) {
                            try {
                                val url =
                                    endpoint(
                                        endpoints.deezerBaseUrl,
                                        "artist/$artistId/top?limit=30",
                                    )
                                val data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
                                tracksList.addAll(parseDeezerSearchTracks(data))
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                e.printStackTrace()
                            }
                        }
                        if (tracksList.isEmpty()) {
                            val searchResults = searchOnlineCatalog(cleanArtist, limit = 25)
                            tracksList.addAll(filterTracksForArtist(searchResults, cleanArtist))
                        }
                        tracksList
                    }

                albumsDeferred.await() to topDeferred.await()
            }

        val (albums, singlesAndEps, appearedOn) = partitionDiscography(rawAlbums, topTracks, cleanArtist)

        val discography =
            ArtistDiscography(
                artistHit = artistHit,
                albums = albums,
                singlesAndEps = singlesAndEps,
                appearedOn = appearedOn,
                topTracks = topTracks,
            )
        if (albums.isNotEmpty() || singlesAndEps.isNotEmpty() || appearedOn.isNotEmpty() || topTracks.isNotEmpty()) {
            artistDiscographyCache[nameKey] = discography
            idKey?.let { artistDiscographyCache[it] = discography }
            if (artistId != null && artistId > 0L && artistId != deezerArtistId) {
                artistDiscographyCache["id:$artistId"] = discography
            }
        }
        return discography
    }

    internal fun filterTracksForArtist(
        tracks: List<OnlineCatalogTrack>,
        artistName: String,
    ): List<OnlineCatalogTrack> {
        val cleanTarget = cleanArtist(artistName).trim()
        if (cleanTarget.isEmpty()) return tracks
        return tracks.filter { track ->
            val trackArtist = cleanArtist(track.identity.artist).trim()
            val title = track.identity.title.lowercase()
            trackArtist.equals(cleanTarget, ignoreCase = true) ||
                trackArtist.contains(cleanTarget, ignoreCase = true) ||
                cleanTarget.contains(trackArtist, ignoreCase = true) ||
                title.contains("feat. $cleanTarget", ignoreCase = true) ||
                title.contains("ft. $cleanTarget", ignoreCase = true) ||
                title.contains("with $cleanTarget", ignoreCase = true) ||
                title.contains("($cleanTarget", ignoreCase = true)
        }
    }

    internal fun partitionDiscography(
        rawAlbums: List<CatalogAlbum>,
        topTracks: List<OnlineCatalogTrack>,
        artistName: String,
    ): Triple<List<CatalogAlbum>, List<CatalogAlbum>, List<CatalogAlbum>> {
        val cleanArtist = cleanArtist(artistName).trim()
        val albums = mutableListOf<CatalogAlbum>()
        val singlesAndEps = mutableListOf<CatalogAlbum>()
        val appearedOn = mutableListOf<CatalogAlbum>()
        val seenAlbumKeys = mutableSetOf<String>()

        fun normalizeKey(
            title: String,
            artist: String,
        ) = "${title.lowercase().trim()}|${artist.lowercase().trim()}"

        for (album in rawAlbums) {
            val key = normalizeKey(album.title, album.artist)
            if (!seenAlbumKeys.add(key)) continue

            val isCompile = album.recordType.equals("compile", ignoreCase = true)
            val cleanAlbumArtist = cleanArtist(album.artist).trim()
            val hasExplicitOtherArtist =
                cleanAlbumArtist.isNotBlank() &&
                    !cleanAlbumArtist.equals("artista", ignoreCase = true) &&
                    !cleanAlbumArtist.equals(cleanArtist, ignoreCase = true) &&
                    !cleanAlbumArtist.contains(cleanArtist, ignoreCase = true)

            val titleLower = album.title.lowercase()
            val hasFeatTitle =
                titleLower.contains("feat.") || titleLower.contains("ft.") || titleLower.contains("with ")

            val isAppearedOn =
                isCompile || hasExplicitOtherArtist || (hasFeatTitle && !cleanAlbumArtist.equals(cleanArtist, ignoreCase = true))

            if (isAppearedOn) {
                appearedOn.add(album)
            } else if (album.recordType.equals("album", ignoreCase = true) || (album.recordType.isEmpty() && album.trackCount >= 6)) {
                albums.add(album)
            } else {
                singlesAndEps.add(album)
            }
        }

        // Also harvest collaborative albums from top tracks if not yet included
        for (track in topTracks) {
            val trackAlbum = track.identity.album.trim()
            val trackArtist = track.identity.artist.trim()
            val cleanTrackArtist = cleanArtist(trackArtist).trim()
            if (trackAlbum.isBlank()) continue

            if (cleanTrackArtist.isNotBlank() &&
                !cleanTrackArtist.equals("artista", ignoreCase = true) &&
                !cleanTrackArtist.equals(cleanArtist, ignoreCase = true) &&
                !cleanTrackArtist.contains(cleanArtist, ignoreCase = true)
            ) {
                val key = normalizeKey(trackAlbum, trackArtist)
                if (seenAlbumKeys.add(key)) {
                    appearedOn.add(
                        CatalogAlbum(
                            id = "",
                            title = trackAlbum,
                            artist = trackArtist,
                            coverUrl = track.identity.artworkUri,
                            trackCount = 0,
                            releaseYear =
                                track.year
                                    .takeIf { it > 0 }
                                    ?.toString()
                                    .orEmpty(),
                            recordType = "single",
                        ),
                    )
                }
            }
        }

        return Triple(albums, singlesAndEps, appearedOn)
    }

    /**
     * Fetch discography / online albums of an artist via Deezer artist endpoint or search fallback.
     */
    suspend fun fetchArtistAlbums(
        artistName: String,
        deezerArtistId: Long? = null,
    ): List<CatalogAlbum> = fetchArtistDiscography(artistName, deezerArtistId).let { it.albums + it.singlesAndEps }

    /**
     * Fetch top tracks of an artist via Deezer top endpoint or search fallback.
     */
    suspend fun fetchArtistTopTracks(
        artistName: String,
        deezerArtistId: Long? = null,
    ): List<OnlineCatalogTrack> = fetchArtistDiscography(artistName, deezerArtistId).topTracks

    suspend fun searchPlaylists(
        query: String,
        limit: Int = 15,
        index: Int = 0,
    ): List<CatalogPlaylist> =
        withContext(Dispatchers.IO) {
            val cleanQ = query.trim().ifEmpty { "top hits" }
            val cacheKey = "${cleanQ.lowercase()}|$limit|$index"
            playlistSearchCache[cacheKey]?.let { return@withContext it }
            val list = mutableListOf<CatalogPlaylist>()
            try {
                val url =
                    endpoint(
                        endpoints.deezerBaseUrl,
                        "search/playlist?q=${encodeQuery(cleanQ)}&limit=$limit&index=$index",
                    )
                val data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
                if (data != null) {
                    val seenIds = HashSet<String>(data.length())
                    for (i in 0 until data.length()) {
                        val obj = data.getJSONObject(i)
                        val id = obj.optLong("id").toString()
                        if (!seenIds.add(id)) continue
                        val userObj = obj.optJSONObject("user")
                        list.add(
                            CatalogPlaylist(
                                id = id,
                                title = obj.optString("title", "Playlist"),
                                creator = userObj?.optString("name", "Deezer User") ?: "Deezer User",
                                coverUrl =
                                    pickTrackCoverUrl(
                                        null,
                                        obj.optString("picture_big"),
                                        obj.optString("picture_xl"),
                                    ),
                                trackCount = obj.optInt("nb_tracks", 0),
                                provider = "Deezer",
                            ),
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
            }
            if (list.isNotEmpty()) {
                playlistSearchCache[cacheKey] = list
            }
            return@withContext list
        }

    private fun normalizeTextForComparison(raw: String): String =
        raw
            .lowercase()
            .replace(NON_ALPHANUMERIC_REGEX, " ")
            .trim()

    internal fun isArtistMatching(
        a: String,
        b: String,
    ): Boolean {
        if (a == b) return true
        if (a.contains(b) || b.contains(a)) return true
        if (TrackMatchKeys.normalize(a) == TrackMatchKeys.normalize(b)) return true
        val transA = NaturalTextOrder.transliterateToLatin(a)
        val transB = NaturalTextOrder.transliterateToLatin(b)
        if (transA.isNotBlank() && transB.isNotBlank()) {
            if (transA.equals(transB, ignoreCase = true)) return true
            if (transA.contains(transB, ignoreCase = true) || transB.contains(transA, ignoreCase = true)) return true
        }
        return false
    }

    internal fun isAlbumMatching(
        candidateTitle: String,
        candidateArtist: String,
        targetTitle: String,
        targetArtist: String,
        artistAlias: String? = null,
    ): Boolean {
        val cTitle = normalizeTextForComparison(candidateTitle)
        val tTitle = normalizeTextForComparison(targetTitle)
        if (cTitle.isBlank() || tTitle.isBlank()) return false

        val cArtist = normalizeTextForComparison(candidateArtist)
        val tArtist = normalizeTextForComparison(targetArtist)
        val alias = artistAlias?.let { normalizeTextForComparison(it) }?.takeIf { it.isNotBlank() }
        if (cArtist.isNotBlank() && tArtist.isNotBlank()) {
            val matchesTarget = isArtistMatching(cArtist, tArtist)
            val matchesAlias = alias != null && (isArtistMatching(cArtist, alias) || isArtistMatching(tArtist, alias))
            if (!matchesTarget && !matchesAlias) return false
        }

        val cleanCandidate = cTitle.removeSuffix(" ep").removeSuffix(" single").trim()
        val cleanTarget = tTitle.removeSuffix(" ep").removeSuffix(" single").trim()
        val titleMatch =
            cTitle == tTitle ||
                cleanCandidate == tTitle ||
                cTitle == cleanTarget ||
                cleanCandidate == cleanTarget ||
                cTitle.contains(tTitle) ||
                tTitle.contains(cTitle) ||
                cTitle.replace(" ", "") == tTitle.replace(" ", "") ||
                TrackMatchKeys.normalize(cTitle) == TrackMatchKeys.normalize(tTitle) ||
                NaturalTextOrder.transliterateToLatin(cTitle).equals(NaturalTextOrder.transliterateToLatin(tTitle), ignoreCase = true)

        return titleMatch
    }

    internal fun <T> selectBestMatchingAlbum(
        candidates: List<T>,
        targetTitle: String,
        targetArtist: String,
        artistAlias: String? = null,
        sourceTrack: TrackMeta? = null,
        titleExtractor: (T) -> String,
        artistExtractor: (T) -> String,
    ): T? {
        if (candidates.isEmpty()) return null

        val matching =
            candidates.filter { candidate ->
                isAlbumMatching(
                    candidateTitle = titleExtractor(candidate),
                    candidateArtist = artistExtractor(candidate),
                    targetTitle = targetTitle,
                    targetArtist = targetArtist,
                    artistAlias = artistAlias,
                )
            }

        if (matching.isEmpty()) return null
        if (matching.size == 1) return matching[0]

        // Multiple candidates match: disambiguate based on markers in target vs candidates
        val normTarget = normalizeTextForComparison(targetTitle)
        val normTrack = sourceTrack?.title?.let { normalizeTextForComparison(it) }.orEmpty()
        val targetHasInstrumental =
            normTarget.contains("instrumental") ||
                normTarget.contains("karaoke") ||
                normTarget.contains("acapella") ||
                normTrack.contains("instrumental") ||
                normTrack.contains("karaoke") ||
                normTrack.contains("acapella")
        val targetHasDeluxe =
            normTarget.contains("deluxe") ||
                normTarget.contains("expanded") ||
                normTrack.contains("deluxe") ||
                normTrack.contains("expanded")

        var filtered = matching

        // 1. Disambiguate Instrumental / Karaoke / Acapella
        if (!targetHasInstrumental) {
            val nonInstrumental =
                filtered.filterNot {
                    val t = normalizeTextForComparison(titleExtractor(it))
                    t.contains("instrumental") || t.contains("karaoke") || t.contains("acapella")
                }
            if (nonInstrumental.isNotEmpty()) {
                filtered = nonInstrumental
            }
        } else {
            val instrumentalOnly =
                filtered.filter {
                    val t = normalizeTextForComparison(titleExtractor(it))
                    t.contains("instrumental") || t.contains("karaoke") || t.contains("acapella")
                }
            if (instrumentalOnly.isNotEmpty()) {
                filtered = instrumentalOnly
            }
        }

        if (filtered.size == 1) return filtered[0]

        // 2. Disambiguate Deluxe / Expanded
        if (!targetHasDeluxe) {
            val nonDeluxe =
                filtered.filterNot {
                    val t = normalizeTextForComparison(titleExtractor(it))
                    t.contains("deluxe") || t.contains("expanded")
                }
            if (nonDeluxe.isNotEmpty()) {
                filtered = nonDeluxe
            }
        } else {
            val deluxeOnly =
                filtered.filter {
                    val t = normalizeTextForComparison(titleExtractor(it))
                    t.contains("deluxe") || t.contains("expanded")
                }
            if (deluxeOnly.isNotEmpty()) {
                filtered = deluxeOnly
            }
        }

        if (filtered.size == 1) return filtered[0]

        // 3. Prefer exact normalized match (cTitle == tTitle)
        val exactMatch =
            filtered.firstOrNull {
                normalizeTextForComparison(titleExtractor(it)) == normTarget
            }
        if (exactMatch != null) return exactMatch

        return filtered[0]
    }

    private suspend fun searchDeezerAlbum(
        cleanArtist: String,
        cleanAlbum: String,
        artistAlias: String? = null,
        sourceTrack: TrackMeta? = null,
    ): Pair<String, String?>? {
        val artistQuery = cleanArtist.trimEnd('.', ' ', '-', ':')
        val query = if (artistQuery.isNotBlank()) "artist:\"$artistQuery\" album:\"$cleanAlbum\"" else "album:\"$cleanAlbum\""
        var url = endpoint(endpoints.deezerBaseUrl, "search/album?q=${encodeQuery(query)}&limit=10")
        var data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
        if ((data == null || data.length() == 0) && !artistAlias.isNullOrBlank()) {
            val aliasQuery = artistAlias.trimEnd('.', ' ', '-', ':')
            val aliasSearchQuery = "artist:\"$aliasQuery\" album:\"$cleanAlbum\""
            url = endpoint(endpoints.deezerBaseUrl, "search/album?q=${encodeQuery(aliasSearchQuery)}&limit=10")
            data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
        }
        if (data == null || data.length() == 0) {
            val fallbackQuery = if (artistQuery.isNotBlank()) "$artistQuery $cleanAlbum" else cleanAlbum
            url = endpoint(endpoints.deezerBaseUrl, "search/album?q=${encodeQuery(fallbackQuery)}&limit=10")
            data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
        }
        if ((data == null || data.length() == 0) && !artistAlias.isNullOrBlank()) {
            val aliasFallbackQuery = "${artistAlias.trim()} $cleanAlbum"
            url = endpoint(endpoints.deezerBaseUrl, "search/album?q=${encodeQuery(aliasFallbackQuery)}&limit=10")
            data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
        }
        val transAlbum = NaturalTextOrder.transliterateToLatin(cleanAlbum)
        if ((data == null || data.length() == 0) && transAlbum.isNotBlank() && transAlbum != cleanAlbum) {
            val latinQuery = if (artistQuery.isNotBlank()) "$artistQuery $transAlbum" else transAlbum
            url = endpoint(endpoints.deezerBaseUrl, "search/album?q=${encodeQuery(latinQuery)}&limit=10")
            data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
        }
        if (data == null || data.length() == 0) return null

        val candidatesList = (0 until data.length()).map { data.getJSONObject(it) }
        val best =
            selectBestMatchingAlbum(
                candidates = candidatesList,
                targetTitle = cleanAlbum,
                targetArtist = cleanArtist,
                artistAlias = artistAlias,
                sourceTrack = sourceTrack,
                titleExtractor = { it.optString("title").trim() },
                artistExtractor = {
                    it
                        .optJSONObject("artist")
                        ?.optString("name")
                        .orEmpty()
                        .trim()
                },
            ) ?: return null

        val id = best.optLong("id").takeIf { it > 0 }?.toString() ?: return null
        val cover = pickTrackCoverUrl(null, best.optString("cover_big"), best.optString("cover_xl"))
        return Pair(id, cover)
    }

    private fun findMatchingItunesCollection(
        results: JSONArray?,
        cleanArtist: String,
        cleanAlbum: String,
        artistAlias: String? = null,
        sourceTrack: TrackMeta? = null,
    ): Pair<Long, String?>? {
        if (results == null || results.length() == 0) return null
        val candidatesList = (0 until results.length()).map { results.getJSONObject(it) }
        val best =
            selectBestMatchingAlbum(
                candidates = candidatesList,
                targetTitle = cleanAlbum,
                targetArtist = cleanArtist,
                artistAlias = artistAlias,
                sourceTrack = sourceTrack,
                titleExtractor = { it.optString("collectionName").trim() },
                artistExtractor = { it.optString("artistName").trim() },
            ) ?: return null

        val collectionId = best.optLong("collectionId").takeIf { it > 0 } ?: return null
        val artwork = normalizeItunesArtwork(best.optString("artworkUrl100"))
        return Pair(collectionId, artwork)
    }

    fun parseDeezerAlbumTracks(
        data: JSONArray?,
        albumTitle: String,
        artistName: String,
        albumCoverUrl: String? = null,
    ): List<CatalogTrackCandidate> {
        if (data == null || data.length() == 0) return emptyList()
        val list = ArrayList<CatalogTrackCandidate>(data.length())
        for (i in 0 until data.length()) {
            val obj = data.getJSONObject(i)
            val base =
                obj.toDeezerTrackIdentity(
                    defaultTitle = "Pista ${i + 1}",
                    defaultArtist = artistName,
                    defaultAlbum = albumTitle,
                ) ?: continue
            val trackNum =
                if (base.trackNumber > 0) {
                    base.trackNumber
                } else {
                    deezerAlbumTrackNumber(obj).takeIf { it > 0 } ?: (i + 1)
                }
            val identity =
                base.copy(
                    album = albumTitle.ifBlank { base.album },
                    artist = if (base.artist.isNotBlank() && base.artist != "Artista") base.artist else artistName,
                    artworkUri = albumCoverUrl ?: base.artworkUri,
                    trackNumber = trackNum,
                )
            list.add(
                toCatalogCandidate(
                    identity.toCatalogTrack(
                        provider = "Deezer/YouTube",
                        audioUrl = identity.youtubeSearchQuery(),
                    ),
                ),
            )
        }
        return list
    }

    fun parseItunesAlbumLookupTracks(
        results: JSONArray?,
        expectedAlbumTitle: String,
        expectedArtist: String,
        albumCoverUrl: String? = null,
    ): List<CatalogTrackCandidate> {
        if (results == null || results.length() == 0) return emptyList()
        val list = ArrayList<CatalogTrackCandidate>(results.length())
        var fallbackIndex = 1
        for (i in 0 until results.length()) {
            val obj = results.getJSONObject(i)
            val wrapperType = obj.optString("wrapperType")
            if (wrapperType != "track") continue

            val rawTitle = obj.optString("trackName").trim()
            if (rawTitle.isBlank()) continue

            val artist = obj.optString("artistName", expectedArtist).trim().ifBlank { expectedArtist }
            val album = obj.optString("collectionName", expectedAlbumTitle).trim().ifBlank { expectedAlbumTitle }
            val cover = albumCoverUrl ?: normalizeItunesArtwork(obj.optString("artworkUrl100"))
            val rawTrackNum = obj.optInt("trackNumber", 0)
            val rawDiscNum = obj.optInt("discNumber", 0)
            val trackNum =
                if (rawTrackNum > 0) {
                    encodeAlbumTrack(rawTrackNum, rawDiscNum)
                } else {
                    fallbackIndex
                }
            fallbackIndex++
            val durationMs = obj.optLong("trackTimeMillis", 180000L)

            val identity =
                TrackIdentity(
                    title = rawTitle,
                    artist = artist,
                    album = album,
                    artworkUri = cover,
                    durationMs = durationMs,
                    trackNumber = trackNum,
                )
            val track =
                OnlineCatalogTrack(
                    identity = identity,
                    id = obj.optString("trackId").ifBlank { "${identity.youtubeSearchQuery()}#$i" },
                    audioUrl = identity.youtubeSearchQuery(),
                    provider = "iTunes/YouTube",
                    year = parseReleaseYear(obj.optString("releaseDate")),
                )
            list.add(toCatalogCandidate(track))
        }
        return list
    }

    fun mergeAlbumTrackCandidates(
        primary: List<CatalogTrackCandidate>,
        fallback: List<CatalogTrackCandidate>,
    ): List<CatalogTrackCandidate> {
        if (primary.isEmpty()) return fallback
        if (fallback.isEmpty()) return primary

        val merged = primary.toMutableList()
        val existingTrackNumbers = primary.mapNotNull { it.trackNumber.takeIf { n -> n > 0 } }.toSet()
        val existingTitles = primary.map { normalizeTextForComparison(it.title) }.filter { it.isNotBlank() }.toSet()

        for (track in fallback) {
            val trackNum = track.trackNumber
            val normTitle = normalizeTextForComparison(track.title)
            val matchesByNumber = trackNum > 0 && trackNum in existingTrackNumbers
            val matchesByTitle = normTitle.isNotBlank() && normTitle in existingTitles

            if (!matchesByNumber && !matchesByTitle) {
                merged.add(track)
            } else {
                val matchIndex =
                    merged.indexOfFirst {
                        (trackNum > 0 && it.trackNumber == trackNum) ||
                            (normTitle.isNotBlank() && normalizeTextForComparison(it.title) == normTitle)
                    }
                if (matchIndex >= 0) {
                    val existing = merged[matchIndex]
                    val combined = (existing.candidates + track.candidates).distinctBy { it.id }
                    merged[matchIndex] = existing.copy(candidates = combined)
                }
            }
        }
        return merged.sortedWith(
            compareBy(
                { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
                { it.title },
            ),
        )
    }

    suspend fun fetchAlbumTrackCandidates(
        albumId: String,
        albumTitle: String,
        artistName: String,
        albumCoverUrl: String?,
        sourceTrack: TrackMeta? = null,
    ): List<CatalogTrackCandidate> =
        withContext(Dispatchers.IO) {
            val cleanArtist = cleanArtist(artistName)
            val cleanAlbum = albumTitle.trim()
            val idKey = if (albumId.isNotBlank()) "id:$albumId" else null
            val nameKey =
                if (cleanArtist.isNotBlank() && cleanAlbum.isNotBlank()) {
                    "name:${cleanArtist.lowercase()}|${cleanAlbum.lowercase()}"
                } else {
                    null
                }
            val cached = idKey?.let { albumTracksCache[it] } ?: nameKey?.let { albumTracksCache[it] }
            if (cached != null && cached.isNotEmpty()) {
                return@withContext cached
            }

            var effectiveCoverUrl = albumCoverUrl?.takeIf { it.isNotBlank() }
            var effectiveAlbumId = albumId
            var canonicalAlbumTitle = cleanAlbum
            var expectedDeezerTrackCount = 0

            val artistHit = if (cleanArtist.isNotBlank()) searchDeezerArtist(cleanArtist) else null
            val artistAlias = artistHit?.name?.takeIf { !it.equals(cleanArtist, ignoreCase = true) }
            val preferredArtist = artistHit?.name ?: cleanArtist

            if (effectiveAlbumId.isBlank() && artistHit != null && artistHit.id > 0L) {
                try {
                    val url =
                        endpoint(
                            endpoints.deezerBaseUrl,
                            "artist/${artistHit.id}/albums?limit=50",
                        )
                    val data = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("data")
                    val artistAlbums = parseDeezerAlbums(data, defaultArtist = preferredArtist)
                    val match =
                        selectBestMatchingAlbum(
                            candidates = artistAlbums,
                            targetTitle = cleanAlbum,
                            targetArtist = cleanArtist,
                            artistAlias = artistAlias,
                            sourceTrack = sourceTrack,
                            titleExtractor = { it.title },
                            artistExtractor = { it.artist },
                        )
                    if (match != null && match.id.isNotBlank()) {
                        effectiveAlbumId = match.id
                        expectedDeezerTrackCount = maxOf(expectedDeezerTrackCount, match.trackCount)
                        canonicalAlbumTitle = match.title.takeIf { it.isNotBlank() } ?: cleanAlbum
                        if (effectiveCoverUrl == null) {
                            effectiveCoverUrl = match.coverUrl?.takeIf { it.isNotBlank() }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            var deezerTracks = emptyList<CatalogTrackCandidate>()
            if (effectiveAlbumId.isNotBlank() && effectiveAlbumId.all { it.isDigit() }) {
                try {
                    val url =
                        endpoint(
                            endpoints.deezerBaseUrl,
                            "album/$effectiveAlbumId",
                        )
                    val albumData = getJson(url, userAgent = "Mozilla/5.0")
                    if (albumData != null) {
                        albumData.optString("title").takeIf { it.isNotBlank() }?.let { canonicalAlbumTitle = it }
                        expectedDeezerTrackCount = maxOf(expectedDeezerTrackCount, albumData.optInt("nb_tracks", 0))
                    }
                    if (effectiveCoverUrl == null && albumData != null) {
                        effectiveCoverUrl =
                            pickTrackCoverUrl(
                                null,
                                albumData.optString("cover_big"),
                                albumData.optString("cover_xl"),
                            )?.takeIf { it.isNotBlank() }
                    }
                    val tracksData =
                        albumData?.optJSONObject("tracks")?.optJSONArray("data")
                            ?: getJson(
                                endpoint(endpoints.deezerBaseUrl, "album/$effectiveAlbumId/tracks?limit=100"),
                                userAgent = "Mozilla/5.0",
                            )?.optJSONArray("data")
                    deezerTracks = parseDeezerAlbumTracks(tracksData, canonicalAlbumTitle, preferredArtist, effectiveCoverUrl)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (deezerTracks.isEmpty() && cleanAlbum.isNotBlank()) {
                try {
                    val deezerMatch = searchDeezerAlbum(cleanArtist, cleanAlbum, artistAlias = artistAlias, sourceTrack = sourceTrack)
                    if (deezerMatch != null) {
                        val deezerAlbumId = deezerMatch.first
                        if (effectiveCoverUrl == null) {
                            effectiveCoverUrl = deezerMatch.second?.takeIf { it.isNotBlank() }
                        }
                        if (deezerAlbumId != effectiveAlbumId) {
                            val url =
                                endpoint(
                                    endpoints.deezerBaseUrl,
                                    "album/$deezerAlbumId",
                                )
                            val albumData = getJson(url, userAgent = "Mozilla/5.0")
                            if (albumData != null) {
                                albumData.optString("title").takeIf { it.isNotBlank() }?.let { canonicalAlbumTitle = it }
                                expectedDeezerTrackCount = maxOf(expectedDeezerTrackCount, albumData.optInt("nb_tracks", 0))
                            }
                            if (effectiveCoverUrl == null && albumData != null) {
                                effectiveCoverUrl =
                                    pickTrackCoverUrl(
                                        null,
                                        albumData.optString("cover_big"),
                                        albumData.optString("cover_xl"),
                                    )?.takeIf { it.isNotBlank() }
                            }
                            val data =
                                albumData?.optJSONObject("tracks")?.optJSONArray("data")
                                    ?: getJson(
                                        endpoint(endpoints.deezerBaseUrl, "album/$deezerAlbumId/tracks?limit=100"),
                                        userAgent = "Mozilla/5.0",
                                    )?.optJSONArray("data")
                            deezerTracks = parseDeezerAlbumTracks(data, canonicalAlbumTitle, preferredArtist, effectiveCoverUrl)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            var itunesTracks = emptyList<CatalogTrackCandidate>()
            if (deezerTracks.isEmpty() && albumId.isNotBlank() && albumId.all { it.isDigit() }) {
                try {
                    val url =
                        endpoint(
                            endpoints.itunesBaseUrl,
                            "lookup?id=$albumId&entity=song&limit=100",
                        )
                    val results = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("results")
                    val itunesAlbumObj = results?.optJSONObject(0)
                    if (itunesAlbumObj != null) {
                        itunesAlbumObj.optString("collectionName").takeIf { it.isNotBlank() }?.let { canonicalAlbumTitle = it }
                    }
                    val itunesCover = normalizeItunesArtwork(itunesAlbumObj?.optString("artworkUrl100"))?.takeIf { it.isNotBlank() }
                    if (effectiveCoverUrl == null && itunesCover != null) {
                        effectiveCoverUrl = itunesCover
                    }
                    itunesTracks = parseItunesAlbumLookupTracks(results, canonicalAlbumTitle, preferredArtist, effectiveCoverUrl)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            val needsItunesFallback =
                deezerTracks.isEmpty() ||
                    (expectedDeezerTrackCount > 0 && deezerTracks.size < expectedDeezerTrackCount)
            if (needsItunesFallback && itunesTracks.isEmpty() && cleanAlbum.isNotBlank()) {
                try {
                    val queryArtist = cleanArtist.trimEnd('.', ' ', '-', ':')
                    val queryTerm = if (queryArtist.isNotBlank()) "$queryArtist $cleanAlbum" else cleanAlbum
                    val searchQueries =
                        buildList {
                            add(queryTerm to null)
                            if (!artistAlias.isNullOrBlank()) {
                                val aliasQuery = artistAlias.trimEnd('.', ' ', '-', ':')
                                val aliasTerm = if (aliasQuery.isNotBlank()) "$aliasQuery $cleanAlbum" else cleanAlbum
                                add(aliasTerm to null)
                            }
                            val transAlbum = NaturalTextOrder.transliterateToLatin(cleanAlbum)
                            if (transAlbum.isNotBlank() && transAlbum != cleanAlbum) {
                                val transQuery = if (queryArtist.isNotBlank()) "$queryArtist $transAlbum" else transAlbum
                                add(transQuery to null)
                            }
                            add(queryTerm to "JP")
                        }
                    var itunesMatch: Pair<Long, String?>? = null
                    for ((term, country) in searchQueries) {
                        val countryParam = if (country != null) "&country=$country" else ""
                        val url =
                            endpoint(
                                endpoints.itunesBaseUrl,
                                "search?term=${encodeQuery(term)}&entity=album$countryParam&limit=10",
                            )
                        val results = getJson(url, userAgent = "Mozilla/5.0")?.optJSONArray("results")
                        itunesMatch =
                            findMatchingItunesCollection(
                                results,
                                cleanArtist,
                                cleanAlbum,
                                artistAlias = artistAlias,
                                sourceTrack = sourceTrack,
                            )
                        if (itunesMatch != null) break
                    }

                    if (itunesMatch != null) {
                        val itunesCollectionId = itunesMatch.first
                        if (effectiveCoverUrl == null) {
                            effectiveCoverUrl = itunesMatch.second?.takeIf { it.isNotBlank() }
                        }
                        if (itunesCollectionId.toString() != albumId) {
                            val lookupUrl =
                                endpoint(
                                    endpoints.itunesBaseUrl,
                                    "lookup?id=$itunesCollectionId&entity=song&limit=100",
                                )
                            val lookupResults = getJson(lookupUrl, userAgent = "Mozilla/5.0")?.optJSONArray("results")
                            val itunesAlbumObj = lookupResults?.optJSONObject(0)
                            if (itunesAlbumObj != null) {
                                itunesAlbumObj.optString("collectionName").takeIf { it.isNotBlank() }?.let { canonicalAlbumTitle = it }
                            }
                            if (effectiveCoverUrl == null) {
                                effectiveCoverUrl =
                                    normalizeItunesArtwork(itunesAlbumObj?.optString("artworkUrl100"))?.takeIf { it.isNotBlank() }
                            }
                            itunesTracks =
                                parseItunesAlbumLookupTracks(lookupResults, canonicalAlbumTitle, preferredArtist, effectiveCoverUrl)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            val merged = mergeAlbumTrackCandidates(primary = deezerTracks, fallback = itunesTracks)
            val cover = effectiveCoverUrl?.takeIf { it.isNotBlank() }
            val result =
                if (cover != null) {
                    merged.map { candidate ->
                        val updatedIdentity =
                            if (candidate.artworkUri.isNullOrBlank()) {
                                candidate.identity.copy(artworkUri = cover)
                            } else {
                                candidate.identity
                            }
                        val updatedCandidates =
                            candidate.candidates.map { track ->
                                if (track.artworkUri.isNullOrBlank()) {
                                    track.copy(identity = track.identity.copy(artworkUri = cover))
                                } else {
                                    track
                                }
                            }
                        candidate.copy(
                            identity = updatedIdentity,
                            candidates = updatedCandidates,
                        )
                    }
                } else {
                    merged
                }
            if (result.isNotEmpty()) {
                idKey?.let { albumTracksCache[it] = result }
                nameKey?.let { albumTracksCache[it] = result }
                if (effectiveAlbumId.isNotBlank() && effectiveAlbumId != albumId) {
                    albumTracksCache["id:$effectiveAlbumId"] = result
                }
            }
            return@withContext result
        }

    suspend fun fetchPlaylistTrackCandidates(
        playlistId: String,
        playlistTitle: String,
    ): List<CatalogTrackCandidate> =
        withContext(Dispatchers.IO) {
            val cleanId =
                playlistId
                    .removePrefix("VL")
                    .substringAfter("list=")
                    .substringBefore("&")
                    .trim()
            val cacheKey = "playlist:$cleanId"
            if (cleanId.isNotBlank()) {
                playlistTracksCache[cacheKey]?.let { return@withContext it }
            }
            if (cleanId.isNotBlank() && !cleanId.all { it.isDigit() }) {
                val ytCandidates = YouTubeExtractor.fetchPlaylistTrackCandidates(cleanId, playlistTitle)
                if (ytCandidates.isNotEmpty()) {
                    playlistTracksCache[cacheKey] = ytCandidates
                }
                return@withContext ytCandidates
            }
            val resultCandidates = mutableListOf<CatalogTrackCandidate>()
            try {
                var offset = 0
                var pageCount = 0
                var hasNext = true
                while (hasNext && pageCount < 20 && resultCandidates.size < 500) {
                    val path =
                        if (offset == 0) {
                            "playlist/$cleanId/tracks?limit=100"
                        } else {
                            "playlist/$cleanId/tracks?limit=100&index=$offset"
                        }
                    val url = endpoint(endpoints.deezerBaseUrl, path)
                    val json = getJson(url, userAgent = "Mozilla/5.0") ?: break
                    val data = json.optJSONArray("data") ?: break
                    if (data.length() == 0) break
                    pageCount++
                    for (i in 0 until data.length()) {
                        if (resultCandidates.size >= 500) break
                        val obj = data.getJSONObject(i)
                        val identity =
                            obj.toDeezerTrackIdentity(
                                defaultTitle = "Pista ${resultCandidates.size + 1}",
                                defaultAlbum = playlistTitle,
                            ) ?: continue
                        resultCandidates.add(
                            toCatalogCandidate(
                                identity.toCatalogTrack(
                                    provider = "YouTube",
                                    audioUrl = identity.youtubeSearchQuery(),
                                ),
                            ),
                        )
                    }
                    val nextUrl = json.optString("next").takeIf { it.isNotBlank() }
                    if (nextUrl == null) {
                        hasNext = false
                    } else {
                        val parsedIndex =
                            PLAYLIST_NEXT_INDEX_REGEX
                                .find(nextUrl)
                                ?.groupValues
                                ?.getOrNull(1)
                                ?.toIntOrNull()
                        val nextOffset = parsedIndex ?: (offset + data.length())
                        if (nextOffset <= offset) {
                            hasNext = false
                        } else {
                            offset = nextOffset
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
            }
            if (resultCandidates.isNotEmpty() && cleanId.isNotBlank()) {
                playlistTracksCache[cacheKey] = resultCandidates
            }
            return@withContext resultCandidates
        }
}
