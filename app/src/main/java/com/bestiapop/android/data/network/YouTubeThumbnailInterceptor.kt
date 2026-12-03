package com.bestiapop.android.data.network

import android.content.Context
import coil.intercept.Interceptor
import coil.network.HttpException
import coil.request.ErrorResult
import coil.request.ImageResult
import coil.request.SuccessResult
import coil.size.Dimension
import com.bestiapop.android.data.preferences.TtlNegativeCacheStore

/**
 * Coil interceptor that automatically manages YouTube thumbnail resolutions.
 *
 * For small list/grid items (dimensions <= 512px), requests `hqdefault.jpg` (480x360) directly.
 * This eliminates wasteful 1080p downloads and repeated 404 round trips for list/grid icons.
 *
 * For large views (heroes, full-screen player), probes higher resolutions
 * (maxresdefault.jpg 1920x1080 -> sddefault.jpg 640x480 -> hqdefault.jpg 480x360)
 * and persists HTTP 404/410 misses across restarts to prevent redundant probes.
 */
class YouTubeThumbnailInterceptor(
    context: Context? = null,
    private val isMetered: () -> Boolean = { false },
) : Interceptor {
    private val cacheLock = Any()
    private val missStore = context?.let { TtlNegativeCacheStore(it, "yt_thumb_404_cache") }
    private val highResUrlCache =
        object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_THUMB_CACHE_ENTRIES
        }
    private val missingMaxResVideoIds =
        object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > MAX_THUMB_CACHE_ENTRIES
        }
    private val missingSdVideoIds =
        object : LinkedHashMap<String, Boolean>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > MAX_THUMB_CACHE_ENTRIES
        }

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data as? String ?: return chain.proceed(request)
        if (!url.contains("i.ytimg.com/vi/") && !url.contains("i.ytimg.com/vi_webp/")) {
            return chain.proceed(request)
        }

        val videoId = extractVideoId(url) ?: return chain.proceed(request)

        val size = chain.size
        val widthPx = (size.width as? Dimension.Pixels)?.px
        val heightPx = (size.height as? Dimension.Pixels)?.px
        val isSmallThumbnail = widthPx != null && heightPx != null && widthPx <= SMALL_THUMB_MAX_PX && heightPx <= SMALL_THUMB_MAX_PX

        if (isSmallThumbnail || isMetered()) {
            val hqUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            if (url == hqUrl) {
                return chain.proceed(request)
            }
            val hqRequest = request.newBuilder().data(hqUrl).build()
            val hqResult = chain.proceed(hqRequest)
            return if (hqResult is SuccessResult) hqResult else chain.proceed(request)
        }

        // For large displays / hero views: use cached confirmed high-res URL if present
        val cachedHighRes = synchronized(cacheLock) { highResUrlCache[videoId] }
        if (cachedHighRes != null) {
            val upgradedRequest = request.newBuilder().data(cachedHighRes).build()
            val result = chain.proceed(upgradedRequest)
            if (result is SuccessResult) return result
            synchronized(cacheLock) { highResUrlCache.remove(videoId) }
        }

        // Try maxresdefault first if not previously missed
        if (!isResolutionMissed(videoId, MAXRES_PREFIX, missingMaxResVideoIds)) {
            val maxResUrl = "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"
            val maxResRequest = request.newBuilder().data(maxResUrl).build()
            val maxResResult = chain.proceed(maxResRequest)
            if (maxResResult is SuccessResult) {
                synchronized(cacheLock) { highResUrlCache[videoId] = maxResUrl }
                return maxResResult
            }
            if (maxResResult is ErrorResult) {
                recordResolutionMiss(videoId, MAXRES_PREFIX, missingMaxResVideoIds, maxResResult)
            }
        }

        // Try sddefault next (640x480) if not previously missed
        if (!isResolutionMissed(videoId, SD_PREFIX, missingSdVideoIds)) {
            val sdUrl = "https://i.ytimg.com/vi/$videoId/sddefault.jpg"
            val sdRequest = request.newBuilder().data(sdUrl).build()
            val sdResult = chain.proceed(sdRequest)
            if (sdResult is SuccessResult) {
                synchronized(cacheLock) { highResUrlCache[videoId] = sdUrl }
                return sdResult
            }
            if (sdResult is ErrorResult) {
                recordResolutionMiss(videoId, SD_PREFIX, missingSdVideoIds, sdResult)
            }
        }

        // Fall back to hqdefault (480x360, guaranteed by YouTube CDN)
        val hqUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        if (url == hqUrl) {
            return chain.proceed(request)
        }
        val hqRequest = request.newBuilder().data(hqUrl).build()
        val hqResult = chain.proceed(hqRequest)
        return if (hqResult is SuccessResult) hqResult else chain.proceed(request)
    }

    private fun isResolutionMissed(
        videoId: String,
        prefix: String,
        inMemory: LinkedHashMap<String, Boolean>,
    ): Boolean {
        if (synchronized(cacheLock) { inMemory.containsKey(videoId) }) return true
        val persistedMiss = missStore?.isMiss("$prefix:$videoId") == true
        if (persistedMiss) {
            synchronized(cacheLock) { inMemory[videoId] = true }
        }
        return persistedMiss
    }

    private fun recordResolutionMiss(
        videoId: String,
        prefix: String,
        inMemory: LinkedHashMap<String, Boolean>,
        errorResult: ErrorResult,
    ) {
        val throwable = errorResult.throwable
        if (throwable is java.io.IOException) return
        val httpCode = (throwable as? HttpException)?.response?.code
        if (httpCode != null && (httpCode == 408 || httpCode == 429 || httpCode >= 500)) return
        synchronized(cacheLock) { inMemory[videoId] = true }
        if (httpCode != null && httpCode in 400..499) {
            missStore?.markMisses(listOf("$prefix:$videoId"))
        }
    }

    companion object {
        private const val MAX_THUMB_CACHE_ENTRIES = 512
        private const val SMALL_THUMB_MAX_PX = 512
        private const val MAXRES_PREFIX = "maxres"
        private const val SD_PREFIX = "sd"
        private val YT_THUMB_REGEX = Regex("""/vi(?:_webp)?/([a-zA-Z0-9_-]{11})/""")

        fun extractVideoId(url: String): String? = YT_THUMB_REGEX.find(url)?.groupValues?.getOrNull(1)
    }
}
