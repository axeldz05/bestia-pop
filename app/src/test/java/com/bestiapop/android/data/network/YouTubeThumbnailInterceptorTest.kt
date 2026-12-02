package com.bestiapop.android.data.network

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.test.core.app.ApplicationProvider
import coil.annotation.ExperimentalCoilApi
import coil.intercept.Interceptor
import coil.network.HttpException
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.request.SuccessResult
import coil.size.Size
import com.bestiapop.android.ui.components.artworkDiskCacheKey
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class YouTubeThumbnailInterceptorTest {
    @OptIn(ExperimentalCoilApi::class)
    private class FakeChain(
        override val request: ImageRequest,
        override val size: Size = Size.ORIGINAL,
        private val handler: (ImageRequest) -> ImageResult,
    ) : Interceptor.Chain {
        override fun withRequest(request: ImageRequest): Interceptor.Chain = FakeChain(request, size, handler)

        override fun withSize(size: Size): Interceptor.Chain = FakeChain(request, size, handler)

        override suspend fun proceed(request: ImageRequest): ImageResult = handler(request)
    }

    @Test
    fun extractVideoId_extractsIdFromVariousYouTubeUrls() {
        assertEquals("IB_gOayHumI", YouTubeThumbnailInterceptor.extractVideoId("https://i.ytimg.com/vi/IB_gOayHumI/hqdefault.jpg"))
        assertEquals("IB_gOayHumI", YouTubeThumbnailInterceptor.extractVideoId("https://i.ytimg.com/vi_webp/IB_gOayHumI/sddefault.webp"))
        assertEquals("IB_gOayHumI", YouTubeThumbnailInterceptor.extractVideoId("https://i.ytimg.com/vi/IB_gOayHumI/hq720.jpg?sqp=abc"))
        assertEquals(null, YouTubeThumbnailInterceptor.extractVideoId("https://api.deezer.com/images/123"))
    }

    @Test
    fun intercept_upgradesToMaxResWhenAvailable() =
        runBlocking {
            val interceptor = YouTubeThumbnailInterceptor()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val initialRequest =
                ImageRequest
                    .Builder(context)
                    .data("https://i.ytimg.com/vi/IB_gOayHumI/hqdefault.jpg")
                    .build()

            val attempts = mutableListOf<String>()
            val fakeChain =
                FakeChain(initialRequest) { req ->
                    val data = req.data as String
                    attempts.add(data)
                    if (data.contains("maxresdefault.jpg")) {
                        SuccessResult(ColorDrawable(Color.RED), req, coil.decode.DataSource.NETWORK)
                    } else {
                        ErrorResult(null, req, IllegalStateException("404"))
                    }
                }

            val result = interceptor.intercept(fakeChain)
            assertTrue(result is SuccessResult)
            assertEquals("https://i.ytimg.com/vi/IB_gOayHumI/maxresdefault.jpg", attempts.first())
        }

    @Test
    fun intercept_fallsBackToSdWhenMaxRes404s() =
        runBlocking {
            val interceptor = YouTubeThumbnailInterceptor()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val initialRequest =
                ImageRequest
                    .Builder(context)
                    .data("https://i.ytimg.com/vi/S0hi4qJLwCM/hqdefault.jpg")
                    .build()

            val attempts = mutableListOf<String>()
            val fakeChain =
                FakeChain(initialRequest) { req ->
                    val data = req.data as String
                    attempts.add(data)
                    if (data.contains("sddefault.jpg")) {
                        SuccessResult(ColorDrawable(Color.BLUE), req, coil.decode.DataSource.NETWORK)
                    } else {
                        ErrorResult(null, req, IllegalStateException("404"))
                    }
                }

            val result = interceptor.intercept(fakeChain)
            assertTrue(result is SuccessResult)
            assertEquals(
                listOf(
                    "https://i.ytimg.com/vi/S0hi4qJLwCM/maxresdefault.jpg",
                    "https://i.ytimg.com/vi/S0hi4qJLwCM/sddefault.jpg",
                ),
                attempts,
            )
        }

    @Test
    fun intercept_servesHqDirectlyForSmallThumbnailsWithoutProbingMaxRes() =
        runBlocking {
            val interceptor = YouTubeThumbnailInterceptor()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val smallRequest =
                ImageRequest
                    .Builder(context)
                    .data("https://i.ytimg.com/vi/IB_gOayHumI/hqdefault.jpg")
                    .size(144, 144)
                    .build()

            val attempts = mutableListOf<String>()
            val fakeChain =
                FakeChain(
                    request = smallRequest,
                    size = Size(coil.size.Dimension.Pixels(144), coil.size.Dimension.Pixels(144)),
                ) { req ->
                    val data = req.data as String
                    attempts.add(data)
                    SuccessResult(ColorDrawable(Color.GREEN), req, coil.decode.DataSource.NETWORK)
                }

            val result = interceptor.intercept(fakeChain)
            assertTrue(result is SuccessResult)
            assertEquals(listOf("https://i.ytimg.com/vi/IB_gOayHumI/hqdefault.jpg"), attempts)
        }

    @Test
    fun intercept_remembersMissingMaxResToAvoidRepeated404s() =
        runBlocking {
            val interceptor = YouTubeThumbnailInterceptor()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val request =
                ImageRequest
                    .Builder(context)
                    .data("https://i.ytimg.com/vi/XYZ12345678/hqdefault.jpg")
                    .build()

            val attempts = mutableListOf<String>()
            val fakeChain =
                FakeChain(request) { req ->
                    val data = req.data as String
                    attempts.add(data)
                    if (data.contains("hqdefault.jpg")) {
                        SuccessResult(ColorDrawable(Color.YELLOW), req, coil.decode.DataSource.NETWORK)
                    } else {
                        ErrorResult(null, req, IllegalStateException("404"))
                    }
                }

            // First call: probes maxres, sd, falls back to hq
            val res1 = interceptor.intercept(fakeChain)
            assertTrue(res1 is SuccessResult)
            assertTrue(attempts.contains("https://i.ytimg.com/vi/XYZ12345678/maxresdefault.jpg"))

            // Clear attempts and run again with the same request
            attempts.clear()
            val res2 = interceptor.intercept(fakeChain)
            assertTrue(res2 is SuccessResult)
            // Second call should skip maxresdefault because it was recorded as 404
            assertTrue(!attempts.contains("https://i.ytimg.com/vi/XYZ12345678/maxresdefault.jpg"))
        }

    @Test
    fun intercept_smallThumbnailFollowedByHero_upgradesHeroToMaxResWithoutBeingBlockedByHq() =
        runBlocking {
            val interceptor = YouTubeThumbnailInterceptor()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val videoId = "TEST_VID_12" // Exactly 11 chars for YouTube video ID

            // 1. Small thumbnail request
            val smallRequest =
                ImageRequest
                    .Builder(context)
                    .data("https://i.ytimg.com/vi/$videoId/hqdefault.jpg")
                    .size(144, 144)
                    .build()

            val smallAttempts = mutableListOf<String>()
            val smallChain =
                FakeChain(
                    request = smallRequest,
                    size = Size(coil.size.Dimension.Pixels(144), coil.size.Dimension.Pixels(144)),
                ) { req ->
                    val data = req.data as String
                    smallAttempts.add(data)
                    SuccessResult(ColorDrawable(Color.GREEN), req, coil.decode.DataSource.NETWORK)
                }

            val smallResult = interceptor.intercept(smallChain)
            assertTrue(smallResult is SuccessResult)
            assertEquals(listOf("https://i.ytimg.com/vi/$videoId/hqdefault.jpg"), smallAttempts)

            // 2. Large display request (hero view or player)
            val largeRequest =
                ImageRequest
                    .Builder(context)
                    .data("https://i.ytimg.com/vi/$videoId/hqdefault.jpg")
                    .size(1080, 1080)
                    .build()

            val largeAttempts = mutableListOf<String>()
            val largeChain =
                FakeChain(
                    request = largeRequest,
                    size = Size(coil.size.Dimension.Pixels(1080), coil.size.Dimension.Pixels(1080)),
                ) { req ->
                    val data = req.data as String
                    largeAttempts.add(data)
                    SuccessResult(ColorDrawable(Color.BLUE), req, coil.decode.DataSource.NETWORK)
                }

            val largeResult = interceptor.intercept(largeChain)
            assertTrue(largeResult is SuccessResult)
            // Must attempt maxresdefault for large view, not be blocked by small thumbnail's hqdefault
            assertEquals(listOf("https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"), largeAttempts)
        }

    @Test
    fun intercept_persistsHttp404MissesAcrossInterceptorInstances(): Unit =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            context
                .getSharedPreferences("yt_thumb_404_cache", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            val videoId = "PERSIST_404"
            val request =
                ImageRequest
                    .Builder(context)
                    .data("https://i.ytimg.com/vi/$videoId/hqdefault.jpg")
                    .build()

            val attempts = mutableListOf<String>()

            fun http404(req: ImageRequest): ErrorResult {
                val resp =
                    Response
                        .Builder()
                        .request(Request.Builder().url(req.data as String).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody())
                        .build()
                return ErrorResult(null, req, HttpException(resp))
            }

            val interceptor1 = YouTubeThumbnailInterceptor(context)
            interceptor1.intercept(
                FakeChain(request) { req ->
                    val data = req.data as String
                    attempts.add(data)
                    if (data.contains("hqdefault.jpg")) {
                        SuccessResult(ColorDrawable(Color.YELLOW), req, coil.decode.DataSource.NETWORK)
                    } else {
                        http404(req)
                    }
                },
            )
            assertEquals(3, attempts.size)

            attempts.clear()
            val interceptor2 = YouTubeThumbnailInterceptor(context)
            val res2 =
                interceptor2.intercept(
                    FakeChain(request) { req ->
                        val data = req.data as String
                        attempts.add(data)
                        SuccessResult(ColorDrawable(Color.YELLOW), req, coil.decode.DataSource.NETWORK)
                    },
                )
            assertTrue(res2 is SuccessResult)
            assertEquals(listOf("https://i.ytimg.com/vi/$videoId/hqdefault.jpg"), attempts)
            context
                .getSharedPreferences("yt_thumb_404_cache", Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }

    @Test
    fun artworkDiskCacheKey_isolatesSmallYouTubeThumbnailsFromHero() {
        val ytUrl = "https://i.ytimg.com/vi/IB_gOayHumI/hqdefault.jpg"
        val dzUrl = "https://cdn-images.dzcdn.net/images/cover/abc/500x500-000000-80-0-0.jpg"
        assertEquals("$ytUrl@thumb", artworkDiskCacheKey(ytUrl, 144))
        assertEquals(ytUrl, artworkDiskCacheKey(ytUrl, 600))
        assertEquals(dzUrl, artworkDiskCacheKey(dzUrl, 144))
    }

    @Test
    fun intercept_transientIoError_doesNotPoisonMemoryMissCache() =
        runBlocking {
            val interceptor = YouTubeThumbnailInterceptor()
            val context = ApplicationProvider.getApplicationContext<Context>()
            val request =
                ImageRequest
                    .Builder(context)
                    .data("https://i.ytimg.com/vi/TRANSIENT12/hqdefault.jpg")
                    .build()

            var failNetwork = true
            val attempts = mutableListOf<String>()
            val chain =
                FakeChain(request) { req ->
                    val data = req.data as String
                    attempts.add(data)
                    if (failNetwork) {
                        ErrorResult(null, req, java.io.IOException("timeout"))
                    } else {
                        SuccessResult(ColorDrawable(Color.GREEN), req, coil.decode.DataSource.NETWORK)
                    }
                }

            interceptor.intercept(chain)
            assertTrue(attempts.contains("https://i.ytimg.com/vi/TRANSIENT12/maxresdefault.jpg"))

            failNetwork = false
            attempts.clear()
            val res2 = interceptor.intercept(chain)
            assertTrue(res2 is SuccessResult)
            assertTrue(attempts.contains("https://i.ytimg.com/vi/TRANSIENT12/maxresdefault.jpg"))
        }
}
