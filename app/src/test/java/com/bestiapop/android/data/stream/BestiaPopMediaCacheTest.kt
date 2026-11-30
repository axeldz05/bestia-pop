package com.bestiapop.android.data.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BestiaPopMediaCacheTest {
    @Test
    fun cacheKey_formatsDeterministicKey() {
        assertEquals("yt:abc123xyz", BestiaPopMediaCache.cacheKey("abc123xyz"))
        assertEquals("yt:some-video-id", BestiaPopMediaCache.cacheKey("some-video-id"))
    }

    @Test
    fun cacheKey_withStreamUrl_separatesDifferentFormatsAndLengths() {
        val m4aUrl = "https://rr1.googlevideo.com/videoplayback?itag=140&clen=3400000"
        val webmUrl = "https://rr1.googlevideo.com/videoplayback?itag=251&clen=4100000"
        val mirrorM4aUrl = "https://rr2.googlevideo.com/videoplayback?itag=140&clen=3400000&expire=999"

        val keyA = BestiaPopMediaCache.cacheKey("vid1", m4aUrl)
        val keyB = BestiaPopMediaCache.cacheKey("vid1", webmUrl)
        val keyAMirror = BestiaPopMediaCache.cacheKey("vid1", mirrorM4aUrl)

        assertEquals("yt:vid1:140:3400000", keyA)
        assertEquals("yt:vid1:251:4100000", keyB)
        assertEquals(keyA, keyAMirror)
        assertNotEquals(keyA, keyB)
    }

    @Test
    fun hasVerifiableStreamVariant_requiresItagOrClen() {
        assertTrue(BestiaPopMediaCache.hasVerifiableStreamVariant("https://rr1.googlevideo.com/videoplayback?itag=140"))
        assertTrue(BestiaPopMediaCache.hasVerifiableStreamVariant("https://rr1.googlevideo.com/videoplayback?clen=1024"))
        assertFalse(BestiaPopMediaCache.hasVerifiableStreamVariant("https://example.com/audio.m4a"))
        assertFalse(BestiaPopMediaCache.hasVerifiableStreamVariant(null))
    }
}
