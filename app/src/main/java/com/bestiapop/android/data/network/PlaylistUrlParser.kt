package com.bestiapop.android.data.network

import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.ParsedLinkTarget
import com.bestiapop.android.data.model.PlaylistPlatform
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.domain.util.parseFilenameMetadataHints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.Locale
import java.util.regex.Pattern

object PlaylistUrlParser {
    private val DIRECT_AUDIO_EXTENSIONS = setOf("mp3", "m4a", "flac", "ogg", "wav", "aac", "opus", "webm")

    private val SPOTIFY_PLAYLIST_PATTERN =
        Pattern.compile("""(?:spotify:playlist:|open\.spotify\.com/(?:[^/?#]+/)?playlist/)([a-zA-Z0-9]+)""")

    private val SPOTIFY_TRACK_PATTERN =
        Pattern.compile("""(?:spotify:track:|open\.spotify\.com/(?:[^/?#]+/)?track/)([a-zA-Z0-9]+)""")

    private val DEEZER_PLAYLIST_PATTERN =
        Pattern.compile("""deezer\.com/(?:[^/?#]+/)?playlist/(\d+)""")

    private val DEEZER_TRACK_PATTERN =
        Pattern.compile("""deezer\.com/(?:[^/?#]+/)?track/(\d+)""")

    private val YOUTUBE_PLAYLIST_PARAM_PATTERN =
        Pattern.compile("""[?&]list=([a-zA-Z0-9_-]+)""")

    fun parse(rawUrl: String): ParsedLinkTarget {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return ParsedLinkTarget.Unsupported(trimmed)
        val parsedHttp = trimmed.toHttpUrlOrNull()

        // 1. Check direct audio URLs (HTTPS only)
        val pathWithoutQuery = trimmed.substringBefore("?").substringBefore("#")
        val extension = pathWithoutQuery.substringAfterLast(".", "").lowercase()
        if (extension in DIRECT_AUDIO_EXTENSIONS && parsedHttp?.isHttps == true) {
            return ParsedLinkTarget.DirectAudio(trimmed)
        }

        // 2. Spotify (URI scheme or verified HTTPS host)
        val host = parsedHttp?.host?.lowercase(Locale.ROOT).orEmpty()
        val isSpotifySource =
            trimmed.startsWith("spotify:", ignoreCase = true) ||
                (parsedHttp?.isHttps == true && host == "open.spotify.com")
        if (isSpotifySource) {
            val spotifyPlaylistMatch = SPOTIFY_PLAYLIST_PATTERN.matcher(trimmed)
            if (spotifyPlaylistMatch.find()) {
                val id = spotifyPlaylistMatch.group(1).orEmpty()
                if (id.isNotBlank()) {
                    return ParsedLinkTarget.Playlist(PlaylistPlatform.SPOTIFY, id)
                }
            }

            val spotifyTrackMatch = SPOTIFY_TRACK_PATTERN.matcher(trimmed)
            if (spotifyTrackMatch.find()) {
                val id = spotifyTrackMatch.group(1).orEmpty()
                if (id.isNotBlank()) {
                    return ParsedLinkTarget.Track(PlaylistPlatform.SPOTIFY, id)
                }
            }
        }

        // 3. Deezer (verified HTTPS host)
        val isDeezerSource =
            parsedHttp?.isHttps == true && (host == "deezer.com" || host.endsWith(".deezer.com"))
        if (isDeezerSource) {
            val deezerPlaylistMatch = DEEZER_PLAYLIST_PATTERN.matcher(trimmed)
            if (deezerPlaylistMatch.find()) {
                val id = deezerPlaylistMatch.group(1).orEmpty()
                if (id.isNotBlank()) {
                    return ParsedLinkTarget.Playlist(PlaylistPlatform.DEEZER, id)
                }
            }

            val deezerTrackMatch = DEEZER_TRACK_PATTERN.matcher(trimmed)
            if (deezerTrackMatch.find()) {
                val id = deezerTrackMatch.group(1).orEmpty()
                if (id.isNotBlank()) {
                    return ParsedLinkTarget.Track(PlaylistPlatform.DEEZER, id)
                }
            }
        }

        // 4. YouTube / YouTube Music Playlist (treat auto-generated RD* mixes on watch URLs as single tracks)
        val isYoutubeHost = host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")
        if (parsedHttp?.isHttps == true && isYoutubeHost) {
            val listMatch = YOUTUBE_PLAYLIST_PARAM_PATTERN.matcher(trimmed)
            val listId = if (listMatch.find()) listMatch.group(1).orEmpty() else ""
            val ytId = YouTubeExtractor.extractYouTubeId(trimmed)
            val isExplicitPlaylistPath = trimmed.contains("/playlist", ignoreCase = true)
            val isAutoMixList = listId.startsWith("RD", ignoreCase = true)
            if (listId.isNotBlank() && (isExplicitPlaylistPath || ytId.isNullOrBlank() || !isAutoMixList)) {
                return ParsedLinkTarget.Playlist(PlaylistPlatform.YOUTUBE, listId)
            }

            // YouTube single track (/watch, /shorts, /live, youtu.be)
            if (!ytId.isNullOrBlank()) {
                return ParsedLinkTarget.Track(PlaylistPlatform.YOUTUBE, trimmed)
            }
        }

        return ParsedLinkTarget.Unsupported(trimmed)
    }

    private val KNOWN_SHORT_LINK_HOSTS =
        listOf(
            "spotify.link",
            "spotify.app.link",
            "deezer.page.link",
            "link.deezer.com",
        )

    /** Resolves filename hints for a direct audio link without losing display filename when untagged. */
    fun directAudioTrackIdentity(url: String): TrackIdentity {
        val rawName =
            url
                .substringBefore("?")
                .substringBefore("#")
                .substringAfterLast("/")
                .ifBlank { "Audio" }
        val fileName =
            runCatching {
                java.net.URLDecoder.decode(rawName.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(rawName)
        val baseName = fileName.substringBeforeLast(".").ifBlank { fileName }
        val hints = parseFilenameMetadataHints(baseName)
        val hasStructuredArtist = !hints.artist.isNullOrBlank()
        return TrackIdentity(
            title = if (hasStructuredArtist) hints.title?.takeIf { it.isNotBlank() } ?: fileName else fileName,
            artist = hints.artist?.takeIf { it.isNotBlank() } ?: "Audio",
            album = "",
            trackNumber = hints.trackNumber ?: 0,
        )
    }

    /** Resolves a single-track target (Spotify/Deezer/YouTube) into metadata ready for preview or download. */
    suspend fun resolveTrackIdentity(target: ParsedLinkTarget.Track): Result<TrackIdentity> =
        when (target.platform) {
            PlaylistPlatform.SPOTIFY -> SpotifyPlaylistExtractor.fetchTrack(target.trackIdOrUrl)
            PlaylistPlatform.DEEZER -> DeezerPlaylistExtractor.fetchTrack(target.trackIdOrUrl)
            PlaylistPlatform.YOUTUBE -> YouTubeExtractor.fetchVideoIdentity(target.trackIdOrUrl)
        }.map { identity ->
            if (identity.artist.isBlank()) {
                identity.copy(artist = target.platform.displayName)
            } else {
                identity
            }
        }

    /** Builds an [OnlineCatalogTrack] preserving direct stream/YouTube URLs while using catalog search for Spotify/Deezer. */
    fun buildLinkCatalogTrack(
        identity: TrackIdentity,
        platform: PlaylistPlatform?,
        sourceUrl: String,
    ): OnlineCatalogTrack {
        val cleanSource = sourceUrl.trim()
        val ytId =
            if (platform == PlaylistPlatform.YOUTUBE && cleanSource.isNotBlank()) {
                YouTubeExtractor.extractYouTubeId(cleanSource)
            } else {
                null
            }
        val useDirectSource =
            cleanSource.isNotBlank() &&
                (platform == null || platform == PlaylistPlatform.YOUTUBE)
        val audioQueryOrUrl =
            when {
                useDirectSource -> cleanSource
                identity.artist.isNotBlank() && identity.title.isNotBlank() -> "${identity.artist} ${identity.title}"
                else -> cleanSource.ifBlank { identity.title }
            }
        return OnlineCatalogTrack
            .fromUrl(
                url = audioQueryOrUrl,
                provider = platform?.displayName ?: "Direct",
                title = identity.title,
                artist = identity.artist,
            ).copy(
                id = ytId ?: audioQueryOrUrl,
                identity = identity,
            )
    }

    fun isKnownShortLink(url: String): Boolean {
        val parsed = url.trim().toHttpUrlOrNull() ?: return false
        if (!parsed.isHttps) return false
        val host = parsed.host.lowercase(Locale.ROOT)
        return host in KNOWN_SHORT_LINK_HOSTS
    }

    /**
     * Resolves short links (like spotify.link or deezer.page.link) by following HTTP redirects.
     */
    suspend fun resolveAndParse(
        rawUrl: String,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    ): ParsedLinkTarget {
        val initial = parse(rawUrl)
        if (initial !is ParsedLinkTarget.Unsupported) return initial

        val trimmed = rawUrl.trim()
        if (!isKnownShortLink(trimmed)) return initial

        return withContext(dispatcher) {
            try {
                val request =
                    Request
                        .Builder()
                        .url(trimmed)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                        .build()

                HttpClients.api.newCall(request).execute().use { response ->
                    val finalUrl = response.request.url.toString()
                    parse(finalUrl)
                }
            } catch (_: Exception) {
                initial
            }
        }
    }
}
