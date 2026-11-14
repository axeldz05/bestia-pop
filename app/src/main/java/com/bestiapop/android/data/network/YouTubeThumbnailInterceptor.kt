package com.bestiapop.android.data.network

import coil.intercept.Interceptor
import coil.request.ImageResult
import coil.request.SuccessResult
import java.util.concurrent.ConcurrentHashMap

/**
 * Coil interceptor that automatically upgrades YouTube thumbnail URLs to the highest available resolution
 * (maxresdefault.jpg 1920x1080 -> sddefault.jpg 640x480 -> hqdefault.jpg 480x360).
 *
 * Confirmed highest available resolutions are cached per videoId to eliminate repeated 404 round trips.
 */
class YouTubeThumbnailInterceptor : Interceptor {
    private val bestUrlCache = ConcurrentHashMap<String, String>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data as? String ?: return chain.proceed(request)
        if (!url.contains("i.ytimg.com/vi/") && !url.contains("i.ytimg.com/vi_webp/")) {
            return chain.proceed(request)
        }

        val videoId = extractVideoId(url) ?: return chain.proceed(request)
        val cachedBest = bestUrlCache[videoId]
        if (cachedBest != null) {
            val upgradedRequest = request.newBuilder().data(cachedBest).build()
            val result = chain.proceed(upgradedRequest)
            if (result is SuccessResult) return result
            bestUrlCache.remove(videoId)
        }

        // Try maxresdefault first (1920x1080)
        val maxResUrl = "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"
        val maxResRequest = request.newBuilder().data(maxResUrl).build()
        val maxResResult = chain.proceed(maxResRequest)
        if (maxResResult is SuccessResult) {
            bestUrlCache[videoId] = maxResUrl
            return maxResResult
        }

        // Try sddefault next (640x480)
        val sdUrl = "https://i.ytimg.com/vi/$videoId/sddefault.jpg"
        val sdRequest = request.newBuilder().data(sdUrl).build()
        val sdResult = chain.proceed(sdRequest)
        if (sdResult is SuccessResult) {
            bestUrlCache[videoId] = sdUrl
            return sdResult
        }

        // Fall back to hqdefault (480x360, guaranteed by YouTube CDN)
        val hqUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        bestUrlCache[videoId] = hqUrl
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
