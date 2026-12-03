package com.bestiapop.android.data.network

import com.bestiapop.android.data.model.ParsedLinkTarget
import com.bestiapop.android.data.model.PlaylistPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistUrlParserTest {
    @Test
    fun parse_youtubePlaylist_detectsPlatformAndId() {
        val url = "https://www.youtube.com/playlist?list=PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Playlist)
        val playlist = parsed as ParsedLinkTarget.Playlist
        assertEquals(PlaylistPlatform.YOUTUBE, playlist.platform)
        assertEquals("PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj", playlist.playlistId)
    }

    @Test
    fun parse_youtubeMusicPlaylist_detectsPlatformAndId() {
        val url = "https://music.youtube.com/playlist?list=PLrEnWoR732-DNr5wF87lPj_5Qx81Y7y6U&si=abcdef"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Playlist)
        val playlist = parsed as ParsedLinkTarget.Playlist
        assertEquals(PlaylistPlatform.YOUTUBE, playlist.platform)
        assertEquals("PLrEnWoR732-DNr5wF87lPj_5Qx81Y7y6U", playlist.playlistId)
    }

    @Test
    fun parse_youtubeVideo_detectsTrack() {
        val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Track)
        val track = parsed as ParsedLinkTarget.Track
        assertEquals(PlaylistPlatform.YOUTUBE, track.platform)
    }

    @Test
    fun parse_spotifyPlaylist_detectsPlatformAndId() {
        val url = "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=123456"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Playlist)
        val playlist = parsed as ParsedLinkTarget.Playlist
        assertEquals(PlaylistPlatform.SPOTIFY, playlist.platform)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", playlist.playlistId)
    }

    @Test
    fun parse_spotifyPlaylist_withLocaleInPath_detectsId() {
        val url = "https://open.spotify.com/intl-es/playlist/37i9dQZF1DXcBWIGoYBM5M"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Playlist)
        val playlist = parsed as ParsedLinkTarget.Playlist
        assertEquals(PlaylistPlatform.SPOTIFY, playlist.platform)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", playlist.playlistId)
    }

    @Test
    fun parse_spotifyUri_detectsId() {
        val uri = "spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"
        val parsed = PlaylistUrlParser.parse(uri)
        assertTrue(parsed is ParsedLinkTarget.Playlist)
        val playlist = parsed as ParsedLinkTarget.Playlist
        assertEquals(PlaylistPlatform.SPOTIFY, playlist.platform)
        assertEquals("37i9dQZF1DXcBWIGoYBM5M", playlist.playlistId)
    }

    @Test
    fun parse_spotifyTrack_detectsTrack() {
        val url = "https://open.spotify.com/track/11hcBLPtbMp4aQI6zGQLub?si=789"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Track)
        val track = parsed as ParsedLinkTarget.Track
        assertEquals(PlaylistPlatform.SPOTIFY, track.platform)
        assertEquals("11hcBLPtbMp4aQI6zGQLub", track.trackIdOrUrl)
    }

    @Test
    fun parse_deezerPlaylist_detectsPlatformAndId() {
        val url = "https://www.deezer.com/playlist/30595446"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Playlist)
        val playlist = parsed as ParsedLinkTarget.Playlist
        assertEquals(PlaylistPlatform.DEEZER, playlist.platform)
        assertEquals("30595446", playlist.playlistId)
    }

    @Test
    fun parse_deezerPlaylist_withLocale_detectsId() {
        val url = "https://www.deezer.com/es/playlist/30595446"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Playlist)
        val playlist = parsed as ParsedLinkTarget.Playlist
        assertEquals(PlaylistPlatform.DEEZER, playlist.platform)
        assertEquals("30595446", playlist.playlistId)
    }

    @Test
    fun parse_deezerTrack_detectsTrack() {
        val url = "https://www.deezer.com/track/3135556"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Track)
        val track = parsed as ParsedLinkTarget.Track
        assertEquals(PlaylistPlatform.DEEZER, track.platform)
        assertEquals("3135556", track.trackIdOrUrl)
    }

    @Test
    fun parse_directAudioUrl_detectsDirectAudio() {
        val url = "https://example.com/audio/song.mp3"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.DirectAudio)
        assertEquals(url, (parsed as ParsedLinkTarget.DirectAudio).url)
    }

    @Test
    fun parse_unsupportedUrl_returnsUnsupported() {
        val url = "https://unknownservice.com/playlist/123"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue(parsed is ParsedLinkTarget.Unsupported)
    }

    @Test
    fun parse_youtubeAutoMixOnWatchUrl_treatsAsSingleTrack() {
        val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=RDdQw4w9WgXcQ"
        val parsed = PlaylistUrlParser.parse(url)
        assertTrue("Expected Track for RD mix on watch URL, got $parsed", parsed is ParsedLinkTarget.Track)
        assertEquals(PlaylistPlatform.YOUTUBE, (parsed as ParsedLinkTarget.Track).platform)
    }

    @Test
    fun parse_youtubeExplicitPlaylistWithRd_orWatchWithPl_treatsAsPlaylist() {
        val explicitRd = PlaylistUrlParser.parse("https://www.youtube.com/playlist?list=RDCLAK5uy_n9Fbdw7e6ap-98_A-8JYBmPv64v-Uaq1g")
        val watchWithPl = PlaylistUrlParser.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PLMC9KNkIncKtPzgY-5rmhvj7fax8fdxoj")
        assertTrue(explicitRd is ParsedLinkTarget.Playlist)
        assertTrue(watchWithPl is ParsedLinkTarget.Playlist)
    }

    @Test
    fun parse_youtubeShortsAndLive_detectTrack() {
        val shorts = PlaylistUrlParser.parse("https://www.youtube.com/shorts/dQw4w9WgXcQ")
        val live = PlaylistUrlParser.parse("https://www.youtube.com/live/dQw4w9WgXcQ")
        assertTrue(shorts is ParsedLinkTarget.Track)
        assertTrue(live is ParsedLinkTarget.Track)
        assertEquals("dQw4w9WgXcQ", YouTubeExtractor.extractYouTubeId("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", YouTubeExtractor.extractYouTubeId("https://www.youtube.com/live/dQw4w9WgXcQ"))
    }

    @Test
    fun isKnownShortLink_recognizesDeezerAndSpotifyShortDomains() {
        assertTrue(PlaylistUrlParser.isKnownShortLink("https://link.deezer.com/s/31AbCdEf"))
        assertTrue(PlaylistUrlParser.isKnownShortLink("https://spotify.app.link/abc"))
        assertTrue(PlaylistUrlParser.isKnownShortLink("https://spotify.link/abc"))
        assertTrue(!PlaylistUrlParser.isKnownShortLink("http://spotify.link/abc"))
        assertTrue(!PlaylistUrlParser.isKnownShortLink("https://evil.com/spotify.link"))
        assertTrue(PlaylistUrlParser.parse("http://example.com/audio/song.mp3") is ParsedLinkTarget.Unsupported)
        assertTrue(PlaylistUrlParser.parse("https://evil.com/watch?v=dQw4w9WgXcQ&youtube.com") is ParsedLinkTarget.Unsupported)
    }

    @Test
    fun directAudioTrackIdentity_and_buildLinkCatalogTrack_preserveDirectUrlAndHints() {
        val identity = PlaylistUrlParser.directAudioTrackIdentity("https://example.com/audio/Artist%20-%20Song.mp3")
        assertTrue(identity.artist.isNotBlank())
        assertTrue(identity.title.isNotBlank())

        val directTrack =
            PlaylistUrlParser.buildLinkCatalogTrack(
                identity = PlaylistUrlParser.directAudioTrackIdentity("https://example.com/audio/test.mp3"),
                platform = null,
                sourceUrl = "https://example.com/audio/test.mp3",
            )
        assertEquals("https://example.com/audio/test.mp3", directTrack.audioUrl)

        val spotifyTrack =
            PlaylistUrlParser.buildLinkCatalogTrack(
                identity =
                    com.bestiapop.android.data.model.TrackIdentity(
                        title = "One More Time",
                        artist = "Daft Punk",
                    ),
                platform = PlaylistPlatform.SPOTIFY,
                sourceUrl = "https://open.spotify.com/track/123",
            )
        assertEquals("Daft Punk One More Time", spotifyTrack.audioUrl)
    }

    @Test
    fun parse_rejectsSpoofedHostsAndInsecureUrlsForSpotifyAndDeezer() {
        assertTrue(
            PlaylistUrlParser.parse("https://evil.com/open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M") is ParsedLinkTarget.Unsupported,
        )
        assertTrue(PlaylistUrlParser.parse("http://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M") is ParsedLinkTarget.Unsupported)
        assertTrue(PlaylistUrlParser.parse("https://evil.com/deezer.com/playlist/30595446") is ParsedLinkTarget.Unsupported)
        assertTrue(PlaylistUrlParser.parse("http://www.deezer.com/track/30595446") is ParsedLinkTarget.Unsupported)
    }
}
