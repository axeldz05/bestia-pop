package com.bestiapop.android.data.network

import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageResult
import coil.request.SuccessResult
import coil.size.Dimension
import java.util.concurrent.ConcurrentHashMap

/**
 * Coil interceptor that automatically manages YouTube thumbnail resolutions.
 *
 * For small list/grid items (dimensions <= 480px), requests `hqdefault.jpg` (480x360) directly.
 * This eliminates wasteful 1080p downloads (~1MB) and repeated 404 round trips for list icons.
 *
 * For large views (heroes, full-screen player), probes higher resolutions
 * (maxresdefault.jpg 1920x1080 -> sddefault.jpg 640x480 -> hqdefault.jpg 480x360)
 * and caches missing resolutions to prevent redundant 404 calls.
 */
class YouTubeThumbnailInterceptor : Interceptor {
    private val highResUrlCache = ConcurrentHashMap<String, String>()
    private val missingMaxResVideoIds = ConcurrentHashMap.newKeySet<String>()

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
        val isSmallThumbnail = widthPx != null && heightPx != null && widthPx <= 480 && heightPx <= 480

        if (isSmallThumbnail) {
            val hqUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            if (url == hqUrl) {
                return chain.proceed(request)
            }
            val hqRequest = request.newBuilder().data(hqUrl).build()
            val hqResult = chain.proceed(hqRequest)
            return if (hqResult is SuccessResult) hqResult else chain.proceed(request)
        }

        // For large displays / hero views: use cached confirmed high-res URL if present
        val cachedHighRes = highResUrlCache[videoId]
        if (cachedHighRes != null) {
            val upgradedRequest = request.newBuilder().data(cachedHighRes).build()
            val result = chain.proceed(upgradedRequest)
            if (result is SuccessResult) return result
            highResUrlCache.remove(videoId)
        }

        // Try maxresdefault first if not previously 404'd
        if (!missingMaxResVideoIds.contains(videoId)) {
            val maxResUrl = "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"
            val maxResRequest = request.newBuilder().data(maxResUrl).build()
            val maxResResult = chain.proceed(maxResRequest)
            if (maxResResult is SuccessResult) {
                highResUrlCache[videoId] = maxResUrl
                return maxResResult
            }
            if (maxResResult is ErrorResult) {
                missingMaxResVideoIds.add(videoId)
            }
        }

        // Try sddefault next (640x480)
        val sdUrl = "https://i.ytimg.com/vi/$videoId/sddefault.jpg"
        val sdRequest = request.newBuilder().data(sdUrl).build()
        val sdResult = chain.proceed(sdRequest)
        if (sdResult is SuccessResult) {
            highResUrlCache[videoId] = sdUrl
            return sdResult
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

    companion object {
        private val YT_THUMB_REGEX = Regex("""/vi(?:_webp)?/([a-zA-Z0-9_-]{11})/""")

        fun extractVideoId(url: String): String? = YT_THUMB_REGEX.find(url)?.groupValues?.getOrNull(1)
    }
}
