package com.bestiapop.android.data.network

import com.bestiapop.android.data.listenbrainz.CfRecommendationsPayload
import com.bestiapop.android.data.listenbrainz.CfRecommendedRecording
import com.bestiapop.android.data.listenbrainz.LbApiResult
import com.bestiapop.android.data.listenbrainz.LbMetadataLookup
import com.bestiapop.android.data.listenbrainz.LbPlaylistDetail
import com.bestiapop.android.data.listenbrainz.LbPlaylistSummary
import com.bestiapop.android.data.listenbrainz.LbPlaylistTrack
import com.bestiapop.android.data.listenbrainz.LbRadioRecording
import com.bestiapop.android.data.listenbrainz.LbRecordingMetadata
import com.bestiapop.android.data.listenbrainz.LbUserStatArtist
import com.bestiapop.android.data.listenbrainz.LbUserStatRecording
import com.bestiapop.android.data.listenbrainz.LbUserStatRelease
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.domain.util.HtmlSanitizer
import com.bestiapop.android.domain.util.SingleFlightGroup
import com.bestiapop.android.domain.util.boundedLruMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class ListenPayload(
    val listenedAt: Long,
    val trackName: String,
    val artistName: String,
    val releaseName: String? = null,
    val durationMs: Long? = null,
) {
    companion object {
        fun fromIdentity(
            identity: TrackIdentity,
            listenedAt: Long,
        ): ListenPayload =
            ListenPayload(
                listenedAt = listenedAt,
                trackName = identity.title,
                artistName = identity.artist,
                releaseName =
                    identity.album.takeIf {
                        it.isNotBlank() && !it.equals("Unknown Album", ignoreCase = true)
                    },
                durationMs = identity.durationMs.takeIf { it > 0 },
            )
    }
}

data class TokenValidationResult(
    val valid: Boolean,
    val username: String? = null,
    val message: String? = null,
)

sealed class SubmitListensResult {
    data class Success(
        val rateLimitRemaining: Int?,
        val rateLimitResetInSec: Int?,
    ) : SubmitListensResult()

    data class RateLimited(
        val resetInSec: Int,
    ) : SubmitListensResult()

    data class Failure(
        val message: String,
        val isNetworkError: Boolean = false,
        val rateLimitRemaining: Int? = null,
        val rateLimitResetInSec: Int? = null,
        val httpStatusCode: Int? = null,
    ) : SubmitListensResult()
}

internal data class ListenBrainzEndpoints(
    val apiBaseUrl: String = "https://api.listenbrainz.org/1",
)

object ListenBrainzClient {
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val defaultClient =
        HttpClients.api
            .newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()

    @Volatile
    private var client: OkHttpClient = defaultClient

    @Volatile
    private var endpoints = ListenBrainzEndpoints()

    internal fun configureForTest(
        http: OkHttpClient,
        endpoints: ListenBrainzEndpoints,
    ) {
        client = http
        this.endpoints = endpoints
    }

    internal fun resetTestOverrides() {
        client = defaultClient
        endpoints = ListenBrainzEndpoints()
        clearUserStatsCache()
    }

    private fun endpoint(pathAndQuery: String): String = "${endpoints.apiBaseUrl.trimEnd('/')}/${pathAndQuery.trimStart('/')}"

    suspend fun validateToken(token: String): TokenValidationResult =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) {
                return@withContext TokenValidationResult(valid = false, message = "Token vacío")
            }
            try {
                val request =
                    Request
                        .Builder()
                        .url(endpoint("validate-token"))
                        .header("Authorization", "Token ${token.trim()}")
                        .get()
                        .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext TokenValidationResult(
                            valid = false,
                            message = "Error ${response.code}",
                        )
                    }
                    val json = JSONObject(body)
                    val valid = json.optBoolean("valid", false)
                    val username =
                        if (json.has("user_name") && !json.isNull("user_name")) {
                            json.getString("user_name").takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                    TokenValidationResult(
                        valid = valid,
                        username = username,
                        message = if (valid) null else json.optString("message", "Token inválido"),
                    )
                }
            } catch (e: Exception) {
                TokenValidationResult(valid = false, message = e.message ?: "Error de red")
            }
        }

    suspend fun submitListens(
        token: String,
        listens: List<ListenPayload>,
    ): SubmitListensResult =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) {
                return@withContext SubmitListensResult.Failure("Token vacío")
            }
            if (listens.isEmpty()) {
                return@withContext SubmitListensResult.Success(null, null)
            }

            try {
                val listenType = if (listens.size == 1) "single" else "import"
                val payload =
                    JSONObject().apply {
                        put("listen_type", listenType)
                        put(
                            "payload",
                            JSONArray().apply {
                                listens.forEach { listen ->
                                    put(
                                        JSONObject().apply {
                                            put("listened_at", listen.listenedAt)
                                            put(
                                                "track_metadata",
                                                JSONObject().apply {
                                                    put("track_name", listen.trackName)
                                                    put("artist_name", listen.artistName)
                                                    if (!listen.releaseName.isNullOrBlank()) {
                                                        put("release_name", listen.releaseName)
                                                    }
                                                    put(
                                                        "additional_info",
                                                        JSONObject().apply {
                                                            put("media_player", "Bestia Pop")
                                                            put("submission_client", "Bestia Pop")
                                                            listen.durationMs?.takeIf { it > 0 }?.let {
                                                                put("duration_ms", it)
                                                            }
                                                        },
                                                    )
                                                },
                                            )
                                        },
                                    )
                                }
                            },
                        )
                    }

                val request =
                    Request
                        .Builder()
                        .url(endpoint("submit-listens"))
                        .header("Authorization", "Token ${token.trim()}")
                        .post(payload.toString().toRequestBody(JSON))
                        .build()

                client.newCall(request).execute().use { response ->
                    val remaining = response.header("X-RateLimit-Remaining")?.toIntOrNull()
                    val resetIn = response.header("X-RateLimit-Reset-In")?.toIntOrNull()
                    val body = response.body?.string().orEmpty()

                    when {
                        response.code == 429 -> {
                            SubmitListensResult.RateLimited(resetInSec = (resetIn ?: 30).coerceAtLeast(1))
                        }

                        response.isSuccessful -> {
                            SubmitListensResult.Success(
                                rateLimitRemaining = remaining,
                                rateLimitResetInSec = resetIn,
                            )
                        }

                        else -> {
                            val message =
                                runCatching {
                                    JSONObject(body).optString("error", body)
                                }.getOrDefault(body).ifBlank { "Error ${response.code}" }
                            SubmitListensResult.Failure(
                                message = message,
                                rateLimitRemaining = remaining,
                                rateLimitResetInSec = resetIn,
                                httpStatusCode = response.code,
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                SubmitListensResult.Failure(
                    message = e.message ?: "Error de red",
                    isNetworkError = true,
                )
            }
        }

    suspend fun fetchCreatedForPlaylists(
        username: String,
        token: String? = null,
        count: Int = 25,
        offset: Int = 0,
    ): LbApiResult<List<LbPlaylistSummary>> =
        withContext(Dispatchers.IO) {
            if (username.isBlank()) {
                return@withContext LbApiResult.Failure("Usuario vacío")
            }
            val encodedUser = URLEncoder.encode(username.trim(), Charsets.UTF_8.name())
            val url = endpoint("user/$encodedUser/playlists/createdfor?count=$count&offset=$offset")
            lbGet(url, token) { body -> parsePlaylistSummaries(JSONObject(body)) }
        }

    suspend fun fetchPlaylist(
        playlistMbid: String,
        token: String? = null,
    ): LbApiResult<LbPlaylistDetail> =
        withContext(Dispatchers.IO) {
            if (playlistMbid.isBlank()) {
                return@withContext LbApiResult.Failure("Playlist inválida")
            }
            val encodedMbid = URLEncoder.encode(playlistMbid.trim(), Charsets.UTF_8.name())
            val url = endpoint("playlist/$encodedMbid")
            lbCall(buildGetRequest(url, token)) { code, body ->
                if (code !in 200..299) {
                    LbApiResult.Failure(message = errorMessageFromBody(body, code))
                } else {
                    val detail =
                        parsePlaylistDetail(JSONObject(body), playlistMbid.trim())
                            ?: return@lbCall LbApiResult.Failure("Respuesta de playlist inválida")
                    LbApiResult.Success(detail)
                }
            }
        }

    suspend fun lookupRecordingMetadata(
        artistName: String,
        recordingName: String,
        token: String,
        releaseName: String? = null,
    ): LbApiResult<LbMetadataLookup> =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) {
                return@withContext LbApiResult.Failure("Token vacío")
            }
            if (recordingName.isBlank()) {
                return@withContext LbApiResult.Failure("Título vacío")
            }
            val utf8 = Charsets.UTF_8.name()
            val params =
                buildString {
                    if (artistName.isNotBlank()) {
                        append("artist_name=").append(URLEncoder.encode(artistName.trim(), utf8))
                        append("&")
                    }
                    append("recording_name=").append(URLEncoder.encode(recordingName.trim(), utf8))
                    if (!releaseName.isNullOrBlank()) {
                        append("&release_name=").append(URLEncoder.encode(releaseName.trim(), utf8))
                    }
                }
            val url = endpoint("metadata/lookup/?$params")
            lbGet(url, token) { body -> parseMetadataLookup(JSONObject(body)) }
        }

    suspend fun fetchLbRadioArtist(
        artistMbid: String,
        token: String,
        mode: String = "medium",
        maxSimilarArtists: Int = 8,
        maxRecordingsPerArtist: Int = 4,
        popBegin: Int = 20,
        popEnd: Int = 100,
    ): LbApiResult<List<LbRadioRecording>> =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) {
                return@withContext LbApiResult.Failure("Token vacío")
            }
            if (artistMbid.isBlank()) {
                return@withContext LbApiResult.Failure("Artist MBID vacío")
            }
            val utf8 = Charsets.UTF_8.name()
            val encodedMbid = URLEncoder.encode(artistMbid.trim(), utf8)
            val encodedMode = URLEncoder.encode(mode.trim().ifBlank { "medium" }, utf8)
            val url =
                endpoint("lb-radio/artist/$encodedMbid") +
                    "?mode=$encodedMode" +
                    "&max_similar_artists=$maxSimilarArtists" +
                    "&max_recordings_per_artist=$maxRecordingsPerArtist" +
                    "&pop_begin=$popBegin" +
                    "&pop_end=$popEnd"
            lbGet(url, token) { body -> parseLbRadioArtist(JSONObject(body)) }
        }

    private data class CachedCfEntry(
        val timestampMs: Long,
        val requestedCount: Int,
        val payload: CfRecommendationsPayload,
    )

    private val cfCache = java.util.concurrent.ConcurrentHashMap<String, CachedCfEntry>()
    private val cfFlight = SingleFlightGroup<String, LbApiResult<CfRecommendationsPayload>>()
    private val recordingMetaCache = boundedLruMap<String, LbRecordingMetadata>(512)
    private val recordingMetaFlight = SingleFlightGroup<String, LbApiResult<Map<String, LbRecordingMetadata>>>()

    suspend fun fetchCfRecordingRecommendations(
        username: String,
        token: String? = null,
        count: Int = 50,
        offset: Int = 0,
        artistType: String = "top",
    ): LbApiResult<CfRecommendationsPayload> =
        withContext(Dispatchers.IO) {
            if (username.isBlank()) {
                return@withContext LbApiResult.Failure("Usuario vacío")
            }
            val cleanUser = username.trim()
            val cleanType = artistType.trim().ifBlank { "top" }
            val cacheKey = "${cleanUser.lowercase()}:${cleanType.lowercase()}:$offset"
            val now = System.currentTimeMillis()
            val cached = cfCache[cacheKey]
            if (cached != null && (now - cached.timestampMs) < STATS_CACHE_TTL_MS && cached.requestedCount >= count) {
                return@withContext LbApiResult.Success(
                    cached.payload.copy(recordings = cached.payload.recordings.take(count)),
                )
            }

            cfFlight.run("$cacheKey:$count") {
                val fresh = cfCache[cacheKey]
                val freshNow = System.currentTimeMillis()
                if (fresh != null && (freshNow - fresh.timestampMs) < STATS_CACHE_TTL_MS && fresh.requestedCount >= count) {
                    return@run LbApiResult.Success(
                        fresh.payload.copy(recordings = fresh.payload.recordings.take(count)),
                    )
                }
                val utf8 = Charsets.UTF_8.name()
                val encodedUser = URLEncoder.encode(cleanUser, utf8)
                val encodedType = URLEncoder.encode(cleanType, utf8)
                val url =
                    endpoint("cf/recommendation/user/$encodedUser/recording") +
                        "?count=$count&offset=$offset&artist_type=$encodedType"
                val empty = CfRecommendationsPayload(userName = cleanUser, recordings = emptyList())
                val result =
                    lbCall(buildGetRequest(url, token)) { code, body ->
                        when {
                            code == 204 || body.isBlank() -> LbApiResult.Success(empty)
                            code !in 200..299 -> LbApiResult.Failure(message = errorMessageFromBody(body, code))
                            else -> LbApiResult.Success(parseCfRecommendations(JSONObject(body), cleanUser))
                        }
                    }
                if (result is LbApiResult.Success) {
                    cfCache[cacheKey] = CachedCfEntry(timestampMs = freshNow, requestedCount = count, payload = result.data)
                }
                result
            }
        }

    suspend fun fetchRecordingMetadata(
        recordingMbids: List<String>,
        token: String? = null,
        inc: String = "artist release",
    ): LbApiResult<Map<String, LbRecordingMetadata>> =
        withContext(Dispatchers.IO) {
            val mbids = recordingMbids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (mbids.isEmpty()) {
                return@withContext LbApiResult.Success(emptyMap())
            }
            val result = LinkedHashMap<String, LbRecordingMetadata>(mbids.size)
            val missing = ArrayList<String>()
            for (mbid in mbids) {
                val cached = recordingMetaCache["$inc:$mbid"]
                if (cached != null) {
                    result[mbid] = cached
                } else {
                    missing.add(mbid)
                }
            }
            if (missing.isEmpty()) {
                return@withContext LbApiResult.Success(result)
            }

            val flightKey = "$inc:${missing.sorted().joinToString(",")}"
            val fetchedResult =
                recordingMetaFlight.run(flightKey) {
                    val stillMissing = missing.filter { recordingMetaCache["$inc:$it"] == null }
                    if (stillMissing.isEmpty()) {
                        return@run LbApiResult.Success(
                            missing.mapNotNull { id -> recordingMetaCache["$inc:$id"]?.let { id to it } }.toMap(),
                        )
                    }
                    // POST avoids URL length limits for larger batches
                    val payload =
                        JSONObject().apply {
                            put("recording_mbids", JSONArray(stillMissing))
                            put("inc", inc)
                        }
                    val builder =
                        Request
                            .Builder()
                            .url(endpoint("metadata/recording/"))
                            .post(payload.toString().toRequestBody(JSON))
                    if (!token.isNullOrBlank()) {
                        builder.header("Authorization", "Token ${token.trim()}")
                    }
                    val apiRes =
                        lbCall(builder.build()) { code, body ->
                            if (code !in 200..299) {
                                LbApiResult.Failure(message = errorMessageFromBody(body, code))
                            } else {
                                LbApiResult.Success(parseRecordingMetadataMap(JSONObject(body)))
                            }
                        }
                    if (apiRes is LbApiResult.Success) {
                        for ((id, meta) in apiRes.data) {
                            recordingMetaCache["$inc:$id"] = meta
                        }
                    }
                    apiRes
                }

            when (fetchedResult) {
                is LbApiResult.Success -> {
                    result.putAll(fetchedResult.data)
                    LbApiResult.Success(result)
                }

                is LbApiResult.Failure -> {
                    if (result.isNotEmpty()) LbApiResult.Success(result) else fetchedResult
                }
            }
        }

    data class CfRecordingWithMetadata(
        val recording: CfRecommendedRecording,
        val metadata: LbRecordingMetadata?,
    )

    /**
     * Level 2: Fetches CF recording recommendations for a user and batches metadata retrieval for returned MBIDs.
     */
    suspend fun fetchCfRecordingsWithMetadata(
        username: String,
        token: String? = null,
        count: Int = 50,
        offset: Int = 0,
        artistType: String = "top",
    ): LbApiResult<List<CfRecordingWithMetadata>> =
        withContext(Dispatchers.IO) {
            val cfResult = fetchCfRecordingRecommendations(username, token, count, offset, artistType)
            val payload =
                when (cfResult) {
                    is LbApiResult.Success -> cfResult.data
                    is LbApiResult.Failure -> return@withContext cfResult
                }
            if (payload.recordings.isEmpty()) {
                return@withContext LbApiResult.Success(emptyList())
            }
            val mbids = payload.recordings.map { it.recordingMbid }
            val metaByMbid =
                when (val metaResult = fetchRecordingMetadata(mbids, token)) {
                    is LbApiResult.Success -> metaResult.data
                    is LbApiResult.Failure -> emptyMap()
                }
            val combined =
                payload.recordings.map { rec ->
                    CfRecordingWithMetadata(rec, metaByMbid[rec.recordingMbid])
                }
            LbApiResult.Success(combined)
        }

    private class TimedStatsBucket<T> {
        private data class Entry<T>(
            val timestampMs: Long,
            val requestedCount: Int,
            val data: List<T>,
        )

        private val cache = java.util.concurrent.ConcurrentHashMap<String, Entry<T>>()
        private val flight = SingleFlightGroup<String, LbApiResult<List<T>>>()

        suspend fun getOrFetch(
            cacheKey: String,
            count: Int,
            requestCount: Int,
            forceRefresh: Boolean,
            ttlMs: Long,
            fetch: suspend () -> LbApiResult<List<T>>,
        ): LbApiResult<List<T>> {
            val now = System.currentTimeMillis()
            if (!forceRefresh) {
                val cached = cache[cacheKey]
                if (cached != null && (now - cached.timestampMs) < ttlMs && cached.requestedCount >= requestCount) {
                    return LbApiResult.Success(cached.data.take(count))
                }
            }

            return when (
                val res =
                    flight.run("$cacheKey:$requestCount:$forceRefresh") {
                        val recheckNow = System.currentTimeMillis()
                        if (!forceRefresh) {
                            val cached = cache[cacheKey]
                            if (cached != null &&
                                (recheckNow - cached.timestampMs) < ttlMs &&
                                cached.requestedCount >= requestCount
                            ) {
                                return@run LbApiResult.Success(cached.data)
                            }
                        }
                        val apiRes = fetch()
                        if (apiRes is LbApiResult.Success) {
                            cache[cacheKey] =
                                Entry(
                                    timestampMs = System.currentTimeMillis(),
                                    requestedCount = requestCount,
                                    data = apiRes.data,
                                )
                        }
                        apiRes
                    }
            ) {
                is LbApiResult.Success -> LbApiResult.Success(res.data.take(count))
                is LbApiResult.Failure -> res
            }
        }

        fun clear() {
            cache.clear()
            flight.clear()
        }
    }

    private const val STATS_CACHE_TTL_MS = 5 * 60 * 1000L // 5 minutes
    private val topArtistsBucket = TimedStatsBucket<LbUserStatArtist>()
    private val topReleasesBucket = TimedStatsBucket<LbUserStatRelease>()
    private val topRecordingsBucket = TimedStatsBucket<LbUserStatRecording>()
    private val recentListensBucket = TimedStatsBucket<ListenPayload>()

    /** Clears in-memory cache of user statistics (artists, releases, recordings, listens, CF, metadata). */
    fun clearUserStatsCache() {
        topArtistsBucket.clear()
        topReleasesBucket.clear()
        topRecordingsBucket.clear()
        recentListensBucket.clear()
        cfCache.clear()
        cfFlight.clear()
        recordingMetaCache.clear()
        recordingMetaFlight.clear()
    }

    private suspend fun <T> fetchUserStats(
        username: String,
        entity: String,
        range: String,
        count: Int,
        token: String?,
        forceRefresh: Boolean = false,
        bucket: TimedStatsBucket<T>,
        parser: (JSONObject) -> List<T>,
    ): LbApiResult<List<T>> =
        withContext(Dispatchers.IO) {
            if (username.isBlank()) return@withContext LbApiResult.Failure("Usuario vacío")
            val cleanUser = username.trim()
            val cacheKey = "${cleanUser.lowercase()}:$entity:$range"
            val requestCount = maxOf(count, 25)
            val encodedUser = URLEncoder.encode(cleanUser, Charsets.UTF_8.name())
            val url = endpoint("stats/user/$encodedUser/$entity?range=$range&count=$requestCount")
            bucket.getOrFetch(
                cacheKey = cacheKey,
                count = count,
                requestCount = requestCount,
                forceRefresh = forceRefresh,
                ttlMs = STATS_CACHE_TTL_MS,
            ) {
                lbGet(url, token) { body -> parser(JSONObject(body)) }
            }
        }

    suspend fun fetchUserTopArtists(
        username: String,
        range: String = "all_time",
        count: Int = 20,
        token: String? = null,
        forceRefresh: Boolean = false,
    ): LbApiResult<List<LbUserStatArtist>> =
        fetchUserStats(username, "artists", range, count, token, forceRefresh, topArtistsBucket, ::parseUserTopArtists)

    suspend fun fetchUserTopReleases(
        username: String,
        range: String = "all_time",
        count: Int = 20,
        token: String? = null,
        forceRefresh: Boolean = false,
    ): LbApiResult<List<LbUserStatRelease>> =
        fetchUserStats(username, "releases", range, count, token, forceRefresh, topReleasesBucket, ::parseUserTopReleases)

    suspend fun fetchUserTopRecordings(
        username: String,
        range: String = "all_time",
        count: Int = 20,
        token: String? = null,
        forceRefresh: Boolean = false,
    ): LbApiResult<List<LbUserStatRecording>> =
        fetchUserStats(username, "recordings", range, count, token, forceRefresh, topRecordingsBucket, ::parseUserTopRecordings)

    suspend fun fetchUserRecentListens(
        username: String,
        count: Int = 30,
        token: String? = null,
        forceRefresh: Boolean = false,
    ): LbApiResult<List<ListenPayload>> =
        withContext(Dispatchers.IO) {
            if (username.isBlank()) return@withContext LbApiResult.Failure("Usuario vacío")
            val cleanUser = username.trim()
            val cacheKey = "${cleanUser.lowercase()}:recent_listens"
            val requestCount = maxOf(count, 30)
            val encodedUser = URLEncoder.encode(cleanUser, Charsets.UTF_8.name())
            val url = endpoint("user/$encodedUser/listens?count=$requestCount")
            recentListensBucket.getOrFetch(
                cacheKey = cacheKey,
                count = count,
                requestCount = requestCount,
                forceRefresh = forceRefresh,
                ttlMs = STATS_CACHE_TTL_MS,
            ) {
                lbGet(url, token) { body -> parseUserRecentListens(JSONObject(body)) }
            }
        }

    /**
     * Level 2: Fetches top artist names for user; if empty or failed, falls back to distinct artists
     * from recent listens.
     */
    suspend fun fetchUserTopArtistsWithRecentFallback(
        username: String,
        count: Int = 20,
        token: String? = null,
        forceRefresh: Boolean = false,
    ): List<String> {
        if (username.isBlank()) return emptyList()
        val topResult = fetchUserTopArtists(username, count = count, token = token, forceRefresh = forceRefresh)
        if (topResult is LbApiResult.Success && topResult.data.isNotEmpty()) {
            return topResult.data.map { it.artistName }
        }
        val recentResult = fetchUserRecentListens(username, count = maxOf(count * 2, 25), token = token, forceRefresh = forceRefresh)
        if (recentResult is LbApiResult.Success) {
            return recentResult.data.map { it.artistName }.distinct()
        }
        return emptyList()
    }

    private suspend inline fun <T> lbCall(
        request: Request,
        crossinline parse: (code: Int, body: String) -> LbApiResult<T>,
    ): LbApiResult<T> {
        // Parsing happens outside the network try: with it inside, a schema change or an HTML error
        // page surfaced as isNetworkError = true and was logged as a connectivity failure.
        val response =
            try {
                client.newCall(request).useCancellable { response ->
                    response.code to response.body?.string().orEmpty()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return LbApiResult.Failure(
                    message = e.message ?: "Error de red",
                    isNetworkError = true,
                )
            }
        val (code, body) = response
        return try {
            parse(code, body)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            LbApiResult.Failure(message = e.message ?: "Respuesta inesperada de ListenBrainz")
        }
    }

    private suspend inline fun <T> lbGet(
        url: String,
        token: String?,
        crossinline parse: (body: String) -> T,
    ): LbApiResult<T> =
        lbCall(buildGetRequest(url, token)) { code, body ->
            if (code !in 200..299) {
                LbApiResult.Failure(message = errorMessageFromBody(body, code))
            } else {
                LbApiResult.Success(parse(body))
            }
        }

    private fun buildGetRequest(
        url: String,
        token: String?,
    ): Request {
        val builder = Request.Builder().url(url).get()
        if (!token.isNullOrBlank()) {
            builder.header("Authorization", "Token ${token.trim()}")
        }
        return builder.build()
    }

    private fun errorMessageFromBody(
        body: String,
        code: Int,
    ): String =
        runCatching {
            JSONObject(body).optString("error", body)
        }.getOrDefault(body).ifBlank { "Error $code" }

    private fun parsePlaylistSummaries(root: JSONObject): List<LbPlaylistSummary> {
        val playlistsArray = root.optJSONArray("playlists") ?: JSONArray()
        val result = ArrayList<LbPlaylistSummary>(playlistsArray.length())
        for (i in 0 until playlistsArray.length()) {
            val wrapper = playlistsArray.optJSONObject(i) ?: continue
            val playlist = wrapper.optJSONObject("playlist") ?: continue
            parsePlaylistSummary(playlist)?.let { result.add(it) }
        }
        return result
    }

    private fun parsePlaylistDetail(
        root: JSONObject,
        fallbackMbid: String,
    ): LbPlaylistDetail? {
        val playlist = root.optJSONObject("playlist") ?: return null
        val summary = parsePlaylistSummary(playlist, fallbackMbid) ?: return null
        val tracksArray = playlist.optJSONArray("track") ?: JSONArray()
        val tracks = ArrayList<LbPlaylistTrack>(tracksArray.length())
        for (i in 0 until tracksArray.length()) {
            val trackObj = tracksArray.optJSONObject(i) ?: continue
            val title = trackObj.optString("title").orEmpty().trim()
            val artist = trackObj.optString("creator").orEmpty().trim()
            if (title.isBlank() && artist.isBlank()) continue
            val recordingMbid = extractRecordingMbid(trackObj.opt("identifier"))
            val releaseName = trackObj.optString("album").takeIf { it.isNotBlank() }
            val artworkUri = extractTrackArtwork(trackObj)
            val durationMs =
                trackObj.optLong("duration", 0L).takeIf { it > 0L }
                    ?: (trackObj.optDouble("duration", 0.0) * 1000).toLong().takeIf { it > 0L }
                    ?: 0L
            tracks.add(
                LbPlaylistTrack(
                    identity =
                        TrackIdentity(
                            title = title.ifBlank { "Unknown Title" },
                            artist = artist.ifBlank { "Unknown Artist" },
                            album = releaseName.orEmpty(),
                            artworkUri = artworkUri,
                            durationMs = durationMs,
                        ),
                    recordingMbid = recordingMbid,
                ),
            )
        }
        val detailCover = summary.coverUrl ?: tracks.firstNotNullOfOrNull { it.identity.artworkUri }
        return LbPlaylistDetail(
            summary =
                summary.copy(
                    trackCount = if (summary.trackCount > 0) summary.trackCount else tracks.size,
                    coverUrl = detailCover,
                ),
            tracks = tracks,
        )
    }

    private fun parsePlaylistSummary(
        playlist: JSONObject,
        fallbackMbid: String? = null,
    ): LbPlaylistSummary? {
        val mbid = extractPlaylistMbid(playlist.opt("identifier")) ?: fallbackMbid
        if (mbid.isNullOrBlank()) return null
        val title = playlist.optString("title").orEmpty().ifBlank { "Playlist" }
        val description = HtmlSanitizer.stripHtml(playlist.optString("annotation"))
        val trackCount =
            playlist.optJSONArray("track")?.length()
                ?: playlist.optInt("num_tracks", 0).takeIf { it > 0 }
                ?: extensionTrackCount(playlist)
        val coverUrl =
            playlist.optString("image").takeIf { it.isNotBlank() }
                ?: extractExtensionImage(playlist)
        return LbPlaylistSummary(
            mbid = mbid,
            title = title,
            description = description,
            trackCount = trackCount,
            coverUrl = coverUrl,
        )
    }

    private fun extensionTrackCount(playlist: JSONObject): Int {
        val extension = playlist.optJSONObject("extension") ?: return 0
        val keys = extension.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val ns = extension.optJSONObject(key) ?: continue
            val count = ns.optInt("num_tracks", -1)
            if (count >= 0) return count
            val additional = ns.optJSONObject("additional_metadata")
            val additionalCount = additional?.optInt("num_tracks", -1) ?: -1
            if (additionalCount >= 0) return additionalCount
        }
        return 0
    }

    private fun extractPlaylistMbid(identifier: Any?): String? {
        val raw =
            when (identifier) {
                is String -> identifier
                is JSONArray -> identifier.optString(0)
                else -> null
            } ?: return null
        val marker = "/playlist/"
        val idx = raw.lastIndexOf(marker)
        if (idx >= 0) {
            return raw
                .substring(idx + marker.length)
                .substringBefore('?')
                .trim()
                .ifBlank { null }
        }
        return raw.trim().takeIf { it.length == 36 }
    }

    private fun extractRecordingMbid(identifier: Any?): String? {
        val raw =
            when (identifier) {
                is String -> identifier
                is JSONArray -> identifier.optString(0)
                else -> null
            } ?: return null
        val marker = "/recording/"
        val idx = raw.lastIndexOf(marker)
        if (idx >= 0) {
            return raw
                .substring(idx + marker.length)
                .substringBefore('?')
                .trim()
                .ifBlank { null }
        }
        return raw.trim().takeIf { it.length == 36 }
    }

    private fun extractExtensionImage(obj: JSONObject): String? {
        val directImage = obj.optString("image").takeIf { it.isNotBlank() }
        if (directImage != null) return directImage
        val extension = obj.optJSONObject("extension") ?: return null
        val keys = extension.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val ns = extension.optJSONObject(key) ?: continue
            val img =
                ns.optString("image").takeIf { it.isNotBlank() }
                    ?: ns.optString("artwork_url").takeIf { it.isNotBlank() }
                    ?: ns.optString("cover_art_url").takeIf { it.isNotBlank() }
            if (img != null) return img
            val releaseId =
                ns.optString("caa_release_mbid").takeIf { it.isNotBlank() }
                    ?: ns.optString("release_identifier").takeIf { it.isNotBlank() }
                    ?: ns.optString("release_mbid").takeIf { it.isNotBlank() }
            val mbid = extractReleaseMbidFromUrlOrId(releaseId)
            if (mbid != null) return coverArtArchiveUrl(mbid)
            val additional = ns.optJSONObject("additional_metadata")
            val addMbid =
                additional?.optString("caa_release_mbid")?.takeIf { it.isNotBlank() }
                    ?: additional?.optString("release_mbid")?.takeIf { it.isNotBlank() }
            if (addMbid != null) {
                val caaId = additional?.optLong("caa_id", 0L)?.takeIf { it > 0 }
                return coverArtArchiveUrl(addMbid, caaId)
            }
        }
        return null
    }

    private fun extractTrackArtwork(trackObj: JSONObject): String? = extractExtensionImage(trackObj)

    private fun extractReleaseMbidFromUrlOrId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val marker = "/release/"
        val idx = raw.lastIndexOf(marker)
        if (idx >= 0) {
            return raw
                .substring(idx + marker.length)
                .substringBefore('?')
                .trim()
                .ifBlank { null }
        }
        return raw.trim().takeIf { it.length == 36 }
    }

    internal fun parseMetadataLookup(json: JSONObject): LbMetadataLookup {
        val artistMbids = ArrayList<String>()
        val arr = json.optJSONArray("artist_mbids")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val mbid = arr.optString(i).orEmpty().trim()
                if (mbid.isNotEmpty()) artistMbids.add(mbid)
            }
        }
        val recordingMbid = json.optString("recording_mbid").takeIf { it.isNotBlank() }
        val artistCreditName = json.optString("artist_credit_name").takeIf { it.isNotBlank() }
        val recordingName = json.optString("recording_name").takeIf { it.isNotBlank() }
        return LbMetadataLookup(
            artistMbids = artistMbids,
            recordingMbid = recordingMbid,
            artistCreditName = artistCreditName,
            recordingName = recordingName,
        )
    }

    internal fun parseLbRadioArtist(root: JSONObject): List<LbRadioRecording> {
        val result = ArrayList<LbRadioRecording>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val artistKey = keys.next()
            val recordings = root.optJSONArray(artistKey) ?: continue
            for (i in 0 until recordings.length()) {
                val obj = recordings.optJSONObject(i) ?: continue
                val recordingMbid = obj.optString("recording_mbid").orEmpty().trim()
                if (recordingMbid.isEmpty()) continue
                result.add(
                    LbRadioRecording(
                        recordingMbid = recordingMbid,
                        similarArtistMbid =
                            obj
                                .optString("similar_artist_mbid")
                                .takeIf { it.isNotBlank() },
                        similarArtistName =
                            obj
                                .optString("similar_artist_name")
                                .takeIf { it.isNotBlank() },
                        totalListenCount = obj.optLong("total_listen_count", 0L),
                    ),
                )
            }
        }
        return result
    }

    internal fun parseCfRecommendations(
        root: JSONObject,
        fallbackUserName: String,
    ): CfRecommendationsPayload {
        val payload = root.optJSONObject("payload") ?: root
        val mbidsArray = payload.optJSONArray("mbids") ?: JSONArray()
        val recordings = ArrayList<CfRecommendedRecording>(mbidsArray.length())
        for (i in 0 until mbidsArray.length()) {
            val obj = mbidsArray.optJSONObject(i) ?: continue
            val mbid = obj.optString("recording_mbid").orEmpty().trim()
            if (mbid.isEmpty()) continue
            recordings.add(
                CfRecommendedRecording(
                    recordingMbid = mbid,
                    score = obj.optDouble("score", 0.0),
                ),
            )
        }
        val userName =
            payload.optString("user_name").takeIf { it.isNotBlank() }
                ?: fallbackUserName
        val lastUpdated =
            when {
                payload.has("last_updated") && !payload.isNull("last_updated") -> {
                    payload.optLong("last_updated")
                }

                else -> {
                    null
                }
            }
        return CfRecommendationsPayload(
            userName = userName,
            recordings = recordings,
            lastUpdatedEpochSec = lastUpdated,
            totalMbidCount = payload.optInt("total_mbid_count", recordings.size),
            artistType = payload.optString("type").takeIf { it.isNotBlank() },
        )
    }

    internal fun parseRecordingMetadataMap(root: JSONObject): Map<String, LbRecordingMetadata> {
        val result = HashMap<String, LbRecordingMetadata>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val mbid = keys.next()
            val entry = root.optJSONObject(mbid) ?: continue
            val recordingObj = entry.optJSONObject("recording")
            val title =
                recordingObj?.optString("name")?.takeIf { it.isNotBlank() }
                    ?: entry.optString("recording_name").takeIf { it.isNotBlank() }
                    ?: continue
            val artistObj = entry.optJSONObject("artist")
            val artist =
                artistObj?.optString("name")?.takeIf { it.isNotBlank() }
                    ?: entry.optString("artist_credit_name").takeIf { it.isNotBlank() }
                    ?: "Unknown Artist"
            val releaseObj = entry.optJSONObject("release")
            val releaseName = releaseObj?.optString("name")?.takeIf { it.isNotBlank() }
            val releaseMbid =
                releaseObj?.optString("mbid")?.takeIf { it.isNotBlank() }
                    ?: releaseObj?.optString("release_mbid")?.takeIf { it.isNotBlank() }
                    ?: releaseObj?.optString("caa_release_mbid")?.takeIf { it.isNotBlank() }
                    ?: entry.optString("release_mbid").takeIf { it.isNotBlank() }
            val artworkUri =
                releaseMbid?.let(::coverArtArchiveUrl)
                    ?: entry.optString("cover_art_url").takeIf { it.isNotBlank() }
                    ?: entry.optString("artwork_url").takeIf { it.isNotBlank() }
            val durationMs =
                recordingObj?.optLong("length", 0L)?.takeIf { it > 0L }
                    ?: entry.optLong("length", 0L).takeIf { it > 0L }
                    ?: entry.optJSONObject("additional_info")?.optLong("duration_ms", 0L)?.takeIf { it > 0L }
                    ?: 0L
            result[mbid] =
                LbRecordingMetadata(
                    identity =
                        TrackIdentity(
                            title = title,
                            artist = artist,
                            album = releaseName.orEmpty(),
                            artworkUri = artworkUri,
                            durationMs = durationMs,
                        ),
                    recordingMbid = mbid,
                )
        }
        return result
    }

    private inline fun <T> parsePayloadArray(
        root: JSONObject,
        arrayKey: String,
        transform: (JSONObject) -> T?,
    ): List<T> {
        val arr = root.optJSONObject("payload")?.optJSONArray(arrayKey) ?: return emptyList()
        val result = ArrayList<T>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val item = transform(obj) ?: continue
            result.add(item)
        }
        return result
    }

    internal fun parseUserTopArtists(root: JSONObject): List<LbUserStatArtist> =
        parsePayloadArray(root, "artists") { obj ->
            val artistName = obj.optString("artist_name").trim().takeIf { it.isNotBlank() } ?: return@parsePayloadArray null
            LbUserStatArtist(
                artistName = artistName,
                listenCount = obj.optLong("listen_count", 0L),
                artistMbid = obj.optString("artist_mbid").takeIf { it.isNotBlank() },
            )
        }

    internal fun parseUserTopReleases(root: JSONObject): List<LbUserStatRelease> =
        parsePayloadArray(root, "releases") { obj ->
            val releaseName = obj.optString("release_name").trim().takeIf { it.isNotBlank() } ?: return@parsePayloadArray null
            LbUserStatRelease(
                releaseName = releaseName,
                artistName = obj.optString("artist_name").trim(),
                listenCount = obj.optLong("listen_count", 0L),
                releaseMbid = obj.optString("release_mbid").takeIf { it.isNotBlank() },
            )
        }

    internal fun parseUserTopRecordings(root: JSONObject): List<LbUserStatRecording> =
        parsePayloadArray(root, "recordings") { obj ->
            val trackName = obj.optString("track_name").trim().takeIf { it.isNotBlank() } ?: return@parsePayloadArray null
            LbUserStatRecording(
                trackName = trackName,
                artistName = obj.optString("artist_name").trim(),
                releaseName = obj.optString("release_name").takeIf { it.isNotBlank() },
                listenCount = obj.optLong("listen_count", 0L),
                recordingMbid = obj.optString("recording_mbid").takeIf { it.isNotBlank() },
            )
        }

    internal fun parseUserRecentListens(root: JSONObject): List<ListenPayload> =
        parsePayloadArray(root, "listens") { obj ->
            val meta = obj.optJSONObject("track_metadata") ?: return@parsePayloadArray null
            val trackName = meta.optString("track_name").trim()
            val artistName = meta.optString("artist_name").trim()
            if (trackName.isBlank() || artistName.isBlank()) return@parsePayloadArray null
            val durationMs = meta.optJSONObject("additional_info")?.optLong("duration_ms", 0L)?.takeIf { it > 0 }
            ListenPayload(
                listenedAt = obj.optLong("listened_at", 0L),
                trackName = trackName,
                artistName = artistName,
                releaseName = meta.optString("release_name").takeIf { it.isNotBlank() },
                durationMs = durationMs,
            )
        }
}
