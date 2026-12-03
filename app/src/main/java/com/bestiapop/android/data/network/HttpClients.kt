package com.bestiapop.android.data.network

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Cache
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.brotli.BrotliInterceptor
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One connection pool, dispatcher and DNS cache for the whole app. Every module derives from these
 * with `newBuilder()` instead of building its own client — there were six independent ones (seven at
 * runtime, since the WiFi server builds its own [com.bestiapop.android.data.repository.MusicRepository]).
 *
 * `callTimeout` is the reason this exists beyond pooling: none of the old clients set it, so a
 * response that trickles bytes slower than the read timeout could hang a request indefinitely.
 */
object HttpClients {
    private const val HTTP_CACHE_SIZE_BYTES = 25L * 1024 * 1024 // 25 MB

    @Volatile
    var isOfflineMode: () -> Boolean = { false }

    private val offlineInterceptor =
        Interceptor { chain ->
            if (isOfflineMode()) {
                throw IOException(com.bestiapop.android.data.model.OfflineMessages.blockedByUser)
            }
            chain.proceed(chain.request())
        }

    private val baseBuilder: OkHttpClient.Builder =
        OkHttpClient
            .Builder()
            .addInterceptor(offlineInterceptor)
            .addInterceptor(BrotliInterceptor)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(5, 30, TimeUnit.SECONDS))

    /** Catalog / API calls: short, bounded end to end, with HTTP disk caching when initialized. */
    var api: OkHttpClient = baseBuilder.build()
        private set

    /** Image loader calls: shares pool/timeouts without double-writing Coil images into [api]'s JSON cache. */
    var images: OkHttpClient = baseBuilder.build()
        private set

    /**
     * Byte transfers (audio download, APK update). No overall call cap — a large file legitimately
     * takes minutes — but a stalled socket still trips the read timeout.
     */
    var transfer: OkHttpClient =
        api
            .newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        private set

    /**
     * Installs an on-disk HTTP cache (RFC 7234) for API responses.
     * Safe to call from [com.bestiapop.android.BestiaPopApplication.onCreate].
     */
    fun initialize(context: Context) {
        try {
            val cacheDir = File(context.cacheDir, "http_api_cache")
            val cache = Cache(cacheDir, HTTP_CACHE_SIZE_BYTES)
            val uncached = baseBuilder.build()
            images = uncached
            api = uncached.newBuilder().cache(cache).build()
            transfer =
                uncached
                    .newBuilder()
                    .callTimeout(0, TimeUnit.MILLISECONDS)
                    .readTimeout(5, TimeUnit.MINUTES)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()
        } catch (_: Exception) {
        }
    }

    /**
     * Evicts idle sockets from connection pools to free kernel/network buffers when the app
     * goes to the background or enters low-memory states.
     */
    fun evictIdleConnections() {
        try {
            api.connectionPool.evictAll()
            images.connectionPool.evictAll()
            transfer.connectionPool.evictAll()
        } catch (_: Exception) {
        }
    }
}

/**
 * OkHttp's blocking execute is not coroutine-aware. Keep cancellation wired to [Call.cancel]
 * for the entire response-body read so cancelling a coroutine closes the socket immediately.
 */
internal suspend fun <T> Call.useCancellable(block: (Response) -> T): T =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        try {
            val value = execute().use(block)
            continuation.resume(value)
        } catch (error: Throwable) {
            continuation.resumeWithException(error)
        }
    }
