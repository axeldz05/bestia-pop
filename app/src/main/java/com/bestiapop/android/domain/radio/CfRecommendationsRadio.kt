package com.bestiapop.android.domain.radio

import com.bestiapop.android.data.listenbrainz.CfRecommendationsPayload
import com.bestiapop.android.data.listenbrainz.LbApiResult
import com.bestiapop.android.data.listenbrainz.LbRecordingMetadata
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.network.ListenBrainzClient
import com.bestiapop.android.domain.usecase.FetchAndMatchCfRecommendationsUseCase
import com.bestiapop.android.domain.util.SingleFlightGroup
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * User-based CF recommendations as an extra Radio NEW/BOTH fill pool (not seed-based).
 */
class CfRecommendationsRadio(
    private val fetchCf: suspend (
        username: String,
        token: String?,
        count: Int,
        offset: Int,
        artistType: String,
    ) -> LbApiResult<CfRecommendationsPayload>,
    private val fetchRecordingMetadata: suspend (
        mbids: List<String>,
        token: String?,
    ) -> LbApiResult<Map<String, LbRecordingMetadata>>,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val cacheTtlMs: Long = CACHE_TTL_MS,
    private val fetchCount: Int = FETCH_COUNT,
    private val artistType: String = FetchAndMatchCfRecommendationsUseCase.ARTIST_TYPE_SIMILAR,
) {
    constructor(
        clockMs: () -> Long = { System.currentTimeMillis() },
        cacheTtlMs: Long = CACHE_TTL_MS,
        fetchCount: Int = FETCH_COUNT,
        artistType: String = FetchAndMatchCfRecommendationsUseCase.ARTIST_TYPE_SIMILAR,
    ) : this(
        fetchCf = { username, token, count, offset, type ->
            ListenBrainzClient.fetchCfRecordingRecommendations(
                username = username,
                token = token,
                count = count,
                offset = offset,
                artistType = type,
            )
        },
        fetchRecordingMetadata = { mbids, token ->
            ListenBrainzClient.fetchRecordingMetadata(mbids, token)
        },
        clockMs = clockMs,
        cacheTtlMs = cacheTtlMs,
        fetchCount = fetchCount,
        artistType = artistType,
    )

    private val mutex = Mutex()
    private val poolFlight = SingleFlightGroup<String, List<PlayableItem>>()
    private var cachedUsername: String? = null
    private var cachedAtMs: Long = 0L
    private var cachedPlayables: List<PlayableItem> = emptyList()

    private val matcher =
        FetchAndMatchCfRecommendationsUseCase(
            fetchCf = fetchCf,
            fetchRecordingMetadata = fetchRecordingMetadata,
        )

    suspend fun suggest(
        library: List<Song>,
        excludeKeys: Set<String>,
        limit: Int,
        username: String,
        token: String,
    ): List<PlayableItem> {
        if (limit <= 0 || username.isBlank() || token.isBlank()) return emptyList()

        val pool = resolvePool(username, token, library)
        if (pool.isEmpty()) return emptyList()
        // Engine owns global excludeKeys dedupe; return raw pool candidates.
        return pool
    }

    private suspend fun resolvePool(
        username: String,
        token: String,
        library: List<Song>,
    ): List<PlayableItem> {
        readFreshPool(username)?.let { return it }

        return poolFlight.run("${username.lowercase()}:$artistType") {
            readFreshPool(username)?.let { return@run it }

            val matchedResult =
                matcher.execute(
                    username = username,
                    token = token,
                    library = library,
                    count = fetchCount,
                    artistType = artistType,
                )
            val playables =
                when (matchedResult) {
                    is LbApiResult.Success -> matchedResult.data.toPlayableItems()
                    is LbApiResult.Failure -> emptyList()
                }

            mutex.withLock {
                cachedUsername = username
                cachedAtMs = clockMs()
                cachedPlayables = playables
            }
            playables
        }
    }

    private suspend fun readFreshPool(username: String): List<PlayableItem>? =
        mutex.withLock {
            val fresh =
                cachedUsername == username &&
                    clockMs() - cachedAtMs < cacheTtlMs &&
                    cachedPlayables.isNotEmpty()
            if (fresh) cachedPlayables else null
        }

    companion object {
        const val CACHE_TTL_MS = 20L * 60L * 1000L
        const val FETCH_COUNT = 50
    }
}
