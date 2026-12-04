package com.bestiapop.android.service

import android.app.Application
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.TrackIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@UnstableApi
class UserAgentMediaSourceFactoryTest {
    @Test
    fun unresolvedRemotePlaceholder_createMediaSourceDoesNotThrow() {
        val remote =
            PlayableItem.remoteFrom(
                identity = TrackIdentity(title = "Preview", artist = "Artist"),
                youtubeQueryOrId = "Artist Preview",
            )
        val mediaItem = PlaybackMediaItemCodec.encode(remote) { error("local unused") }
        assertEquals(Uri.EMPTY, mediaItem.localConfiguration?.uri)
        val factory = UserAgentMediaSourceFactory(ApplicationProvider.getApplicationContext())
        val source = factory.createMediaSource(mediaItem)
        assertNotNull(source)
        assertEquals(0, factory.remoteFactoryCount())
    }

    @Test
    fun localUri_bypassesRemoteFactoryAndReusesLocalFactory() {
        val factory = UserAgentMediaSourceFactory(ApplicationProvider.getApplicationContext())

        val localItem1 =
            androidx.media3.common.MediaItem
                .Builder()
                .setMediaId("local:1")
                .setUri(Uri.parse("content://media/external/audio/media/1"))
                .build()

        val localItem2 =
            androidx.media3.common.MediaItem
                .Builder()
                .setMediaId("local:2")
                .setUri(Uri.parse("file:///storage/emulated/0/Music/song.mp3"))
                .build()

        val source1 = factory.createMediaSource(localItem1)
        val source2 = factory.createMediaSource(localItem2)

        assertNotNull(source1)
        assertNotNull(source2)
        assertEquals(0, factory.remoteFactoryCount())
    }

    @Test
    fun remoteUri_reusesRemoteFactoryAcrossTracksWithSameUserAgent() {
        val factory = UserAgentMediaSourceFactory(ApplicationProvider.getApplicationContext())

        val remoteItem1 =
            androidx.media3.common.MediaItem
                .Builder()
                .setMediaId("remote:1")
                .setUri(Uri.parse("https://rr1---sn.googlevideo.com/videoplayback?id=1"))
                .setStreamPlaybackTag(StreamPlaybackTag(userAgent = "CustomUA/1.0", videoId = "vid1"))
                .build()

        val remoteItem2 =
            androidx.media3.common.MediaItem
                .Builder()
                .setMediaId("remote:2")
                .setUri(Uri.parse("https://rr2---sn.googlevideo.com/videoplayback?id=2"))
                .setStreamPlaybackTag(StreamPlaybackTag(userAgent = "CustomUA/1.0", videoId = "vid2"))
                .build()

        val source1 = factory.createMediaSource(remoteItem1)
        assertEquals(1, factory.remoteFactoryCount())

        val source2 = factory.createMediaSource(remoteItem2)
        assertEquals(1, factory.remoteFactoryCount())

        assertNotNull(source1)
        assertNotNull(source2)
    }

    @Test
    fun remoteUri_createsSeparateFactoryForDifferentUserAgents() {
        val factory = UserAgentMediaSourceFactory(ApplicationProvider.getApplicationContext())

        val remoteItem1 =
            androidx.media3.common.MediaItem
                .Builder()
                .setMediaId("remote:1")
                .setUri(Uri.parse("https://rr1---sn.googlevideo.com/videoplayback?id=1"))
                .setStreamPlaybackTag(StreamPlaybackTag(userAgent = "UA1", videoId = "vid1"))
                .build()

        val remoteItem2 =
            androidx.media3.common.MediaItem
                .Builder()
                .setMediaId("remote:2")
                .setUri(Uri.parse("https://rr2---sn.googlevideo.com/videoplayback?id=2"))
                .setStreamPlaybackTag(StreamPlaybackTag(userAgent = "UA2", videoId = "vid2"))
                .build()

        factory.createMediaSource(remoteItem1)
        assertEquals(1, factory.remoteFactoryCount())

        factory.createMediaSource(remoteItem2)
        assertEquals(2, factory.remoteFactoryCount())
    }

    @Test
    fun boundGoogleVideoRequest_blocksRemoteHttpWhenOfflineModeEnabled() {
        val prev = com.bestiapop.android.data.network.HttpClients.isOfflineMode
        try {
            com.bestiapop.android.data.network.HttpClients.isOfflineMode = { true }
            val remoteSpec =
                androidx.media3.datasource.DataSpec
                    .Builder()
                    .setUri("https://rr1---sn.googlevideo.com/videoplayback?clen=1000")
                    .build()
            val error =
                org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                    boundGoogleVideoRequest(remoteSpec)
                }
            assertEquals(com.bestiapop.android.data.model.OfflineMessages.blockedByUser, error.message)
        } finally {
            com.bestiapop.android.data.network.HttpClients.isOfflineMode = prev
        }
    }

    @Test
    fun dynamicMeteredLoadControl_adaptsBufferProfileWhenNetworkChanges() {
        var metered = false
        val loadControl = DynamicMeteredLoadControl(isMetered = { metered })
        val timeline =
            androidx.media3.exoplayer.source.SinglePeriodTimeline(
                180_000_000L,
                true,
                false,
                false,
                null,
                androidx.media3.common.MediaItem
                    .fromUri("https://example.com/a.m4a"),
            )
        val periodId =
            androidx.media3.exoplayer.source.MediaSource
                .MediaPeriodId(timeline.getUidOfPeriod(0))
        loadControl.onPrepared(androidx.media3.exoplayer.analytics.PlayerId.UNSET)
        // At 12s buffered: unmetered (min 15s) starts/continues loading; metered (min 10s) does not.
        val params12s =
            androidx.media3.exoplayer.LoadControl.Parameters(
                androidx.media3.exoplayer.analytics.PlayerId.UNSET,
                timeline,
                periodId,
                0L,
                12_000_000L,
                1.0f,
                true,
                false,
                androidx.media3.common.C.TIME_UNSET,
                androidx.media3.common.C.TIME_UNSET,
            )
        org.junit.Assert.assertTrue(loadControl.shouldContinueLoading(params12s))
        metered = true
        org.junit.Assert.assertFalse(loadControl.shouldContinueLoading(params12s))
    }

    @Test
    fun googleVideoBoundedDataSource_reportsFullClenAndReadsTailByteWithoutTruncation() {
        val payload = ByteArray(100) { (it % 127).toByte() }
        val openedSpecs = mutableListOf<androidx.media3.datasource.DataSpec>()
        val fakeUpstream =
            object : androidx.media3.datasource.DataSource {
                private var currentSpec: androidx.media3.datasource.DataSpec? = null
                private var cursor = 0
                private var remaining = 0

                override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit

                override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                    openedSpecs += dataSpec
                    currentSpec = dataSpec
                    cursor = dataSpec.position.toInt()
                    remaining =
                        if (dataSpec.length == androidx.media3.common.C.LENGTH_UNSET.toLong()) {
                            payload.size - cursor
                        } else {
                            dataSpec.length.toInt()
                        }
                    return remaining.toLong()
                }

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    if (remaining <= 0) return androidx.media3.common.C.RESULT_END_OF_INPUT
                    val count = minOf(length, remaining)
                    System.arraycopy(payload, cursor, buffer, offset, count)
                    cursor += count
                    remaining -= count
                    return count
                }

                override fun getUri(): Uri? = currentSpec?.uri

                override fun close() {
                    currentSpec = null
                }
            }

        val boundedSource = GoogleVideoBoundedDataSource(fakeUpstream)
        val spec =
            androidx.media3.datasource.DataSpec
                .Builder()
                .setUri("https://rr1---sn.googlevideo.com/videoplayback?itag=140&clen=${payload.size}")
                .build()

        val reportedLength = boundedSource.open(spec)
        assertEquals(payload.size.toLong(), reportedLength)

        val readBack = java.io.ByteArrayOutputStream()
        val buf = ByteArray(32)
        while (true) {
            val n = boundedSource.read(buf, 0, buf.size)
            if (n == androidx.media3.common.C.RESULT_END_OF_INPUT) break
            readBack.write(buf, 0, n)
        }
        boundedSource.close()

        org.junit.Assert.assertArrayEquals(payload, readBack.toByteArray())
        assertEquals(2, openedSpecs.size)
        assertEquals(0L, openedSpecs[0].position)
        assertEquals(payload.size.toLong() - 1L, openedSpecs[0].length)
        assertEquals(payload.size.toLong() - 1L, openedSpecs[1].position)
        assertEquals(1L, openedSpecs[1].length)
    }

    @Test
    fun evictTruncatedEntryIfNeeded_removesShortEntryAndKeepsCompleteEntry() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val cache = com.bestiapop.android.data.stream.BestiaPopMediaCache.getCache(context)
        val shortKey = "yt:short_test:140:100"
        val fullKey = "yt:full_test:140:100"
        cache.removeResource(shortKey)
        cache.removeResource(fullKey)
        com.bestiapop.android.data.stream.BestiaPopMediaCache.writeChunkToCache(
            context = context,
            videoId = "short_test",
            position = 0L,
            bytes = byteArrayOf(1, 2, 3),
            offset = 0,
            length = 3,
            streamUrl = "https://rr1.googlevideo.com/videoplayback?itag=140&clen=100",
        )
        com.bestiapop.android.data.stream.BestiaPopMediaCache.writeChunkToCache(
            context = context,
            videoId = "full_test",
            position = 0L,
            bytes = byteArrayOf(1, 2, 3),
            offset = 0,
            length = 3,
            streamUrl = "https://rr1.googlevideo.com/videoplayback?itag=140&clen=100",
        )

        cache.applyContentMetadataMutations(
            shortKey,
            androidx.media3.datasource.cache.ContentMetadataMutations().apply {
                androidx.media3.datasource.cache.ContentMetadataMutations
                    .setContentLength(this, 99L)
            },
        )
        cache.applyContentMetadataMutations(
            fullKey,
            androidx.media3.datasource.cache.ContentMetadataMutations().apply {
                androidx.media3.datasource.cache.ContentMetadataMutations
                    .setContentLength(this, 100L)
            },
        )

        com.bestiapop.android.data.stream.BestiaPopMediaCache
            .evictTruncatedEntryIfNeeded(context, shortKey, 100L)
        com.bestiapop.android.data.stream.BestiaPopMediaCache
            .evictTruncatedEntryIfNeeded(context, fullKey, 100L)

        assertEquals(
            androidx.media3.common.C.LENGTH_UNSET.toLong(),
            androidx.media3.datasource.cache.ContentMetadata
                .getContentLength(cache.getContentMetadata(shortKey)),
        )
        assertEquals(
            100L,
            androidx.media3.datasource.cache.ContentMetadata
                .getContentLength(cache.getContentMetadata(fullKey)),
        )
        cache.removeResource(fullKey)
    }
}
