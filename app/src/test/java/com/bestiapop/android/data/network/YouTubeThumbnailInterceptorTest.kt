package com.bestiapop.android.data.network

import android.app.Application
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.test.core.app.ApplicationProvider
import coil.annotation.ExperimentalCoilApi
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.request.SuccessResult
import coil.size.Size
import kotlinx.coroutines.runBlocking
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
}
