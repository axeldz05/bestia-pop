package com.bestiapop.android.domain.radio

import com.bestiapop.android.data.listenbrainz.LbApiResult
import com.bestiapop.android.data.listenbrainz.LbMetadataLookup
import com.bestiapop.android.data.listenbrainz.LbRadioRecording
import com.bestiapop.android.data.listenbrainz.LbRecordingMetadata
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.network.ListenBrainzClient
import com.bestiapop.android.domain.util.SingleFlightGroup
import com.bestiapop.android.domain.util.TrackMatchKeys
import com.bestiapop.android.domain.util.matchKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Fetches ListenBrainz lb-radio suggestions and maps them to Local or Remote playables.
 */
class ListenBrainzRadio(
    private val lookupMetadata: suspend (
        artist: String,
        recording: String,
        token: String,
    ) -> LbApiResult<LbMetadataLookup>,
    private val fetchLbRadio: suspend (
        artistMbid: String,
        token: String,
        mode: String,
    ) -> LbApiResult<List<LbRadioRecording>>,
    private val fetchRecordingMetadata: suspend (
        mbids: List<String>,
        token: String,
    ) -> LbApiResult<Map<String, LbRecordingMetadata>>,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val artistMbidTtlMs: Long = ARTIST_MBID_TTL_MS,
) {
    constructor(
        clockMs: () -> Long = { System.currentTimeMillis() },
        artistMbidTtlMs: Long = ARTIST_MBID_TTL_MS,
    ) : this(
        lookupMetadata = { artist, recording, token ->
            ListenBrainzClient.lookupRecordingMetadata(artist, recording, token)
        },
        fetchLbRadio = { artistMbid, token, mode ->
            ListenBrainzClient.fetchLbRadioArtist(artistMbid, token, mode = mode)
        },
        fetchRecordingMetadata = { mbids, token ->
            ListenBrainzClient.fetchRecordingMetadata(mbids, token)
        },
        clockMs = clockMs,
        artistMbidTtlMs = artistMbidTtlMs,
    )

    private val artistMbidCache = HashMap<String, CachedArtistMbid>()
    private val artistMbidFlight = SingleFlightGroup<String, String?>()
    private val recordingMetaCache = HashMap<String, LbRecordingMetadata>()
    private val recordingMetaFlight = SingleFlightGroup<String, Map<String, LbRecordingMetadata>>()
    private val mutex = Mutex()

    suspend fun suggest(
        seed: PlayableItem,
        library: List<Song>,
        excludeKeys: Set<String>,
        limit: Int,
        token: String,
        lbMode: String = DEFAULT_LB_MODE,
    ): List<PlayableItem> {
        if (limit <= 0 || token.isBlank()) return emptyList()
        if (seed.artist.isBlank() || seed.title.isBlank()) return emptyList()

        val artistMbid = resolveArtistMbid(seed.artist, seed.title, token) ?: return emptyList()
        val radioResult = fetchLbRadio(artistMbid, token, lbMode)
        val recordings =
            when (radioResult) {
                is LbApiResult.Success -> radioResult.data
                is LbApiResult.Failure -> return emptyList()
            }
        if (recordings.isEmpty()) return emptyList()

        val mbids = recordings.map { it.recordingMbid }.distinct()
        val metaByMbid = resolveRecordingMetadata(mbids, token)

        val libraryIndex = TrackMatchKeys.buildLibraryIndex(library)
        val artistFallback = HashMap<String, String>()
        for (rec in recordings) {
            val name = rec.similarArtistName?.takeIf { it.isNotBlank() } ?: continue
            artistFallback[rec.recordingMbid] = name
        }

        val results = ArrayList<PlayableItem>(limit)
        val localSeen = HashSet<String>()

        for (rec in recordings) {
            if (results.size >= limit) break
            val meta = metaByMbid[rec.recordingMbid] ?: continue
            if (meta.title.isBlank()) continue
            val artist =
                meta.artist.takeIf { it.isNotBlank() }
                    ?: artistFallback[rec.recordingMbid]
                    ?: continue

            val identity =
                if (artist == meta.artist) {
                    meta.identity
                } else {
                    meta.identity.copy(artist = artist)
                }
            val key = identity.matchKey()
            if (key.isEmpty() || key in localSeen) continue
            // excludeKeys was accepted and ignored, so this `limit` window filled up with tracks the
            // engine then discarded (already played, or library matches in NEW mode) and the LB stage
            // often contributed nothing even when the API answered.
            if (key in excludeKeys) continue
            localSeen.add(key)

            val item =
                PlayableItem.fromLibraryOrRemote(
                    local = TrackMatchKeys.lookupLocalSong(libraryIndex, identity),
                    identity = identity,
                    recordingMbid = rec.recordingMbid,
                )
            if (item.mediaId in excludeKeys) continue
            results.add(item)
        }
        return results
    }

    private suspend fun resolveArtistMbid(
        artist: String,
        title: String,
        token: String,
    ): String? {
        val cacheKey = TrackMatchKeys.normalize(artist)
        if (cacheKey.isEmpty()) return null

        readFreshArtistMbid(cacheKey)?.let { return it.mbid }

        return artistMbidFlight.run(cacheKey) {
            readFreshArtistMbid(cacheKey)?.let { return@run it.mbid }

            val result = lookupMetadata(artist, title, token)
            when (result) {
                is LbApiResult.Success -> {
                    val mbid =
                        result.data.artistMbids
                            .firstOrNull()
                            ?.takeIf { it.isNotBlank() }
                    mutex.withLock {
                        artistMbidCache[cacheKey] = CachedArtistMbid(mbid, clockMs())
                    }
                    mbid
                }

                is LbApiResult.Failure -> {
                    null
                }
            }
        }
    }

    private suspend fun readFreshArtistMbid(cacheKey: String): CachedArtistMbid? =
        mutex.withLock {
            val cached = artistMbidCache[cacheKey]
            if (cached != null && clockMs() - cached.storedAtMs < artistMbidTtlMs) {
                cached
            } else {
                null
            }
        }

    private suspend fun resolveRecordingMetadata(
        mbids: List<String>,
        token: String,
    ): Map<String, LbRecordingMetadata> {
        if (mbids.isEmpty()) return emptyMap()

        val (result, missing) = splitCachedRecordingMetadata(mbids)
        if (missing.isEmpty()) return result

        val flightKey = missing.sorted().joinToString(",")
        val fetchedMap =
            recordingMetaFlight.run(flightKey) {
                val (recheck, stillMissing) = splitCachedRecordingMetadata(missing)
                if (stillMissing.isEmpty()) return@run recheck
                when (val fetched = fetchRecordingMetadata(stillMissing, token)) {
                    is LbApiResult.Success -> {
                        mutex.withLock {
                            for ((mbid, meta) in fetched.data) {
                                recordingMetaCache[mbid] = meta
                                recheck[mbid] = meta
                            }
                        }
                        recheck
                    }

                    is LbApiResult.Failure -> {
                        recheck
                    }
                }
            }
        result.putAll(fetchedMap)
        return result
    }

    private suspend fun splitCachedRecordingMetadata(mbids: List<String>): Pair<HashMap<String, LbRecordingMetadata>, ArrayList<String>> {
        val missing = ArrayList<String>()
        val result = HashMap<String, LbRecordingMetadata>()
        mutex.withLock {
            for (mbid in mbids) {
                val cached = recordingMetaCache[mbid]
                if (cached != null) {
                    result[mbid] = cached
                } else {
                    missing.add(mbid)
                }
            }
        }
        return result to missing
    }

    private data class CachedArtistMbid(
        val mbid: String?,
        val storedAtMs: Long,
    )

    companion object {
        const val DEFAULT_LB_MODE = "medium"
        const val ARTIST_MBID_TTL_MS = 60L * 60L * 1000L
    }
}
