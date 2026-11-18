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
}
