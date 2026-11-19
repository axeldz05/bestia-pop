package com.bestiapop.android.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackIdentityArtworkTest {
    @Test
    fun isLocalArtworkUri_detectsLocalSchemesCorrectly() {
        assertTrue(isLocalArtworkUri("file:///data/user/0/com.bestiapop/files/covers/1.jpg"))
        assertTrue(isLocalArtworkUri("file:/storage/emulated/0/Music/cover.png"))
        assertTrue(isLocalArtworkUri("/storage/emulated/0/Music/cover.jpg"))
        assertTrue(isLocalArtworkUri("/data/user/0/cover.jpg"))
        assertTrue(isLocalArtworkUri("content://media/external/audio/albumart/42"))

        assertFalse(isLocalArtworkUri("https://e-cdns-images.dzcdn.net/images/cover/1.jpg"))
        assertFalse(isLocalArtworkUri("http://example.com/cover.jpg"))
        assertFalse(isLocalArtworkUri("https://i.ytimg.com/vi/abc/hqdefault.jpg"))
        assertFalse(isLocalArtworkUri(null))
        assertFalse(isLocalArtworkUri(""))
        assertFalse(isLocalArtworkUri("   "))
    }

    @Test
    fun isYouTubeArtworkUri_identifiesYouTubeDomains() {
        assertTrue(isYouTubeArtworkUri("https://i.ytimg.com/vi/abc/hqdefault.jpg"))
        assertTrue(isYouTubeArtworkUri("https://img.youtube.com/vi/xyz/default.jpg"))

        assertFalse(isYouTubeArtworkUri("https://e-cdns-images.dzcdn.net/cover.jpg"))
        assertFalse(isYouTubeArtworkUri("file:///covers/1.jpg"))
        assertFalse(isYouTubeArtworkUri(null))
        assertFalse(isYouTubeArtworkUri(""))
    }

    @Test
    fun firstArtworkUri_prioritizesLocalOverRemoteAndCatalogOverYouTube() {
        val emptyTracks = emptyList<TrackIdentity>()
        assertNull(emptyTracks.firstArtworkUri())

        val noArtTracks =
            listOf(
                TrackIdentity(title = "T1", artist = "A", artworkUri = null),
                TrackIdentity(title = "T2", artist = "A", artworkUri = "   "),
            )
        assertNull(noArtTracks.firstArtworkUri())

        val catalogTrack = TrackIdentity(title = "T1", artist = "A", artworkUri = "https://catalog.com/art.jpg")
        val ytTrack = TrackIdentity(title = "T2", artist = "A", artworkUri = "https://i.ytimg.com/vi/vid/hqdefault.jpg")
        val localTrack1 = TrackIdentity(title = "T3", artist = "A", artworkUri = "file:///local/cover1.jpg")
        val localTrack2 = TrackIdentity(title = "T4", artist = "A", artworkUri = "/storage/cover2.jpg")

        // Only YouTube
        assertEquals("https://i.ytimg.com/vi/vid/hqdefault.jpg", listOf(ytTrack).firstArtworkUri())

        // Catalog preferred over YouTube even if YouTube is first
        assertEquals("https://catalog.com/art.jpg", listOf(ytTrack, catalogTrack).firstArtworkUri())

        // Local preferred over Catalog and YouTube even if local is at the end
        assertEquals("file:///local/cover1.jpg", listOf(ytTrack, catalogTrack, localTrack1).firstArtworkUri())
        assertEquals("file:///local/cover1.jpg", listOf(catalogTrack, ytTrack, localTrack1).firstArtworkUri())

        // First local is returned when multiple locals exist
        assertEquals("file:///local/cover1.jpg", listOf(catalogTrack, localTrack1, localTrack2).firstArtworkUri())
        assertEquals("/storage/cover2.jpg", listOf(localTrack2, localTrack1).firstArtworkUri())
    }
}
