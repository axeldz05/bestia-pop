package com.bestiapop.android.data.network

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HttpClientsTest {
    @Test
    fun initialize_attachesHttpCacheToApiOnlyAndAdvertisesBrotli() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        HttpClients.initialize(context)

        assertNotNull(HttpClients.api.cache)
        assertNull(HttpClients.images.cache)

        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val req = Request.Builder().url(server.url("/ping")).build()
            HttpClients.api.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            val recorded = server.takeRequest()
            val encoding = recorded.getHeader("Accept-Encoding").orEmpty()
            assertTrue(encoding.contains("br"))
            assertTrue(encoding.contains("gzip"))
        } finally {
            server.shutdown()
        }
    }
}
