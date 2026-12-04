package com.bestiapop.android.data.stream

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.FileOutputStream

/**
 * Process-scoped singleton Media3 [SimpleCache] bridging streaming playback and downloads.
 * Both ExoPlayer streaming and [MusicRepository.downloadAndSaveOnlineTrack] share this cache
 * using YouTube video IDs as cache keys.
 */
@OptIn(UnstableApi::class)
object BestiaPopMediaCache {
    private const val MAX_CACHE_BYTES = 300 * 1024 * 1024L // 300 MB
    private const val CACHE_DIR_NAME = "bestiapop_media_cache"

    @Volatile
    private var simpleCache: SimpleCache? = null

    @Volatile
    private var simpleCacheDir: File? = null
    private val lock = Any()

    fun getCache(context: Context): SimpleCache {
        val targetDir = File(context.cacheDir, CACHE_DIR_NAME)
        val existing = simpleCache
        if (existing != null && simpleCacheDir == targetDir && targetDir.exists()) {
            return existing
        }
        return synchronized(lock) {
            val current = simpleCache
            if (current != null && simpleCacheDir == targetDir && targetDir.exists()) {
                return@synchronized current
            }
            if (current != null) {
                runCatching { current.release() }
                simpleCache = null
                simpleCacheDir = null
            }
            targetDir.mkdirs()
            val evictor = LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES)
            val databaseProvider = StandaloneDatabaseProvider(context.applicationContext)
            SimpleCache(targetDir, evictor, databaseProvider).also {
                simpleCache = it
                simpleCacheDir = targetDir
            }
        }
    }

    /**
     * Builds a [CacheDataSource.Factory] wrapping [upstreamFactory] for ExoPlayer.
     * When [cacheKey] is provided, uses it as the fixed cache key for all requests through this source.
     */
    fun createCacheDataSourceFactory(
        context: Context,
        upstreamFactory: DataSource.Factory,
        cacheKey: String? = null,
    ): CacheDataSource.Factory {
        val cache = getCache(context)
        val factory =
            CacheDataSource
                .Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        if (!cacheKey.isNullOrBlank()) {
            factory.setCacheKeyFactory { _ -> cacheKey }
        }
        return factory
    }

    /**
     * Removes a cached stream entry whose recorded content length is strictly shorter than
     * [expectedLength] (e.g. from an earlier truncated `clen - 1` request).
     */
    fun evictTruncatedEntryIfNeeded(
        context: Context,
        cacheKey: String,
        expectedLength: Long,
    ) {
        if (cacheKey.isBlank() || expectedLength <= 0L) return
        val cache = getCache(context)
        val cachedLength = ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
        if (cachedLength in 1L until expectedLength) {
            runCatching { cache.removeResource(cacheKey) }
        }
    }

    /**
     * Formats the cache key for a given YouTube video ID.
     */
    fun cacheKey(videoId: String): String = "yt:$videoId"

    /**
     * Formats a stream-variant-aware cache key so different formats/bitrates (`itag`/`clen`)
     * of the same [videoId] never share or splice incompatible byte ranges.
     */
    fun cacheKey(
        videoId: String,
        streamUrl: String?,
    ): String {
        val variant = streamVariantSignature(streamUrl)
        return if (variant != null) "yt:$videoId:$variant" else cacheKey(videoId)
    }

    internal fun hasVerifiableStreamVariant(streamUrl: String?): Boolean = streamVariantSignature(streamUrl) != null

    internal fun streamVariantSignature(streamUrl: String?): String? {
        val parsed =
            streamUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.toHttpUrlOrNull()
                ?: return null
        val itag = parsed.queryParameter("itag")?.trim()?.takeIf { it.isNotEmpty() }
        val clen = parsed.queryParameter("clen")?.trim()?.takeIf { it.isNotEmpty() }
        if (itag == null && clen == null) return null
        return "${itag.orEmpty()}:${clen.orEmpty()}"
    }

    /**
     * Returns total cached bytes for [videoId] (and optional [streamUrl] variant) in [SimpleCache].
     */
    fun getCachedBytes(
        context: Context,
        videoId: String,
        streamUrl: String? = null,
    ): Long {
        if (videoId.isBlank()) return 0L
        val cache = getCache(context)
        val key = cacheKey(videoId, streamUrl)
        return cache.getCachedSpans(key).sumOf { it.length }
    }

    /**
     * Inspects the cache for [videoId] starting from offset 0. If contiguous cached bytes
     * matching [streamUrl]'s format variant are found, copies them into [destination].
     *
     * @return Number of contiguous bytes successfully copied from cache (0 if none or unverifiable).
     */
    fun copyCachedPrefixToFile(
        context: Context,
        videoId: String,
        destination: File,
        streamUrl: String? = null,
    ): Long {
        if (videoId.isBlank()) return 0L
        if (streamUrl != null && !hasVerifiableStreamVariant(streamUrl)) return 0L
        val cache = getCache(context)
        val key = cacheKey(videoId, streamUrl)
        val spans: Set<CacheSpan> = cache.getCachedSpans(key)
        if (spans.isEmpty()) return 0L

        // Find contiguous cached span starting at offset 0
        var contiguousLength = 0L
        val sortedSpans = spans.sortedBy { it.position }
        for (span in sortedSpans) {
            if (span.position <= contiguousLength) {
                val spanEnd = span.position + span.length
                if (spanEnd > contiguousLength) {
                    contiguousLength = spanEnd
                }
            } else {
                break
            }
        }

        if (contiguousLength <= 0L) return 0L

        val cacheDataSource =
            CacheDataSource
                .Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(null) // No network; cache-only
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()

        val dataSpec =
            DataSpec
                .Builder()
                .setUri("dummy://$key")
                .setKey(key)
                .setPosition(0L)
                .setLength(contiguousLength)
                .build()

        return try {
            cacheDataSource.open(dataSpec)
            val buffer = ByteArray(65536)
            var totalRead = 0L
            FileOutputStream(destination, false).use { out ->
                while (totalRead < contiguousLength) {
                    val toRead = minOf(buffer.size.toLong(), contiguousLength - totalRead).toInt()
                    val read = cacheDataSource.read(buffer, 0, toRead)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    totalRead += read
                }
                out.flush()
            }
            if (totalRead <= 0L) {
                runCatching { destination.delete() }
                0L
            } else {
                totalRead
            }
        } catch (_: Exception) {
            // Never resume from a partially copied or failed cache read.
            runCatching { destination.delete() }
            0L
        } finally {
            runCatching { cacheDataSource.close() }
        }
    }

    /**
     * Writes downloaded chunk bytes into [SimpleCache] under the stream variant key so streaming playback can use them.
     */
    fun writeChunkToCache(
        context: Context,
        videoId: String,
        position: Long,
        bytes: ByteArray,
        offset: Int,
        length: Int,
        streamUrl: String? = null,
    ) {
        if (videoId.isBlank() || length <= 0) return
        if (streamUrl != null && !hasVerifiableStreamVariant(streamUrl)) return
        val cache = getCache(context)
        val key = cacheKey(videoId, streamUrl)
        var cursorPos = position
        var cursorOff = offset
        var remaining = length
        while (remaining > 0) {
            val span =
                try {
                    cache.startReadWriteNonBlocking(key, cursorPos, remaining.toLong())
                } catch (_: Exception) {
                    null
                } ?: break

            val spanLen = span.length.coerceAtMost(remaining.toLong()).toInt()
            if (spanLen <= 0) {
                runCatching { cache.releaseHoleSpan(span) }
                break
            }

            try {
                if (!span.isCached) {
                    val sink =
                        CacheDataSink
                            .Factory()
                            .setCache(cache)
                            .createDataSink()

                    val dataSpec =
                        DataSpec
                            .Builder()
                            .setUri("dummy://$key")
                            .setKey(key)
                            .setPosition(cursorPos)
                            .setLength(spanLen.toLong())
                            .build()

                    sink.open(dataSpec)
                    try {
                        sink.write(bytes, cursorOff, spanLen)
                    } finally {
                        runCatching { sink.close() }
                    }
                }
            } catch (_: Exception) {
                // Cache write failure is non-fatal
                break
            } finally {
                runCatching { cache.releaseHoleSpan(span) }
            }
            cursorPos += spanLen
            cursorOff += spanLen
            remaining -= spanLen
        }
    }
}
