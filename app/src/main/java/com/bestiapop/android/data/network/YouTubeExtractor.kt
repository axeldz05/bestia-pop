package com.bestiapop.android.data.network

import android.content.Context
import androidx.core.content.edit
import com.bestiapop.android.BuildConfig
import com.bestiapop.android.data.model.CatalogPlaylist
import com.bestiapop.android.data.model.CatalogTrackCandidate
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.model.toCatalogTrack
import com.bestiapop.android.data.model.youtubeSearchQuery
import com.bestiapop.android.data.util.CrashReporter
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.TrackMatchKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.Reader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

data class YouTubeStreamResult(
    val identity: TrackIdentity,
    val videoId: String,
    val audioUrl: String,
    val userAgent: String,
    val clientName: String = "VISIONOS",
    val clientProfileKey: String = clientName,
    val isCompactMetered: Boolean = false,
) : TrackMeta by identity {
    companion object {
        /** L2: flat stream construction (identity is Level 1). */
        operator fun invoke(
            videoId: String,
            title: String,
            artist: String = "",
            artworkUrl: String? = null,
            durationMs: Long = 0L,
            audioUrl: String,
            userAgent: String,
            clientName: String = "VISIONOS",
        ): YouTubeStreamResult =
            YouTubeStreamResult(
                identity =
                    TrackIdentity(
                        title = title,
                        artist = artist,
                        artworkUri = artworkUrl,
                        durationMs = durationMs,
                    ),
                videoId = videoId,
                audioUrl = audioUrl,
                userAgent = userAgent,
                clientName = clientName,
            )
    }
}

sealed class YouTubeExtractResult {
    data class Success(
        val result: YouTubeStreamResult,
    ) : YouTubeExtractResult()

    data class Error(
        val message: String,
    ) : YouTubeExtractResult()
}

internal data class YouTubeEndpoints(
    val webBaseUrl: String = "https://www.youtube.com",
    val googleApiBaseUrl: String = "https://youtubei.googleapis.com",
)

internal class JsonStreamReader(
    reader: Reader,
) : AutoCloseable {
    private val reader = if (reader is BufferedReader) reader else BufferedReader(reader, 8192)
    private val buffer = CharArray(8192)
    private var pos = 0
    private var limit = 0
    private var eof = false

    private fun fillBuffer(): Boolean {
        if (eof) return false
        limit = reader.read(buffer)
        pos = 0
        if (limit <= 0) {
            eof = true
            return false
        }
        return true
    }

    fun nextChar(): Int {
        if (pos >= limit && !fillBuffer()) return -1
        return buffer[pos++].code
    }

    fun peekChar(): Int {
        if (pos >= limit && !fillBuffer()) return -1
        return buffer[pos].code
    }

    fun skipWhitespace(): Int {
        while (true) {
            val c = peekChar()
            if (c == -1) return -1
            if (c != ' '.code && c != '\t'.code && c != '\r'.code && c != '\n'.code) {
                return c
            }
            pos++
        }
    }

    fun hasNext(): Boolean {
        var c = skipWhitespace()
        if (c == ','.code) {
            nextChar()
            c = skipWhitespace()
        }
        return c != -1 && c != '}'.code && c != ']'.code
    }

    fun readString(): String {
        skipWhitespace()
        val quote = nextChar()
        if (quote != '"'.code) return ""
        val sb = StringBuilder()
        while (true) {
            val c = nextChar()
            if (c == -1 || c == '"'.code) break
            if (c == '\\'.code) {
                when (val esc = nextChar()) {
                    '"'.code -> {
                        sb.append('"')
                    }

                    '\\'.code -> {
                        sb.append('\\')
                    }

                    '/'.code -> {
                        sb.append('/')
                    }

                    'b'.code -> {
                        sb.append('\b')
                    }

                    'f'.code -> {
                        sb.append('\u000C')
                    }

                    'n'.code -> {
                        sb.append('\n')
                    }

                    'r'.code -> {
                        sb.append('\r')
                    }

                    't'.code -> {
                        sb.append('\t')
                    }

                    'u'.code -> {
                        var u = 0
                        for (i in 0 until 4) {
                            val hex = nextChar()
                            u = (u shl 4) or Character.digit(hex, 16)
                        }
                        sb.append(u.toChar())
                    }

                    else -> {
                        if (esc != -1) sb.append(esc.toChar())
                    }
                }
            } else {
                sb.append(c.toChar())
            }
        }
        return sb.toString()
    }

    fun skipValue() {
        val c = skipWhitespace()
        if (c == -1) return
        when (c) {
            '{'.code -> {
                skipComposite('{'.code, '}'.code)
            }

            '['.code -> {
                skipComposite('['.code, ']'.code)
            }

            '"'.code -> {
                readString()
            }

            else -> {
                while (true) {
                    val p = peekChar()
                    if (p == -1 || p == ','.code || p == '}'.code || p == ']'.code ||
                        p == ' '.code || p == '\t'.code || p == '\r'.code || p == '\n'.code
                    ) {
                        break
                    }
                    pos++
                }
            }
        }
    }

    private fun skipComposite(
        openChar: Int,
        closeChar: Int,
    ) {
        nextChar() // consume opening
        var depth = 1
        var inString = false
        var escaped = false
        while (depth > 0) {
            val c = nextChar()
            if (c == -1) break
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\'.code) {
                    escaped = true
                } else if (c == '"'.code) {
                    inString = false
                }
            } else {
                when (c) {
                    '"'.code -> inString = true
                    openChar -> depth++
                    closeChar -> depth--
                }
            }
        }
    }

    fun readSubtreeJson(): String {
        val c = skipWhitespace()
        if (c != '{'.code && c != '['.code) {
            skipValue()
            return ""
        }
        val openChar = c
        val closeChar = if (c == '{'.code) '}'.code else ']'.code
        val sb = StringBuilder()
        sb.append(nextChar().toChar()) // consume opening
        var depth = 1
        var inString = false
        var escaped = false
        while (depth > 0) {
            val ch = nextChar()
            if (ch == -1) break
            sb.append(ch.toChar())
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\'.code) {
                    escaped = true
                } else if (ch == '"'.code) {
                    inString = false
                }
            } else {
                when (ch) {
                    '"'.code -> inString = true
                    openChar -> depth++
                    closeChar -> depth--
                }
            }
        }
        return sb.toString()
    }

    override fun close() {
        reader.close()
    }
}

internal fun extractSearchItemObjects(
    reader: Reader,
    maxItems: Int = 25,
    stopAfterFirstNonEmptySection: Boolean = false,
    onVisitorData: ((String) -> Unit)? = null,
    itemPredicate: (JSONObject) -> Boolean = { true },
    onEachItem: (JSONObject) -> Unit,
) {
    JsonStreamReader(reader).use { json ->
        if (json.skipWhitespace() != '{'.code) return
        json.nextChar() // consume {
        var count = 0
        while (json.hasNext()) {
            val key = json.readString()
            json.skipWhitespace()
            if (json.peekChar() == ':'.code) json.nextChar()
            when {
                key == "responseContext" && onVisitorData != null -> {
                    val ctxJson = json.readSubtreeJson()
                    val visitorData =
                        runCatching { JSONObject(ctxJson).optString("visitorData") }
                            .getOrNull()
                            ?.takeIf { it.isNotBlank() }
                    if (visitorData != null) {
                        onVisitorData(visitorData)
                    }
                }

                key == "contents" -> {
                    count +=
                        parseStreamingContents(
                            json = json,
                            remainingLimit = maxItems - count,
                            stopAfterFirstNonEmptySection = stopAfterFirstNonEmptySection,
                            itemPredicate = itemPredicate,
                            onEachItem = onEachItem,
                        )
                    if (count >= maxItems) break
                }

                else -> {
                    json.skipValue()
                }
            }
        }
    }
}

private fun parseStreamingContents(
    json: JsonStreamReader,
    remainingLimit: Int,
    stopAfterFirstNonEmptySection: Boolean,
    itemPredicate: (JSONObject) -> Boolean,
    onEachItem: (JSONObject) -> Unit,
): Int {
    if (json.skipWhitespace() != '{'.code) {
        json.skipValue()
        return 0
    }
    json.nextChar() // consume {
    var emitted = 0
    while (json.hasNext()) {
        val key = json.readString()
        json.skipWhitespace()
        if (json.peekChar() == ':'.code) json.nextChar()
        when (key) {
            "sectionListRenderer" -> {
                emitted +=
                    parseStreamingSectionList(
                        json = json,
                        remainingLimit = remainingLimit - emitted,
                        stopAfterFirstNonEmptySection = stopAfterFirstNonEmptySection,
                        itemPredicate = itemPredicate,
                        onEachItem = onEachItem,
                    )
                if (emitted >= remainingLimit) break
            }

            "twoColumnSearchResultsRenderer" -> {
                emitted +=
                    parseStreamingTwoColumn(
                        json = json,
                        remainingLimit = remainingLimit - emitted,
                        stopAfterFirstNonEmptySection = stopAfterFirstNonEmptySection,
                        itemPredicate = itemPredicate,
                        onEachItem = onEachItem,
                    )
                if (emitted >= remainingLimit) break
            }

            else -> {
                json.skipValue()
            }
        }
    }
    if (json.skipWhitespace() == '}'.code) json.nextChar()
    return emitted
}

private fun parseStreamingTwoColumn(
    json: JsonStreamReader,
    remainingLimit: Int,
    stopAfterFirstNonEmptySection: Boolean,
    itemPredicate: (JSONObject) -> Boolean,
    onEachItem: (JSONObject) -> Unit,
): Int {
    if (json.skipWhitespace() != '{'.code) {
        json.skipValue()
        return 0
    }
    json.nextChar()
    var emitted = 0
    while (json.hasNext()) {
        val key = json.readString()
        json.skipWhitespace()
        if (json.peekChar() == ':'.code) json.nextChar()
        if (key == "primaryContents" && json.skipWhitespace() == '{'.code) {
            emitted +=
                parseStreamingPrimaryContents(
                    json = json,
                    remainingLimit = remainingLimit - emitted,
                    stopAfterFirstNonEmptySection = stopAfterFirstNonEmptySection,
                    itemPredicate = itemPredicate,
                    onEachItem = onEachItem,
                )
            if (emitted >= remainingLimit) break
        } else {
            json.skipValue()
        }
    }
    if (json.skipWhitespace() == '}'.code) json.nextChar()
    return emitted
}

private fun parseStreamingPrimaryContents(
    json: JsonStreamReader,
    remainingLimit: Int,
    stopAfterFirstNonEmptySection: Boolean,
    itemPredicate: (JSONObject) -> Boolean,
    onEachItem: (JSONObject) -> Unit,
): Int {
    json.nextChar()
    var emitted = 0
    while (json.hasNext()) {
        val key = json.readString()
        json.skipWhitespace()
        if (json.peekChar() == ':'.code) json.nextChar()
        if (key == "sectionListRenderer") {
            emitted +=
                parseStreamingSectionList(
                    json = json,
                    remainingLimit = remainingLimit - emitted,
                    stopAfterFirstNonEmptySection = stopAfterFirstNonEmptySection,
                    itemPredicate = itemPredicate,
                    onEachItem = onEachItem,
                )
            if (emitted >= remainingLimit) break
        } else {
            json.skipValue()
        }
    }
    if (json.skipWhitespace() == '}'.code) json.nextChar()
    return emitted
}

private fun parseStreamingSectionList(
    json: JsonStreamReader,
    remainingLimit: Int,
    stopAfterFirstNonEmptySection: Boolean,
    itemPredicate: (JSONObject) -> Boolean,
    onEachItem: (JSONObject) -> Unit,
): Int {
    if (json.skipWhitespace() != '{'.code) {
        json.skipValue()
        return 0
    }
    json.nextChar()
    var emitted = 0
    while (json.hasNext()) {
        val key = json.readString()
        json.skipWhitespace()
        if (json.peekChar() == ':'.code) json.nextChar()
        if (key == "contents" && json.skipWhitespace() == '['.code) {
            json.nextChar() // consume [
            while (json.hasNext()) {
                val before = emitted
                emitted += parseStreamingSection(json, remainingLimit - emitted, itemPredicate, onEachItem)
                if (stopAfterFirstNonEmptySection && emitted > before) {
                    while (json.hasNext()) {
                        json.skipValue()
                    }
                    break
                }
                if (emitted >= remainingLimit) {
                    while (json.hasNext()) {
                        json.skipValue()
                    }
                    break
                }
            }
            if (json.skipWhitespace() == ']'.code) json.nextChar()
        } else {
            json.skipValue()
        }
    }
    if (json.skipWhitespace() == '}'.code) json.nextChar()
    return emitted
}

private fun parseStreamingSection(
    json: JsonStreamReader,
    remainingLimit: Int,
    itemPredicate: (JSONObject) -> Boolean,
    onEachItem: (JSONObject) -> Unit,
): Int {
    if (json.skipWhitespace() != '{'.code) {
        json.skipValue()
        return 0
    }
    json.nextChar()
    var emitted = 0
    while (json.hasNext()) {
        val key = json.readString()
        json.skipWhitespace()
        if (json.peekChar() == ':'.code) json.nextChar()
        if (key == "itemSectionRenderer" && json.skipWhitespace() == '{'.code) {
            emitted += parseStreamingItemSection(json, remainingLimit - emitted, itemPredicate, onEachItem)
            if (emitted >= remainingLimit) break
        } else {
            json.skipValue()
        }
    }
    if (json.skipWhitespace() == '}'.code) json.nextChar()
    return emitted
}

private fun parseStreamingItemSection(
    json: JsonStreamReader,
    remainingLimit: Int,
    itemPredicate: (JSONObject) -> Boolean,
    onEachItem: (JSONObject) -> Unit,
): Int {
    json.nextChar() // consume {
    var emitted = 0
    while (json.hasNext()) {
        val key = json.readString()
        json.skipWhitespace()
        if (json.peekChar() == ':'.code) json.nextChar()
        if (key == "contents" && json.skipWhitespace() == '['.code) {
            json.nextChar() // consume [
            while (json.hasNext()) {
                if (emitted >= remainingLimit) {
                    json.skipValue()
                    continue
                }
                val itemJson = json.readSubtreeJson()
                if (itemJson.isNotBlank()) {
                    try {
                        val obj = JSONObject(itemJson)
                        if (itemPredicate(obj)) {
                            onEachItem(obj)
                            emitted++
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            if (json.skipWhitespace() == ']'.code) json.nextChar()
        } else {
            json.skipValue()
        }
    }
    if (json.skipWhitespace() == '}'.code) json.nextChar()
    return emitted
}

object YouTubeExtractor {
    fun videoThumbnailUrl(videoId: String): String = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

    /**
     * Lightweight single-video metadata lookup via YouTube oEmbed so pasted watch/shorts/live
     * links get a parsed artist and title before entering download preflight.
     */
    suspend fun fetchVideoIdentity(urlOrId: String): Result<TrackIdentity> =
        withContext(Dispatchers.IO) {
            runCatching {
                val videoId =
                    extractYouTubeId(urlOrId)
                        ?: throw IllegalArgumentException("URL de YouTube inválida")
                val watchUrl = "https://www.youtube.com/watch?v=$videoId"
                val oembedUrl =
                    "https://www.youtube.com/oembed?url=" +
                        java.net.URLEncoder.encode(watchUrl, "UTF-8") +
                        "&format=json"
                val request = Request.Builder().url(oembedUrl).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@runCatching TrackIdentity(
                            title = videoId,
                            artist = "YouTube",
                            album = "",
                            artworkUri = videoThumbnailUrl(videoId),
                        )
                    }
                    val json = JSONObject(response.body?.string().orEmpty())
                    val rawTitle = json.optString("title").ifBlank { videoId }
                    val rawAuthor = json.optString("author_name").ifBlank { "YouTube" }
                    val (title, artist) = formatTitleAndArtist(rawTitle, rawAuthor)
                    val thumb =
                        json
                            .optString("thumbnail_url")
                            .takeIf { it.isNotBlank() }
                            ?: videoThumbnailUrl(videoId)
                    TrackIdentity(
                        title = title.ifBlank { videoId },
                        artist = artist.ifBlank { "YouTube" },
                        album = "",
                        artworkUri = thumb,
                    )
                }
            }
        }

    private val defaultClient =
        HttpClients.api
            .newBuilder()
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

    @Volatile
    private var client: OkHttpClient = defaultClient

    @Volatile
    private var endpoints = YouTubeEndpoints()

    private data class TimedCacheEntry<T>(
        val value: T,
        val cachedAtMs: Long,
    )

    private val searchCache = java.util.concurrent.ConcurrentHashMap<String, TimedCacheEntry<List<ParsedHit>>>()
    private val playlistSearchCache = java.util.concurrent.ConcurrentHashMap<String, TimedCacheEntry<List<CatalogPlaylist>>>()

    private const val SEARCH_CACHE_TTL_MS = 15 * 60 * 1000L
    private const val VISITOR_DATA_TTL_MS = 30 * 60 * 1000L
    private const val MAX_SEARCH_CACHE_ENTRIES = 100
    private const val METERED_STREAM_MAX_BITRATE_BPS = 160_000
    private const val VISITOR_DATA_PREFS = "youtube_extractor_cache"
    private const val PREF_VISITOR_DATA = "visitor_data"
    private const val PREF_VISITOR_DATA_AT = "visitor_data_at"
    private const val VIDEO_SEARCH_PARAMS = "EgIQAQ%3D%3D"
    private const val SEARCH_FIELDS_PROJECTION =
        "responseContext.visitorData," +
            "contents.sectionListRenderer.contents.itemSectionRenderer.contents(videoRenderer,compactVideoRenderer)"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var isMeteredNetwork: () -> Boolean = { false }

    private val visitorDataLock = Any()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun <T> pruneTimedCache(cache: java.util.concurrent.ConcurrentHashMap<String, TimedCacheEntry<T>>) {
        val now = System.currentTimeMillis()
        cache.entries.removeIf { now - it.value.cachedAtMs > SEARCH_CACHE_TTL_MS }
        while (cache.size >= MAX_SEARCH_CACHE_ENTRIES) {
            val oldestKey = cache.entries.minByOrNull { it.value.cachedAtMs }?.key ?: break
            cache.remove(oldestKey)
        }
    }

    fun clearSearchCaches() {
        searchCache.clear()
        playlistSearchCache.clear()
    }

    internal fun configureForTest(
        http: OkHttpClient,
        endpoints: YouTubeEndpoints,
    ) {
        client = http
        this.endpoints = endpoints
        appContext = null
        isMeteredNetwork = { false }
        cachedVisitorData = null
        clearSearchCaches()
    }

    internal fun resetTestOverrides() {
        client = defaultClient
        endpoints = YouTubeEndpoints()
        appContext = null
        isMeteredNetwork = { false }
        cachedVisitorData = null
        resetClientCooldowns()
        clearSearchCaches()
    }

    private fun endpoint(
        baseUrl: String,
        pathAndQuery: String,
    ): String = "${baseUrl.trimEnd('/')}/${pathAndQuery.trimStart('/')}"

    data class ClientProfile(
        val name: String,
        val version: String,
        val apiKey: String,
        val userAgent: String,
        val clientId: String,
        val osName: String,
        val osVersion: String,
        val extraContextJson: String?,
        val profileKey: String = name,
    )

    // yt-dlp: TVHTML5 7.x is SABR-only; 5.x still returns HTTPS URLs without PO token.
    private val TV_DOWNGRADED =
        ClientProfile(
            name = "TVHTML5",
            version = "5.20260707",
            apiKey = "",
            userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
            clientId = "7",
            osName = "TV",
            osVersion = "5.0",
            extraContextJson = null,
            profileKey = "TVHTML5_5",
        )

    private val TV_EMBED =
        ClientProfile(
            name = "TVHTML5",
            version = "7.20260707.07.00",
            apiKey = "",
            userAgent =
                "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), " +
                    "Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)",
            clientId = "7",
            osName = "TV",
            osVersion = "7.0",
            extraContextJson = null,
            profileKey = "TVHTML5_7",
        )

    private val VISION_OS =
        ClientProfile(
            name = "VISIONOS",
            version = "1.02",
            apiKey = "",
            userAgent =
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                    "(KHTML, like Gecko) Version/26.0 Safari/605.1.15",
            clientId = "101",
            osName = "visionOS",
            osVersion = "26.5.23O471",
            extraContextJson = """{"deviceMake":"Apple","deviceModel":"RealityDevice17,1"}""",
        )

    private val ANDROID_MUSIC =
        ClientProfile(
            name = "ANDROID_MUSIC",
            version = "7.27.52",
            apiKey = BuildConfig.YOUTUBE_ANDROID_MUSIC_API_KEY,
            userAgent = "com.google.android.apps.youtube.music/7.27.52 (Linux; U; Android 14)",
            clientId = "21",
            osName = "Android",
            osVersion = "14",
            extraContextJson = """{"androidSdkVersion":34}""",
        )

    private val ANDROID_MAIN =
        ClientProfile(
            name = "ANDROID",
            version = "21.26.364",
            apiKey = BuildConfig.YOUTUBE_ANDROID_MAIN_API_KEY,
            userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
            clientId = "3",
            osName = "Android",
            osVersion = "11",
            extraContextJson = """{"androidSdkVersion":30}""",
        )

    // All audio-only clients are attempted first to preserve minimal bandwidth (~3-4MB).
    // ANDROID_MAIN is the last resort (fallback on CDN 403/410; provides muxed format 18 AAC).
    private val AUDIO_CLIENTS = listOf(VISION_OS, TV_DOWNGRADED, ANDROID_MUSIC, TV_EMBED, ANDROID_MAIN)

    private val clientCooldowns = java.util.concurrent.ConcurrentHashMap<String, Long>()
    const val DEFAULT_CLIENT_COOLDOWN_MS = 30 * 60 * 1000L

    fun reportClientHttpFailure(
        clientName: String,
        httpCode: Int,
    ) {
        if (httpCode == 403 || httpCode == 410) {
            clientCooldowns[clientName] = System.currentTimeMillis() + DEFAULT_CLIENT_COOLDOWN_MS
        }
    }

    fun resetClientCooldowns() {
        clientCooldowns.clear()
    }

    fun isClientOnCooldown(clientName: String): Boolean {
        val expiry = clientCooldowns[clientName] ?: return false
        if (System.currentTimeMillis() > expiry) {
            clientCooldowns.remove(clientName)
            return false
        }
        return true
    }

    private fun isClientProfileOnCooldown(profile: ClientProfile): Boolean =
        isClientOnCooldown(profile.name) || isClientOnCooldown(profile.profileKey)

    internal fun setClientCooldownForTest(
        clientName: String,
        expiryEpochMs: Long,
    ) {
        clientCooldowns[clientName] = expiryEpochMs
    }

    private val AUDIO_ONLY_TITLE =
        Regex(
            """(?i)(?:\b(?:official\s+)?audio\b|\baudio\s+oficial\b|\báudio\s+oficial\b)""",
        )
    private val LYRICS_TITLE = Regex("""(?i)\b(?:lyrics?|letra(?:s)?)\b""")
    private val VISUALIZER_TITLE = Regex("""(?i)\bvisuali[sz]er\b""")
    private val MUSIC_VIDEO_TITLE =
        Regex(
            """(?i)(?:official\s+(?:music\s+)?video|music\s*video|\bm\s*/\s*v\b|\bmv\b|\(video\)|\[video\])""",
        )
    private val LIVE_TITLE = Regex("""(?i)\b(?:live|concert|performance|session)\b""")
    private val COVER_OR_NOISE_TITLE =
        Regex(
            """(?i)\b(?:cover|karaoke|react(?:ion)?s?|mashup)\b""",
        )
    private val ISRC_REGEX = Regex("""^[A-Z]{2}[A-Z0-9]{3}\d{7}$""")
    private val SNIPPET_OR_PART_TITLE =
        Regex(
            """(?i)\b(?:(?:best|end|intro|first|second)\s+part|looped?|loop|parts?|snippet|shorts?|clip|preview|sample|edit|sped\s*up|slowed(?:\s*\+\s*reverb)?|nightcore|reverb|8d\s*audio|ringtone)\b""",
        )
    private val FULL_ALBUM_TITLE =
        Regex(
            """(?i)(?:\[(?:full\s+)?album\]|\bfull\s+album\b|\balbum\s+completo\b|\bdisco\s+completo\b|\bálbum\s+completo\b|\bcomplete\s+album\b|\b(?:full\s+)?discograph(?:y|ia)\b|전곡\s*(?:듣기)?|\bcomplete\s+ost\b|\bfull\s+ost\b|\b(?:all\s+tracks|full\s+tape)\b)""",
        )

    private val YOUTUBE_ID_EXACT_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{11}$")
    private val YOUTUBE_URL_PATTERN =
        Pattern.compile(
            "(?:youtube\\.com\\/(?:[^\\/]+\\/.+\\/|(?:v|e(?:mbed)?|shorts|live)\\/" +
                "|.*[?&]v=)|youtu\\.be\\/|music\\.youtube\\.com\\/watch\\?v=)" +
                "([a-zA-Z0-9_-]{11})",
        )

    private val OFFICIAL_MUSIC_VIDEO_PAREN = Regex("""(?i)\(Official\s+(?:Music\s+)?Video\)""")
    private val OFFICIAL_MUSIC_VIDEO_BRACKET = Regex("""(?i)\[Official\s+(?:Music\s+)?Video\]""")
    private val OFFICIAL_AUDIO_PAREN = Regex("""(?i)\(Official\s+Audio\)""")
    private val OFFICIAL_AUDIO_BRACKET = Regex("""(?i)\[Official\s+Audio\]""")
    private val VIDEO_PAREN = Regex("""(?i)\(Video\)""")
    private val LYRICS_BRACKET = Regex("""(?i)\[Lyrics?\]""")
    private val LYRICS_PAREN = Regex("""(?i)\(Lyrics?\)""")
    private val HD_4K = Regex("""(?i)\s*[\(\[]\s*(?:HD|4K)\s*[\)\]]|\b(?:HD|4K)\b""")

    private val FALLBACK_PAREN = Regex("""(?i)\(.*?(?:remaster|version|edition|deluxe|feat).*?\)""")
    private val FALLBACK_BRACKET = Regex("""(?i)\[.*?(?:remaster|version|edition|deluxe|feat).*?\]""")
    private val NON_ALPHANUM_SPACE = Regex("""[^a-zA-Z0-9\s]""")

    private val VISITOR_DATA_REGEX = Regex(""""visitorData"\s*:\s*"([^"]+)"""")

    internal val YT_INITIAL_DATA_PATTERN: Pattern =
        Pattern.compile("""var ytInitialData = (\{.*?\});</script>""", Pattern.DOTALL)

    fun extractYouTubeId(urlOrId: String): String? {
        val trimmed = urlOrId.trim()
        if (trimmed.length == 11 && YOUTUBE_ID_EXACT_PATTERN.matcher(trimmed).matches()) {
            return trimmed
        }
        val matcher = YOUTUBE_URL_PATTERN.matcher(trimmed)
        return if (matcher.find()) matcher.group(1) else null
    }

    private val YOUTUBE_TITLE_SEPARATOR = Regex("""\s*[\-–—:|~]\s+|\s+[\-–—]\s*|_-_""")

    private fun isTrackNumberPrefix(s: String): Boolean {
        val trimmed = s.trim()
        return trimmed.isNotEmpty() &&
            (trimmed.all { it.isDigit() } || trimmed.matches(Regex("""^(?:track\s*)?\d{1,3}\.?$""", RegexOption.IGNORE_CASE)))
    }

    fun formatTitleAndArtist(
        rawTitle: String,
        rawAuthor: String,
    ): Pair<String, String> {
        var cleanTitle =
            rawTitle
                .replace(OFFICIAL_MUSIC_VIDEO_PAREN, "")
                .replace(OFFICIAL_MUSIC_VIDEO_BRACKET, "")
                .replace(OFFICIAL_AUDIO_PAREN, "")
                .replace(OFFICIAL_AUDIO_BRACKET, "")
                .replace(VIDEO_PAREN, "")
                .replace(LYRICS_BRACKET, "")
                .replace(LYRICS_PAREN, "")
                .replace(HD_4K, "")
                .trim()

        var artist =
            rawAuthor
                .replace(" - Topic", "")
                .replace("VEVO", "", ignoreCase = true)
                .trim()

        val sepMatch = YOUTUBE_TITLE_SEPARATOR.find(cleanTitle)
        if (sepMatch != null) {
            val part0 = cleanTitle.substring(0, sepMatch.range.first).trim()
            val part1 = cleanTitle.substring(sepMatch.range.last + 1).trim()
            val sepChar = sepMatch.value.trim()
            val isWeakSeparator = sepChar == ":" || sepChar == "|" || sepChar == "~"

            if (part0.isNotEmpty() && part1.isNotEmpty()) {
                val normAuthor = TrackMatchKeys.normalize(artist)
                val normPart0 = TrackMatchKeys.normalize(part0)
                val normPart1 = TrackMatchKeys.normalize(part1)

                val part0MatchesAuthor = normAuthor.isNotEmpty() && (normPart0 == normAuthor || normPart0.startsWith(normAuthor))
                val part1MatchesAuthor = normAuthor.isNotEmpty() && (normPart1 == normAuthor || normPart1.startsWith(normAuthor))

                if (part1MatchesAuthor && !part0MatchesAuthor) {
                    // "Title - Artist"
                    artist = part1
                    cleanTitle = part0
                } else if (part0MatchesAuthor) {
                    // "Artist - Title"
                    artist = part0
                    cleanTitle = part1
                } else if (isTrackNumberPrefix(part0)) {
                    // "01 - Title" -> preserve author, don't set artist = "01"
                    cleanTitle = part1
                } else if (!isWeakSeparator) {
                    // Standard dash separator where neither part matches author: "Artist - Title"
                    artist = part0
                    cleanTitle = part1
                }
            }
        }
        cleanTitle = IdentifyRanking.cleanIdentityTitle(cleanTitle, artist).ifBlank { cleanTitle }
        return Pair(cleanTitle, artist.ifEmpty { "YouTube Artist" })
    }

    /**
     * Preference heuristic for YouTube audio downloads and playback candidates.
     * Higher = better match for downloading/streaming the song itself (not a music video).
     * Uses raw YouTube title/channel before [formatTitleAndArtist] stripping.
     * Incorporates expected track metadata (duration, title, artist, album) when available to penalize snippets/loops.
     */
    internal fun audioPreferenceScore(
        rawTitle: String,
        rawAuthor: String,
        candidateDurationMs: Long = 0L,
        expected: TrackMeta? = null,
        isLive: Boolean = false,
    ): Int {
        val expectedDurationMs = expected?.durationMs ?: 0L
        val expectedTitle = expected?.title
        val expectedArtist = expected?.artist
        val expectedAlbum = expected?.album
        val title = rawTitle.lowercase()
        val author = rawAuthor.lowercase()
        var score = 0

        if (isLive || title.contains("en vivo") || title.contains("en directo") || title.contains("live stream") ||
            title.contains("gameplay") || title.contains("walkthrough") || title.contains("directo")
        ) {
            score -= 300
        }

        val isSnippetOrPart =
            SNIPPET_OR_PART_TITLE.containsMatchIn(title) ||
                title.contains("#shorts") || title.contains("#short")
        if (isSnippetOrPart) {
            score -= 200
        }

        if (FULL_ALBUM_TITLE.containsMatchIn(title)) {
            score -= 350
        }

        // YouTube Music auto-generated uploads are typically album/single audio only.
        val isTopic = author.endsWith(" - topic") || author.contains(" - topic")
        if (isTopic) score += 100

        if (AUDIO_ONLY_TITLE.containsMatchIn(title)) score += 80
        // Lyrics bonus only for full non-snippet videos
        if (LYRICS_TITLE.containsMatchIn(title) && !MUSIC_VIDEO_TITLE.containsMatchIn(title) && !isSnippetOrPart) {
            score += 35
        }
        if (VISUALIZER_TITLE.containsMatchIn(title) && !isSnippetOrPart) score += 25

        if (MUSIC_VIDEO_TITLE.containsMatchIn(title)) score -= 80
        if (author.contains("vevo")) score -= 25
        if (LIVE_TITLE.containsMatchIn(title)) score -= 45
        if (COVER_OR_NOISE_TITLE.containsMatchIn(title)) score -= 50

        // Multi-signal: Duration comparison
        if (expectedDurationMs > 0L && candidateDurationMs > 0L) {
            val diffMs = kotlin.math.abs(candidateDurationMs - expectedDurationMs)
            if (candidateDurationMs < expectedDurationMs * 0.70) {
                // Fragment, snippet, or short cut (e.g. 143s vs 282s)
                score -= 180
            } else if (candidateDurationMs > expectedDurationMs * 2.5) {
                // Extreme mismatch (e.g. 5m track vs 15m+ / 1h album)
                score -= 300
            } else if (candidateDurationMs > expectedDurationMs * 1.35) {
                // Extended / 1-hour loop / full album / stream
                score -= 180
            } else if (diffMs <= 4_000L) {
                score += 80
            } else if (diffMs <= 10_000L) {
                score += 50
            } else if (diffMs <= 20_000L) {
                score += 25
            } else if (diffMs > 60_000L) {
                score -= 80
            }
        } else if (expectedDurationMs == 0L && candidateDurationMs > 0L) {
            if (candidateDurationMs >= 45 * 60 * 1000L) {
                score -= 400
            } else if (candidateDurationMs >= 20 * 60 * 1000L) {
                score -= 250
            } else if (candidateDurationMs >= 15 * 60 * 1000L) {
                score -= 120
            }
        }

        // Multi-signal: Expected title & artist similarity
        val durationMatchesForTopic =
            expectedDurationMs > 0L && candidateDurationMs > 0L &&
                kotlin.math.abs(candidateDurationMs - expectedDurationMs) <= 10_000L

        if (!expectedTitle.isNullOrBlank()) {
            val qNorm = TrackMatchKeys.normalize(expectedTitle)
            val tNorm = TrackMatchKeys.normalize(rawTitle)
            val titleSim = IdentifyRanking.titleFieldSimilarity(qNorm, tNorm)
            val isDirectMatch = titleSim >= 0.70f || TrackMatchKeys.matchesQuery(rawTitle, expectedTitle)
            if (isDirectMatch) {
                score += if (titleSim >= 0.70f) (titleSim * 60).toInt() else 50
            } else if (isTopic && durationMatchesForTopic) {
                // Topic uploads from labels often romanize titles for international distribution (e.g. Japanese Kanji -> Romaji).
                // Do not penalize official topic tracks when duration matches.
                score += 40
            } else if (qNorm.isNotBlank() && !tNorm.contains(qNorm)) {
                val qTokens = qNorm.split(" ").filter { it.length > 2 }
                if (qTokens.isNotEmpty() && qTokens.none { tNorm.contains(it) }) {
                    score -= 150
                }
            }
        }
        if (!expectedArtist.isNullOrBlank()) {
            val aNorm = TrackMatchKeys.normalize(expectedArtist)
            val authorNorm = TrackMatchKeys.normalize(rawAuthor)
            val tNorm = TrackMatchKeys.normalize(rawTitle)
            val isArtistMatch =
                authorNorm.contains(aNorm) || tNorm.contains(aNorm) ||
                    IdentifyRanking.fieldSimilarity(aNorm, authorNorm) >= 0.70f ||
                    TrackMatchKeys.matchesQuery(rawAuthor, expectedArtist) ||
                    TrackMatchKeys.matchesQuery(rawTitle, expectedArtist)
            if (isArtistMatch) {
                score += 40
            } else if (isTopic && durationMatchesForTopic) {
                // Topic channel name is often romanized (e.g. Sheena Ringo - Topic vs 椎名林檎)
                score += 25
            } else {
                score -= 80
            }
        }

        // Multi-signal: Expected album bonus
        if (!expectedAlbum.isNullOrBlank() && !IdentifyRanking.isGenericAlbum(expectedAlbum) &&
            !FULL_ALBUM_TITLE.containsMatchIn(title)
        ) {
            val albumNorm = TrackMatchKeys.normalize(expectedAlbum)
            val tNorm = TrackMatchKeys.normalize(rawTitle)
            if (albumNorm.length >= 3 && tNorm.contains(albumNorm)) {
                score += 25
            }
        }

        return score
    }

    /** L1 primitive overload to preserve continuous granularity for tests or standalone calls. */
    internal fun audioPreferenceScore(
        rawTitle: String,
        rawAuthor: String,
        candidateDurationMs: Long = 0L,
        expectedDurationMs: Long = 0L,
        expectedTitle: String? = null,
        expectedArtist: String? = null,
        expectedAlbum: String? = null,
        isLive: Boolean = false,
    ): Int =
        audioPreferenceScore(
            rawTitle = rawTitle,
            rawAuthor = rawAuthor,
            candidateDurationMs = candidateDurationMs,
            expected =
                if (expectedDurationMs > 0L || !expectedTitle.isNullOrBlank() || !expectedArtist.isNullOrBlank() ||
                    !expectedAlbum.isNullOrBlank()
                ) {
                    TrackIdentity(
                        title = expectedTitle.orEmpty(),
                        artist = expectedArtist.orEmpty(),
                        album = expectedAlbum.orEmpty(),
                        durationMs = expectedDurationMs,
                    )
                } else {
                    null
                },
            isLive = isLive,
        )

    /** Prefer audio-oriented uploads while keeping relative YouTube order among equal scores. */
    internal fun <T> rankByAudioPreference(
        items: List<T>,
        rawTitle: (T) -> String,
        rawAuthor: (T) -> String,
        isLiveOf: ((T) -> Boolean)? = null,
        durationMsOf: ((T) -> Long)? = null,
        expected: TrackMeta? = null,
    ): List<T> {
        if (items.size <= 1) return items
        return items
            .mapIndexed { index, item ->
                val candDur = durationMsOf?.invoke(item) ?: 0L
                val isLive = isLiveOf?.invoke(item) ?: false
                val s =
                    audioPreferenceScore(
                        rawTitle = rawTitle(item),
                        rawAuthor = rawAuthor(item),
                        candidateDurationMs = candDur,
                        expected = expected,
                        isLive = isLive,
                    )
                Triple(s, index, item)
            }.sortedWith(compareByDescending<Triple<Int, Int, T>> { it.first }.thenBy { it.second })
            .map { it.third }
    }

    /** L1 primitive overload to preserve continuous granularity. */
    internal fun <T> rankByAudioPreference(
        items: List<T>,
        rawTitle: (T) -> String,
        rawAuthor: (T) -> String,
        isLiveOf: ((T) -> Boolean)? = null,
        durationMsOf: ((T) -> Long)? = null,
        expectedDurationMs: Long = 0L,
        expectedTitle: String? = null,
        expectedArtist: String? = null,
        expectedAlbum: String? = null,
    ): List<T> =
        rankByAudioPreference(
            items = items,
            rawTitle = rawTitle,
            rawAuthor = rawAuthor,
            isLiveOf = isLiveOf,
            durationMsOf = durationMsOf,
            expected =
                if (expectedDurationMs > 0L || !expectedTitle.isNullOrBlank() || !expectedArtist.isNullOrBlank() ||
                    !expectedAlbum.isNullOrBlank()
                ) {
                    TrackIdentity(
                        title = expectedTitle.orEmpty(),
                        artist = expectedArtist.orEmpty(),
                        album = expectedAlbum.orEmpty(),
                        durationMs = expectedDurationMs,
                    )
                } else {
                    null
                },
        )

    /**
     * Resolve a catalog track to a YouTube video id or search query.
     * Catalog providers (Deezer/iTunes) store numeric ids — those must not be sent to YouTube search.
     */
    fun resolveYouTubeQueryOrId(track: OnlineCatalogTrack): String {
        val idTrimmed = track.id.trim()
        if (idTrimmed.startsWith("remote://yt/", ignoreCase = true)) {
            val ytTarget = idTrimmed.removePrefix("remote://yt/").trim()
            if (ytTarget.isNotBlank()) return ytTarget
        }
        extractYouTubeId(idTrimmed)?.let { return it }
        val audioTrimmed = track.audioUrl.trim()
        if (audioTrimmed.contains("youtube.com") || audioTrimmed.contains("youtu.be")) {
            return audioTrimmed
        }
        extractYouTubeId(audioTrimmed)?.let { return audioTrimmed }
        if (audioTrimmed.isNotBlank() &&
            !audioTrimmed.startsWith("http", ignoreCase = true) &&
            !audioTrimmed.startsWith("remote://", ignoreCase = true) &&
            audioTrimmed.any { it.isLetter() } &&
            !ISRC_REGEX.matches(audioTrimmed)
        ) {
            return audioTrimmed
        }
        return track.youtubeSearchQuery().ifBlank {
            idTrimmed.takeUnless { it.startsWith("remote://", ignoreCase = true) }.orEmpty()
        }
    }

    private data class ParsedHit(
        val rawTitle: String,
        val rawAuthor: String,
        val isLive: Boolean,
        val track: OnlineCatalogTrack,
    )

    private fun joinRunsText(obj: JSONObject?): String? {
        if (obj == null) return null
        val runs = obj.optJSONArray("runs")
        if (runs != null && runs.length() > 0) {
            val sb = StringBuilder()
            for (i in 0 until runs.length()) {
                val part = runs.optJSONObject(i)?.optString("text").orEmpty()
                if (part.isNotEmpty()) sb.append(part)
            }
            val joined = sb.toString().trim()
            if (joined.isNotEmpty()) return joined
        }
        return obj.optString("simpleText").trim().takeIf { it.isNotEmpty() }
    }

    private fun parseVideoItem(itemObj: JSONObject): ParsedHit? {
        val video =
            itemObj.optJSONObject("compactVideoRenderer")
                ?: itemObj.optJSONObject("videoRenderer")
                ?: return null
        val videoId = video.optString("videoId")
        if (videoId.isEmpty()) return null

        val rawTitle =
            joinRunsText(video.optJSONObject("title"))
                ?: video.optJSONObject("title")?.optString("simpleText")?.takeIf { it.isNotBlank() }
                ?: "YouTube Video"
        val rawAuthor =
            joinRunsText(video.optJSONObject("ownerText"))
                ?: joinRunsText(video.optJSONObject("longBylineText"))
                ?: "YouTube Artist"
        val (title, artist) = formatTitleAndArtist(rawTitle, rawAuthor)
        val thumbnails = video.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val artworkUrl =
            thumbnails
                ?.let {
                    if (it.length() > 0) {
                        it.optJSONObject(it.length() - 1)?.optString("url")
                    } else {
                        null
                    }
                }?.takeIf(String::isNotBlank) ?: videoThumbnailUrl(videoId)

        val lengthTextObj = video.optJSONObject("lengthText")
        var rawDurationText =
            lengthTextObj?.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                ?: lengthTextObj?.optString("simpleText", "").orEmpty()
        if (rawDurationText.isBlank()) {
            rawDurationText = video.optString("lengthText", "")
        }

        var isLiveVideo = false
        val overlays = video.optJSONArray("thumbnailOverlays")
        if (overlays != null) {
            for (k in 0 until overlays.length()) {
                val timeStatus =
                    overlays
                        .optJSONObject(k)
                        ?.optJSONObject("thumbnailOverlayTimeStatusRenderer") ?: continue
                val style = timeStatus.optString("style", "")
                if (style.equals("LIVE", ignoreCase = true)) {
                    isLiveVideo = true
                }
                if (rawDurationText.isBlank()) {
                    rawDurationText =
                        timeStatus
                            .optJSONObject("text")
                            ?.let { textObj ->
                                textObj.optJSONArray("runs")?.optJSONObject(0)?.optString("text")
                                    ?: textObj.optString("simpleText", "")
                            }.orEmpty()
                }
            }
        }
        val badges = video.optJSONArray("badges")
        if (badges != null) {
            for (k in 0 until badges.length()) {
                val badgeLabel = badges.optJSONObject(k)?.optJSONObject("metadataBadgeRenderer")?.optString("label", "")
                if (badgeLabel?.contains("LIVE", ignoreCase = true) == true ||
                    badgeLabel?.contains("DIRECTO", ignoreCase = true) == true
                ) {
                    isLiveVideo = true
                }
            }
        }

        val durationMs = if (isLiveVideo) 0L else parseDurationTextToMs(rawDurationText)

        return ParsedHit(
            rawTitle = rawTitle,
            rawAuthor = rawAuthor,
            isLive = isLiveVideo,
            track =
                OnlineCatalogTrack(
                    id = videoId,
                    title = title,
                    artist = artist,
                    album = "YouTube",
                    artworkUri = artworkUrl,
                    durationMs = durationMs,
                    audioUrl = "https://www.youtube.com/watch?v=$videoId",
                    provider = "YouTube",
                ),
        )
    }

    private fun rankSearchHits(
        hits: List<ParsedHit>,
        expected: TrackMeta? = null,
    ): List<OnlineCatalogTrack> =
        rankByAudioPreference(
            items = hits,
            rawTitle = { it.rawTitle },
            rawAuthor = { it.rawAuthor },
            isLiveOf = { it.isLive },
            durationMsOf = { it.track.durationMs },
            expected = expected,
        ).map { it.track }

    private fun parseSearchHitsFromContents(contents: JSONArray): List<ParsedHit> {
        val hits = mutableListOf<ParsedHit>()
        for (i in 0 until contents.length()) {
            val section = contents.optJSONObject(i)?.optJSONObject("itemSectionRenderer") ?: continue
            val items = section.optJSONArray("contents") ?: continue
            for (j in 0 until items.length()) {
                val itemObj = items.optJSONObject(j) ?: continue
                parseVideoItem(itemObj)?.let { hits.add(it) }
                if (hits.size >= 25) {
                    return hits
                }
            }
            if (hits.isNotEmpty()) {
                return hits
            }
        }
        return hits
    }

    internal fun parseSearchContents(
        contents: JSONArray,
        expected: TrackMeta? = null,
    ): List<OnlineCatalogTrack> = rankSearchHits(parseSearchHitsFromContents(contents), expected)

    suspend fun searchYouTube(
        query: String,
        expected: TrackMeta? = null,
    ): List<OnlineCatalogTrack> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()
            val cacheKey = trimmed.lowercase()
            searchCache[cacheKey]?.let { entry ->
                if (System.currentTimeMillis() - entry.cachedAtMs < SEARCH_CACHE_TTL_MS) {
                    return@withContext rankSearchHits(entry.value, expected)
                }
                searchCache.remove(cacheKey)
            }

            val hits = mutableListOf<ParsedHit>()

            // 1. InnerTube API Search (/youtubei/v1/search)
            try {
                val clientCtx =
                    JSONObject().apply {
                        put("clientName", ANDROID_MAIN.name)
                        put("clientVersion", ANDROID_MAIN.version)
                        put("hl", "es")
                        put("gl", "US")
                        put("userAgent", ANDROID_MAIN.userAgent)
                        put("osName", ANDROID_MAIN.osName)
                        put("osVersion", ANDROID_MAIN.osVersion)
                    }

                val bodyJson =
                    JSONObject().apply {
                        put("context", JSONObject().put("client", clientCtx))
                        put("query", trimmed)
                        put("params", VIDEO_SEARCH_PARAMS)
                    }

                val encodedFields = URLEncoder.encode(SEARCH_FIELDS_PROJECTION, "UTF-8")
                val request =
                    Request
                        .Builder()
                        .url(endpoint(endpoints.webBaseUrl, "youtubei/v1/search?\$fields=$encodedFields"))
                        .header("X-YouTube-Client-Name", ANDROID_MAIN.clientId)
                        .header("X-YouTube-Client-Version", ANDROID_MAIN.version)
                        .header("User-Agent", ANDROID_MAIN.userAgent)
                        .header("Content-Type", "application/json")
                        .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                        .build()

                client.newCall(request).useCancellable { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body
                        if (body != null) {
                            extractSearchItemObjects(
                                reader = body.charStream(),
                                maxItems = 25,
                                stopAfterFirstNonEmptySection = true,
                                onVisitorData = ::cacheVisitorData,
                                itemPredicate = { it.has("compactVideoRenderer") || it.has("videoRenderer") },
                            ) { itemObj ->
                                parseVideoItem(itemObj)?.let { hits.add(it) }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // 2. Fallback to HTML Scraping if InnerTube returned empty
            if (hits.isEmpty()) {
                try {
                    val encodedQ = URLEncoder.encode(trimmed, "UTF-8")
                    val url = endpoint(endpoints.webBaseUrl, "results?search_query=$encodedQ")
                    val request =
                        Request
                            .Builder()
                            .url(url)
                            .header(
                                "User-Agent",
                                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36",
                            ).header("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
                            .build()

                    client.newCall(request).useCancellable { resp ->
                        if (resp.isSuccessful) {
                            val html = resp.body?.string() ?: ""
                            val m = YT_INITIAL_DATA_PATTERN.matcher(html)
                            if (m.find()) {
                                val jsonStr = m.group(1) ?: ""
                                val data = JSONObject(jsonStr)
                                val contents =
                                    data
                                        .optJSONObject("contents")
                                        ?.optJSONObject("twoColumnSearchResultsRenderer")
                                        ?.optJSONObject("primaryContents")
                                        ?.optJSONObject("sectionListRenderer")
                                        ?.optJSONArray("contents")

                                if (contents != null) {
                                    hits.addAll(parseSearchHitsFromContents(contents))
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (hits.isNotEmpty()) {
                pruneTimedCache(searchCache)
                searchCache[cacheKey] = TimedCacheEntry(hits.toList(), System.currentTimeMillis())
            }
            return@withContext rankSearchHits(hits, expected)
        }

    /** L1 primitive overload for searchYouTube to preserve continuous granularity. */
    suspend fun searchYouTube(
        query: String,
        expectedDurationMs: Long = 0L,
        expectedTitle: String? = null,
        expectedArtist: String? = null,
        expectedAlbum: String? = null,
    ): List<OnlineCatalogTrack> =
        searchYouTube(
            query = query,
            expected =
                if (expectedDurationMs > 0L || !expectedTitle.isNullOrBlank() || !expectedArtist.isNullOrBlank() ||
                    !expectedAlbum.isNullOrBlank()
                ) {
                    TrackIdentity(
                        title = expectedTitle.orEmpty(),
                        artist = expectedArtist.orEmpty(),
                        album = expectedAlbum.orEmpty(),
                        durationMs = expectedDurationMs,
                    )
                } else {
                    null
                },
        )

    private fun parseDurationTextToMs(durStr: String): Long {
        if (durStr.isBlank()) return 0L
        val parts = durStr.split(":")
        return try {
            when (parts.size) {
                2 -> (parts[0].toLong() * 60 + parts[1].toLong()) * 1000L
                3 -> (parts[0].toLong() * 3600 + parts[1].toLong() * 60 + parts[2].toLong()) * 1000L
                else -> 0L
            }
        } catch (e: Exception) {
            0L
        }
    }

    suspend fun searchYouTubePlaylists(query: String): List<CatalogPlaylist> =
        withContext(Dispatchers.IO) {
            val results = mutableListOf<CatalogPlaylist>()
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext results
            val cacheKey = trimmed.lowercase()
            playlistSearchCache[cacheKey]?.let { entry ->
                if (System.currentTimeMillis() - entry.cachedAtMs < SEARCH_CACHE_TTL_MS) {
                    return@withContext entry.value
                }
                playlistSearchCache.remove(cacheKey)
            }
            val seenIds = mutableSetOf<String>()

            // 1. Direct playlist link or ID query check
            val directPlaylistId =
                when {
                    trimmed.contains("list=") -> {
                        trimmed.substringAfter("list=").substringBefore("&").trim()
                    }

                    (trimmed.startsWith("PL") || trimmed.startsWith("VLPL")) && !trimmed.contains(" ") -> {
                        trimmed.removePrefix("VL")
                    }

                    else -> {
                        null
                    }
                }
            if (!directPlaylistId.isNullOrEmpty()) {
                val directTracks = fetchPlaylistTrackCandidates(directPlaylistId, "YouTube Playlist")
                if (directTracks.isNotEmpty()) {
                    val cover = directTracks.firstOrNull()?.identity?.artworkUri
                    results.add(
                        CatalogPlaylist(
                            id = directPlaylistId,
                            title = "YouTube Playlist",
                            creator = "YouTube",
                            coverUrl = cover,
                            trackCount = directTracks.size,
                            provider = "YouTube",
                        ),
                    )
                    pruneTimedCache(playlistSearchCache)
                    playlistSearchCache[cacheKey] = TimedCacheEntry(results.toList(), System.currentTimeMillis())
                    return@withContext results
                }
            }

            // 2. InnerTube API Search (/youtubei/v1/search with params = "EgIQAw%3D%3D" for playlist filter)
            try {
                val clientCtx =
                    JSONObject().apply {
                        put("clientName", ANDROID_MAIN.name)
                        put("clientVersion", ANDROID_MAIN.version)
                        put("hl", "es")
                        put("gl", "US")
                        put("userAgent", ANDROID_MAIN.userAgent)
                        put("osName", ANDROID_MAIN.osName)
                        put("osVersion", ANDROID_MAIN.osVersion)
                        put("androidSdkVersion", 30)
                    }

                val bodyJson =
                    JSONObject().apply {
                        put("context", JSONObject().put("client", clientCtx))
                        put("query", trimmed)
                        put("params", "EgIQAw%3D%3D")
                    }

                val request =
                    Request
                        .Builder()
                        .url(endpoint(endpoints.webBaseUrl, "youtubei/v1/search"))
                        .header("X-YouTube-Client-Name", ANDROID_MAIN.clientId)
                        .header("X-YouTube-Client-Version", ANDROID_MAIN.version)
                        .header("User-Agent", ANDROID_MAIN.userAgent)
                        .header("Content-Type", "application/json")
                        .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                        .build()

                client.newCall(request).useCancellable { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body
                        if (body != null) {
                            extractSearchItemObjects(
                                reader = body.charStream(),
                                maxItems = 25,
                                stopAfterFirstNonEmptySection = false,
                            ) { itemObj ->
                                val plObj =
                                    itemObj.optJSONObject("compactPlaylistRenderer")
                                        ?: itemObj.optJSONObject("playlistRenderer")
                                if (plObj != null) {
                                    parsePlaylistFromRenderer(plObj)?.let { pl ->
                                        if (seenIds.add(pl.id)) {
                                            results.add(pl)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
            }

            // 3. Fallback to HTML Scraping if InnerTube returned empty
            if (results.isEmpty()) {
                try {
                    val encodedQ = java.net.URLEncoder.encode(trimmed, "UTF-8")
                    val url = endpoint(endpoints.webBaseUrl, "results?search_query=$encodedQ&sp=EgIQAw%3D%3D")
                    val request =
                        Request
                            .Builder()
                            .url(url)
                            .header(
                                "User-Agent",
                                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36",
                            ).header("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
                            .build()

                    client.newCall(request).useCancellable { resp ->
                        if (resp.isSuccessful) {
                            val html = resp.body?.string() ?: ""
                            val m = YT_INITIAL_DATA_PATTERN.matcher(html)
                            if (m.find()) {
                                val jsonStr = m.group(1) ?: ""
                                val data = JSONObject(jsonStr)
                                parsePlaylistSearchResultsRecursive(data, results, seenIds)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            if (results.isNotEmpty()) {
                pruneTimedCache(playlistSearchCache)
                playlistSearchCache[cacheKey] = TimedCacheEntry(results.toList(), System.currentTimeMillis())
            }
            results
        }

    private fun parsePlaylistFromRenderer(plObj: JSONObject): CatalogPlaylist? {
        val playlistId = plObj.optString("playlistId").takeIf { it.isNotBlank() } ?: return null
        val rawTitle =
            plObj
                .optJSONObject("title")
                ?.optJSONArray("runs")
                ?.optJSONObject(0)
                ?.optString("text")
                ?: plObj.optJSONObject("title")?.optString("simpleText")
                ?: plObj.optString("title").takeIf { it.isNotBlank() }
                ?: "Playlist"

        val creator =
            plObj
                .optJSONObject("shortBylineText")
                ?.optJSONArray("runs")
                ?.optJSONObject(0)
                ?.optString("text")
                ?: plObj
                    .optJSONObject("longBylineText")
                    ?.optJSONArray("runs")
                    ?.optJSONObject(0)
                    ?.optString("text")
                ?: "YouTube"

        val thumbnails =
            plObj.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                ?: plObj.optJSONObject("thumbnails")?.optJSONArray("thumbnails")
                ?: plObj
                    .optJSONObject(
                        "thumbnailRenderer",
                    )?.optJSONObject("playlistVideoThumbnailRenderer")
                    ?.optJSONObject("thumbnail")
                    ?.optJSONArray("thumbnails")
        val coverUrl =
            thumbnails?.let { thumbs ->
                if (thumbs.length() > 0) thumbs.optJSONObject(thumbs.length() - 1)?.optString("url") else null
            }

        val countStr =
            plObj
                .optJSONObject("videoCountShortText")
                ?.optJSONArray("runs")
                ?.optJSONObject(0)
                ?.optString("text")
                ?: plObj
                    .optJSONObject("videoCountText")
                    ?.optJSONArray("runs")
                    ?.optJSONObject(0)
                    ?.optString("text")
                ?: plObj.optJSONObject("videoCountText")?.optString("simpleText")
                ?: plObj
                    .optJSONObject("thumbnailText")
                    ?.optJSONArray("runs")
                    ?.optJSONObject(0)
                    ?.optString("text")
                ?: plObj.optString("videoCount")
        val trackCount = Regex("\\d+").find(countStr)?.value?.toIntOrNull() ?: 0

        return CatalogPlaylist(
            id = playlistId,
            title = rawTitle,
            creator = creator,
            coverUrl = coverUrl,
            trackCount = trackCount,
            provider = "YouTube",
        )
    }

    private fun parsePlaylistSearchResultsRecursive(
        obj: Any?,
        results: MutableList<CatalogPlaylist>,
        seenIds: MutableSet<String>,
    ) {
        when (obj) {
            is JSONObject -> {
                val plObj =
                    obj.optJSONObject("compactPlaylistRenderer")
                        ?: obj.optJSONObject("playlistRenderer")
                if (plObj != null) {
                    parsePlaylistFromRenderer(plObj)?.let { pl ->
                        if (seenIds.add(pl.id)) results.add(pl)
                    }
                }
                val lvm = obj.optJSONObject("lockupViewModel")
                if (lvm != null) {
                    val contentType = lvm.optString("contentType")
                    if (contentType.contains("PLAYLIST", ignoreCase = true)) {
                        val playlistId = lvm.optString("contentId").takeIf { it.isNotBlank() }
                        if (playlistId != null && seenIds.add(playlistId)) {
                            val meta = lvm.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
                            val rawTitle = meta?.optJSONObject("title")?.optString("content") ?: "Playlist"
                            var creator = "YouTube"
                            var trackCount = 0
                            val rows =
                                meta
                                    ?.optJSONObject(
                                        "metadata",
                                    )?.optJSONObject("contentMetadataViewModel")
                                    ?.optJSONArray("metadataRows")
                            if (rows != null) {
                                for (r in 0 until rows.length()) {
                                    val rowObj = rows.optJSONObject(r) ?: continue
                                    val parts = rowObj.optJSONArray("metadataParts") ?: continue
                                    for (p in 0 until parts.length()) {
                                        val txt =
                                            parts
                                                .optJSONObject(p)
                                                ?.optJSONObject("text")
                                                ?.optString("content")
                                                .orEmpty()
                                        if (txt.isNotBlank()) {
                                            val countMatch =
                                                Regex(
                                                    """(\d+)\s*(?:vídeos|canciones|videos|tracks)?""",
                                                    RegexOption.IGNORE_CASE,
                                                ).find(txt)
                                            if (countMatch != null) {
                                                val num = countMatch.groupValues[1].toIntOrNull() ?: 0
                                                if (num > trackCount) trackCount = num
                                            } else if (creator == "YouTube" && !txt.contains("visualizaciones", ignoreCase = true) &&
                                                !txt.contains("actualizada", ignoreCase = true)
                                            ) {
                                                creator = txt
                                            }
                                        }
                                    }
                                }
                            }
                            val sources =
                                lvm
                                    .optJSONObject("contentImage")
                                    ?.optJSONObject("thumbnailViewModel")
                                    ?.optJSONObject("image")
                                    ?.optJSONArray("sources")
                            val coverUrl =
                                sources?.let { s ->
                                    if (s.length() > 0) s.optJSONObject(s.length() - 1)?.optString("url") else null
                                }
                            results.add(
                                CatalogPlaylist(
                                    id = playlistId,
                                    title = rawTitle,
                                    creator = creator,
                                    coverUrl = coverUrl,
                                    trackCount = trackCount,
                                    provider = "YouTube",
                                ),
                            )
                        }
                    }
                }
                val keys = obj.keys()
                while (keys.hasNext()) {
                    parsePlaylistSearchResultsRecursive(obj.opt(keys.next()), results, seenIds)
                }
            }

            is JSONArray -> {
                for (i in 0 until obj.length()) {
                    parsePlaylistSearchResultsRecursive(obj.opt(i), results, seenIds)
                }
            }
        }
    }

    suspend fun fetchPlaylistTrackCandidates(
        playlistId: String,
        playlistTitle: String,
    ): List<CatalogTrackCandidate> =
        withContext(Dispatchers.IO) {
            val cleanId =
                playlistId
                    .removePrefix("VL")
                    .substringAfter("list=")
                    .substringBefore("&")
                    .trim()
            if (cleanId.isEmpty()) return@withContext emptyList()

            // 1. Try HTML scraping of playlist page
            var initialData: JSONObject? = null
            try {
                val url = endpoint(endpoints.webBaseUrl, "playlist?list=$cleanId")
                val request =
                    Request
                        .Builder()
                        .url(url)
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36",
                        ).header("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
                        .build()

                client.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val html = resp.body?.string() ?: ""
                        val m = YT_INITIAL_DATA_PATTERN.matcher(html)
                        if (m.find()) {
                            val jsonStr = m.group(1) ?: ""
                            if (jsonStr.isNotBlank()) {
                                initialData = JSONObject(jsonStr)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
            }

            parsePlaylistTrackCandidates(
                initialData = initialData,
                playlistId = cleanId,
                playlistTitle = playlistTitle,
            )
        }

    suspend fun parsePlaylistTrackCandidates(
        initialData: JSONObject?,
        playlistId: String,
        playlistTitle: String,
    ): List<CatalogTrackCandidate> =
        withContext(Dispatchers.IO) {
            val cleanId =
                playlistId
                    .removePrefix("VL")
                    .substringAfter("list=")
                    .substringBefore("&")
                    .trim()
            if (cleanId.isEmpty()) return@withContext emptyList()
            val results = mutableListOf<CatalogTrackCandidate>()
            val seenVideoIds = mutableSetOf<String>()

            if (initialData != null) {
                extractPlaylistTracksFromJson(initialData, playlistTitle, results, seenVideoIds)
            }

            // 2. Fallback to InnerTube browse endpoint if initial data returned no tracks
            if (results.isEmpty()) {
                try {
                    val clientCtx =
                        JSONObject().apply {
                            put("clientName", "WEB")
                            put("clientVersion", "2.20240101.01.00")
                            put("hl", "es")
                            put("gl", "US")
                        }
                    val bodyJson =
                        JSONObject().apply {
                            put("context", JSONObject().put("client", clientCtx))
                            put("browseId", "VL$cleanId")
                        }
                    val req =
                        Request
                            .Builder()
                            .url(endpoint(endpoints.webBaseUrl, "youtubei/v1/browse"))
                            .header("Content-Type", "application/json")
                            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                            .build()

                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val bodyStr = resp.body?.string() ?: ""
                            val data = JSONObject(bodyStr)
                            extractPlaylistTracksFromJson(data, playlistTitle, results, seenVideoIds)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            results
        }

    private fun extractPlaylistTracksFromJson(
        obj: Any?,
        playlistTitle: String,
        results: MutableList<CatalogTrackCandidate>,
        seenVideoIds: MutableSet<String>,
    ) {
        when (obj) {
            is JSONObject -> {
                val pvr = obj.optJSONObject("playlistVideoRenderer")
                if (pvr != null) {
                    val videoId = pvr.optString("videoId")
                    if (videoId.isNotBlank() && seenVideoIds.add(videoId)) {
                        val rawTitle =
                            joinRunsText(pvr.optJSONObject("title"))
                                ?: "YouTube Video"
                        val rawAuthor =
                            joinRunsText(pvr.optJSONObject("shortBylineText"))
                                ?: joinRunsText(pvr.optJSONObject("longBylineText"))
                                ?: ""
                        val (title, artist) = formatTitleAndArtist(rawTitle, rawAuthor)
                        val lengthStr =
                            pvr
                                .optJSONObject("lengthText")
                                ?.optJSONArray("runs")
                                ?.optJSONObject(0)
                                ?.optString("text")
                                ?: pvr.optJSONObject("lengthText")?.optString("simpleText")
                                ?: pvr.optString("lengthSeconds")
                        val durationMs = parseDurationTextToMs(lengthStr)
                        val thumbnails = pvr.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                        val coverUrl =
                            thumbnails?.let { thumbs ->
                                if (thumbs.length() > 0) thumbs.optJSONObject(thumbs.length() - 1)?.optString("url") else null
                            } ?: videoThumbnailUrl(videoId)

                        val identity =
                            TrackIdentity(
                                title = title,
                                artist = artist,
                                album = "",
                                durationMs = durationMs,
                                artworkUri = coverUrl,
                            )
                        val track =
                            identity.toCatalogTrack(
                                provider = "YouTube",
                                audioUrl = "https://www.youtube.com/watch?v=$videoId",
                            )
                        results.add(CatalogTrackCandidate(identity = track.identity, candidates = listOf(track)))
                    }
                }

                val lvm = obj.optJSONObject("lockupViewModel")
                if (lvm != null) {
                    val contentType = lvm.optString("contentType")
                    if (contentType.contains("VIDEO", ignoreCase = true)) {
                        val videoId = lvm.optString("contentId")
                        if (videoId.isNotBlank() && seenVideoIds.add(videoId)) {
                            val meta = lvm.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
                            val rawTitle = meta?.optJSONObject("title")?.optString("content") ?: "YouTube Video"
                            val rows =
                                meta
                                    ?.optJSONObject(
                                        "metadata",
                                    )?.optJSONObject("contentMetadataViewModel")
                                    ?.optJSONArray("metadataRows")
                            val rawAuthor =
                                rows
                                    ?.optJSONObject(
                                        0,
                                    )?.optJSONArray("metadataParts")
                                    ?.optJSONObject(0)
                                    ?.optJSONObject("text")
                                    ?.optString("content")
                                    .orEmpty()
                            val (title, artist) = formatTitleAndArtist(rawTitle, rawAuthor)
                            val sources =
                                lvm
                                    .optJSONObject("contentImage")
                                    ?.optJSONObject("thumbnailViewModel")
                                    ?.optJSONObject("image")
                                    ?.optJSONArray("sources")
                            val coverUrl =
                                sources?.let { s ->
                                    if (s.length() > 0) s.optJSONObject(s.length() - 1)?.optString("url") else null
                                } ?: videoThumbnailUrl(videoId)

                            val identity =
                                TrackIdentity(
                                    title = title,
                                    artist = artist,
                                    album = "",
                                    durationMs = 0L,
                                    artworkUri = coverUrl,
                                )
                            val track =
                                identity.toCatalogTrack(
                                    provider = "YouTube",
                                    audioUrl = "https://www.youtube.com/watch?v=$videoId",
                                )
                            results.add(CatalogTrackCandidate(identity = track.identity, candidates = listOf(track)))
                        }
                    }
                }

                val keys = obj.keys()
                while (keys.hasNext()) {
                    extractPlaylistTracksFromJson(obj.opt(keys.next()), playlistTitle, results, seenVideoIds)
                }
            }

            is JSONArray -> {
                for (i in 0 until obj.length()) {
                    extractPlaylistTracksFromJson(obj.opt(i), playlistTitle, results, seenVideoIds)
                }
            }
        }
    }

    suspend fun extractAudioStream(
        urlOrQuery: String,
        expected: TrackMeta? = null,
        fallbackQuery: String? = null,
        excludedClients: Set<String> = emptySet(),
    ): YouTubeStreamResult? {
        val res =
            extractAudioStreamDetailed(
                urlOrQuery = urlOrQuery,
                expected = expected,
                fallbackQuery = fallbackQuery,
                excludedClients = excludedClients,
            )
        return if (res is YouTubeExtractResult.Success) res.result else null
    }

    /** L1 primitive overload for extractAudioStream. */
    suspend fun extractAudioStream(
        urlOrQuery: String,
        expectedDurationMs: Long = 0L,
        expectedTitle: String? = null,
        expectedArtist: String? = null,
        expectedAlbum: String? = null,
        fallbackQuery: String? = null,
    ): YouTubeStreamResult? =
        extractAudioStream(
            urlOrQuery = urlOrQuery,
            expected =
                if (expectedDurationMs > 0L || !expectedTitle.isNullOrBlank() || !expectedArtist.isNullOrBlank() ||
                    !expectedAlbum.isNullOrBlank()
                ) {
                    TrackIdentity(
                        title = expectedTitle.orEmpty(),
                        artist = expectedArtist.orEmpty(),
                        album = expectedAlbum.orEmpty(),
                        durationMs = expectedDurationMs,
                    )
                } else {
                    null
                },
            fallbackQuery = fallbackQuery,
        )

    suspend fun extractAudioStreamDetailed(
        urlOrQuery: String,
        expected: TrackMeta? = null,
        fallbackQuery: String? = null,
        excludedClients: Set<String> = emptySet(),
        forDownload: Boolean = false,
    ): YouTubeExtractResult =
        withContext(Dispatchers.IO) {
            val trimmed = urlOrQuery.trim()

            val isUrl = trimmed.startsWith("http://") || trimmed.startsWith("https://")
            if (isUrl && !trimmed.contains("youtube.com") && !trimmed.contains("youtu.be")) {
                return@withContext YouTubeExtractResult.Error(
                    "Solo se pueden procesar enlaces provenientes de YouTube (youtube.com o youtu.be)",
                )
            }

            val explicitVideoId = extractYouTubeId(trimmed)
            if (explicitVideoId == null && isUrl) {
                return@withContext YouTubeExtractResult.Error("El enlace ingresado no contiene un ID de video de YouTube válido")
            }

            val isIsrc = ISRC_REGEX.matches(trimmed)
            val primaryQuery =
                if (isIsrc) {
                    fallbackQuery?.takeIf { it.isNotBlank() && !ISRC_REGEX.matches(it) }
                        ?: listOfNotNull(expected?.artist, expected?.title).joinToString(" ").trim()
                } else if (explicitVideoId == null) {
                    trimmed
                } else {
                    fallbackQuery?.takeIf { it.isNotBlank() && !ISRC_REGEX.matches(it) }
                        ?: listOfNotNull(expected?.artist, expected?.title).joinToString(" ").trim()
                }

            val candidateProfiles =
                if (excludedClients.isNotEmpty()) {
                    AUDIO_CLIENTS.filter {
                        it.name !in excludedClients &&
                            it.profileKey !in excludedClients &&
                            !isClientProfileOnCooldown(it)
                    }
                } else {
                    AUDIO_CLIENTS
                        .filter { !isClientProfileOnCooldown(it) }
                        .ifEmpty { AUDIO_CLIENTS }
                }

            var lastErrorReason = ""
            var lastTestedVideoId = explicitVideoId.orEmpty()

            fun testClientProfiles(vid: String): YouTubeStreamResult? {
                lastTestedVideoId = vid
                for (clientProfile in candidateProfiles) {
                    try {
                        val (res, reason) = callPlayerApi(clientProfile, vid, forDownload = forDownload)
                        if (res != null) {
                            return res
                        }
                        if (!reason.isNullOrBlank()) {
                            lastErrorReason = reason
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                        CrashReporter.recordNonFatal(
                            e,
                            mapOf(
                                "yt_phase" to "player_api",
                                "yt_client" to clientProfile.name,
                                "yt_video_id" to vid,
                            ),
                        )
                    }
                }
                return null
            }

            // 1. If explicit video ID was provided (direct URL or ID), try it first
            if (explicitVideoId != null) {
                val directResult = testClientProfiles(explicitVideoId)
                if (directResult != null) {
                    return@withContext YouTubeExtractResult.Success(directResult)
                }
                // If it failed and there is no query or it's a hardcoded direct URL, abort
                if (isUrl || primaryQuery.isBlank() || primaryQuery == explicitVideoId) {
                    val finalErrorMsg =
                        if (lastErrorReason.isNotBlank()) {
                            "El video de YouTube no está disponible ($lastErrorReason)"
                        } else {
                            "No se pudo extraer la pista de audio de este video de YouTube"
                        }
                    CrashReporter.recordNonFatal(
                        IllegalStateException(finalErrorMsg),
                        mapOf(
                            "yt_phase" to "extract_exhausted",
                            "yt_video_id" to explicitVideoId,
                            "yt_last_reason" to lastErrorReason.ifBlank { "none" },
                        ),
                    )
                    return@withContext YouTubeExtractResult.Error(finalErrorMsg)
                }
            }

            // 2. Query search candidates (multi-candidate fallback)
            val candidateVideoIds = mutableListOf<String>()
            if (primaryQuery.isNotBlank()) {
                val searchResults =
                    searchYouTube(
                        query = primaryQuery,
                        expected = expected,
                    )
                for (track in searchResults) {
                    val vid = extractYouTubeId(track.id) ?: track.id.takeIf { !it.startsWith("http") && it.length == 11 }
                    if (vid != null && vid != explicitVideoId && vid !in candidateVideoIds) {
                        candidateVideoIds.add(vid)
                        if (candidateVideoIds.size >= 5) break
                    }
                }
                if (candidateVideoIds.isEmpty()) {
                    val candidateFallback =
                        fallbackQuery?.takeIf { it != primaryQuery && !ISRC_REGEX.matches(it) } ?: run {
                            primaryQuery
                                .replace(FALLBACK_PAREN, "")
                                .replace(FALLBACK_BRACKET, "")
                                .replace(NON_ALPHANUM_SPACE, " ")
                                .trim()
                        }
                    if (candidateFallback.isNotBlank() && candidateFallback != primaryQuery) {
                        val fallbackResults =
                            searchYouTube(
                                query = candidateFallback,
                                expected = expected,
                            )
                        for (track in fallbackResults) {
                            val vid = extractYouTubeId(track.id) ?: track.id.takeIf { !it.startsWith("http") && it.length == 11 }
                            if (vid != null && vid != explicitVideoId && vid !in candidateVideoIds) {
                                candidateVideoIds.add(vid)
                                if (candidateVideoIds.size >= 5) break
                            }
                        }
                    }
                }
            }

            if (candidateVideoIds.isEmpty() && explicitVideoId == null) {
                return@withContext YouTubeExtractResult.Error("No se encontró ningún video en YouTube para la búsqueda ingresada")
            }

            for (candidateVid in candidateVideoIds) {
                val candidateResult = testClientProfiles(candidateVid)
                if (candidateResult != null) {
                    return@withContext YouTubeExtractResult.Success(candidateResult)
                }
            }

            val finalErrorMsg =
                if (lastErrorReason.isNotBlank()) {
                    "El video de YouTube no está disponible ($lastErrorReason)"
                } else {
                    "No se pudo extraer la pista de audio de este video de YouTube"
                }

            CrashReporter.recordNonFatal(
                IllegalStateException(finalErrorMsg),
                mapOf(
                    "yt_phase" to "extract_exhausted",
                    "yt_video_id" to lastTestedVideoId.ifBlank { explicitVideoId ?: "none" },
                    "yt_last_reason" to lastErrorReason.ifBlank { "none" },
                ),
            )

            return@withContext YouTubeExtractResult.Error(finalErrorMsg)
        }

    /** L1 primitive overload for extractAudioStreamDetailed to preserve continuous granularity. */
    suspend fun extractAudioStreamDetailed(
        urlOrQuery: String,
        expectedDurationMs: Long = 0L,
        expectedTitle: String? = null,
        expectedArtist: String? = null,
        expectedAlbum: String? = null,
        fallbackQuery: String? = null,
    ): YouTubeExtractResult =
        extractAudioStreamDetailed(
            urlOrQuery = urlOrQuery,
            expected =
                if (expectedDurationMs > 0L || !expectedTitle.isNullOrBlank() || !expectedArtist.isNullOrBlank() ||
                    !expectedAlbum.isNullOrBlank()
                ) {
                    TrackIdentity(
                        title = expectedTitle.orEmpty(),
                        artist = expectedArtist.orEmpty(),
                        album = expectedAlbum.orEmpty(),
                        durationMs = expectedDurationMs,
                    )
                } else {
                    null
                },
            fallbackQuery = fallbackQuery,
        )

    @Volatile
    private var cachedVisitorData: TimedCacheEntry<String>? = null

    private fun cacheVisitorData(value: String) {
        val clean = value.trim()
        if (clean.isEmpty()) return
        val now = System.currentTimeMillis()
        cachedVisitorData = TimedCacheEntry(clean, now)
        appContext?.let { ctx ->
            runCatching {
                ctx.getSharedPreferences(VISITOR_DATA_PREFS, Context.MODE_PRIVATE).edit {
                    putString(PREF_VISITOR_DATA, clean)
                    putLong(PREF_VISITOR_DATA_AT, now)
                }
            }
        }
    }

    private fun readFreshCachedVisitorDataLocked(): String? {
        val now = System.currentTimeMillis()
        val mem = cachedVisitorData
        if (mem != null) {
            if (now - mem.cachedAtMs < VISITOR_DATA_TTL_MS) {
                return mem.value.ifEmpty { null }
            }
            cachedVisitorData = null
        }
        val ctx = appContext ?: return null
        val prefs = runCatching { ctx.getSharedPreferences(VISITOR_DATA_PREFS, Context.MODE_PRIVATE) }.getOrNull() ?: return null
        val saved = prefs.getString(PREF_VISITOR_DATA, null)?.takeIf { it.isNotBlank() } ?: return null
        val savedAt = prefs.getLong(PREF_VISITOR_DATA_AT, 0L)
        if (now - savedAt < VISITOR_DATA_TTL_MS) {
            cachedVisitorData = TimedCacheEntry(saved, savedAt)
            return saved
        }
        return null
    }

    private fun readVisitorDataFromStream(reader: Reader): String? {
        val buffered = BufferedReader(reader, 8192)
        val buffer = CharArray(8192)
        var tail = ""
        while (true) {
            val read = buffered.read(buffer)
            if (read <= 0) break
            val window = tail + String(buffer, 0, read)
            val match = VISITOR_DATA_REGEX.find(window)
            if (match != null) {
                return match.groupValues[1]
            }
            tail = if (window.length > 128) window.takeLast(128) else window
        }
        return null
    }

    private fun fetchVisitorData(videoId: String): String? =
        synchronized(visitorDataLock) {
            readFreshCachedVisitorDataLocked()?.let { return@synchronized it }
            try {
                val url = endpoint(endpoints.webBaseUrl, "watch?v=$videoId")
                val req =
                    Request
                        .Builder()
                        .url(url)
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36",
                        ).header("Accept-Language", "es-ES,es;q=0.9")
                        .build()

                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body ?: return@use null
                        val vData = readVisitorDataFromStream(InputStreamReader(body.byteStream(), Charsets.UTF_8))
                        if (!vData.isNullOrEmpty()) {
                            cacheVisitorData(vData)
                        }
                        vData
                    } else {
                        null
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
                null
            }
        }

    private fun callPlayerApi(
        clientProfile: ClientProfile,
        videoId: String,
        forDownload: Boolean = false,
    ): Pair<YouTubeStreamResult?, String?> {
        val playerEndpoint =
            if (clientProfile.apiKey.isEmpty()) {
                endpoint(endpoints.webBaseUrl, "youtubei/v1/player")
            } else {
                endpoint(
                    endpoints.googleApiBaseUrl,
                    "youtubei/v1/player?key=${clientProfile.apiKey}",
                )
            }

        val visitorData = fetchVisitorData(videoId)

        val clientCtx =
            JSONObject().apply {
                put("clientName", clientProfile.name)
                put("clientVersion", clientProfile.version)
                put("hl", "es")
                put("gl", "US")
                put("userAgent", clientProfile.userAgent)
                put("osName", clientProfile.osName)
                put("osVersion", clientProfile.osVersion)
                if (!visitorData.isNullOrBlank()) {
                    put("visitorData", visitorData)
                }
                clientProfile.extraContextJson?.let {
                    val extraObj = JSONObject(it)
                    val keys = extraObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        put(k, extraObj.get(k))
                    }
                }
            }

        val bodyJson =
            JSONObject().apply {
                put("context", JSONObject().put("client", clientCtx))
                put("videoId", videoId)
                put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject().put("html5Preference", "HTML5_PREF_WANTS")))
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }

        val request =
            Request
                .Builder()
                .url(playerEndpoint)
                .header("X-YouTube-Client-Name", clientProfile.clientId)
                .header("X-YouTube-Client-Version", clientProfile.version)
                .header("User-Agent", clientProfile.userAgent)
                .header("Content-Type", "application/json")
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return Pair(null, "HTTP ${response.code}")
            val bodyString = response.body?.string() ?: return Pair(null, "Respuesta vacía")
            val json = JSONObject(bodyString)
            json
                .optJSONObject("responseContext")
                ?.optString("visitorData")
                ?.takeIf { it.isNotBlank() }
                ?.let(::cacheVisitorData)

            val playability = json.optJSONObject("playabilityStatus")
            val status = playability?.optString("status")
            if (status != null && status != "OK") {
                val reason = playability.optString("reason", status)
                // Only place client profile on cooldown if this is a client/IP level bot verification check,
                // NOT when a specific video is age-restricted, login-gated, or unplayable!
                if (reason.contains("bot", ignoreCase = true) ||
                    (status == "LOGIN_REQUIRED" && reason.contains("Sign in to confirm", ignoreCase = true))
                ) {
                    clientCooldowns[clientProfile.profileKey] = System.currentTimeMillis() + DEFAULT_CLIENT_COOLDOWN_MS
                }
                return Pair(null, reason)
            }

            val videoDetails = json.optJSONObject("videoDetails") ?: return Pair(null, "Detalles de video no encontrados")
            val rawTitle = videoDetails.optString("title", "YouTube Track")
            val rawAuthor = videoDetails.optString("author", "YouTube Artist")
            val (title, author) = formatTitleAndArtist(rawTitle, rawAuthor)
            val durationSec = videoDetails.optString("lengthSeconds", "180").toLongOrNull() ?: 180L

            var thumbUrl: String? = null
            val thumbObj = videoDetails.optJSONObject("thumbnail")
            val thumbArr = thumbObj?.optJSONArray("thumbnails")
            if (thumbArr != null && thumbArr.length() > 0) {
                thumbUrl = thumbArr.getJSONObject(thumbArr.length() - 1).optString("url")
            }

            val streamingData = json.optJSONObject("streamingData") ?: return Pair(null, "Formatos de streaming no disponibles")
            val adaptiveFormats = streamingData.optJSONArray("adaptiveFormats")
            val regularFormats = streamingData.optJSONArray("formats")
            val compactMeteredStreaming = !forDownload && isMeteredNetwork()
            val bestAudioUrl =
                selectBestAudioFormatUrl(
                    adaptiveFormats = adaptiveFormats,
                    regularFormats = regularFormats,
                    preferCompactStreaming = compactMeteredStreaming,
                    maxBitrateBps = if (compactMeteredStreaming) METERED_STREAM_MAX_BITRATE_BPS else Int.MAX_VALUE,
                )

            if (bestAudioUrl != null) {
                val streamResult =
                    YouTubeStreamResult(
                        identity =
                            TrackIdentity(
                                title = title,
                                artist = author,
                                artworkUri = thumbUrl,
                                durationMs = durationSec * 1000L,
                            ),
                        videoId = videoId,
                        audioUrl = bestAudioUrl,
                        userAgent = clientProfile.userAgent.removeSuffix(" gzip").trim(),
                        clientName = clientProfile.name,
                        clientProfileKey = clientProfile.profileKey,
                        isCompactMetered = compactMeteredStreaming,
                    )
                return Pair(streamResult, null)
            }
        }
        return Pair(null, "No se encontraron URLs de audio sin descifrar")
    }

    internal fun selectBestAudioFormatUrl(
        adaptiveFormats: JSONArray?,
        regularFormats: JSONArray?,
        preferCompactStreaming: Boolean = false,
        maxBitrateBps: Int = Int.MAX_VALUE,
    ): String? {
        fun isCandidateBetter(
            trackTier: Int,
            isMp4Audio: Boolean,
            isWebmAudio: Boolean,
            bitrate: Int,
            bestTrackTier: Int,
            bestIsMp4: Boolean,
            bestIsWebm: Boolean,
            bestBitrate: Int,
        ): Boolean {
            if (trackTier != bestTrackTier) return trackTier > bestTrackTier
            if (!preferCompactStreaming && maxBitrateBps == Int.MAX_VALUE) {
                if (isMp4Audio != bestIsMp4) return isMp4Audio
                return bitrate > bestBitrate
            }
            if (bestBitrate < 0) return true
            val inCap = bitrate in 1..maxBitrateBps
            val bestInCap = bestBitrate in 1..maxBitrateBps
            if (inCap != bestInCap) return inCap
            if (inCap) {
                if (bitrate != bestBitrate) return bitrate > bestBitrate
                return if (preferCompactStreaming) isWebmAudio && !bestIsWebm else isMp4Audio && !bestIsMp4
            }
            // Both exceed maxBitrateBps: pick the lightest stream above cap
            if (bitrate > 0 && bestBitrate > 0 && bitrate != bestBitrate) {
                return bitrate < bestBitrate
            }
            return if (preferCompactStreaming) isWebmAudio && !bestIsWebm else isMp4Audio && !bestIsMp4
        }

        fun findBest(
            arr: JSONArray?,
            isAdaptive: Boolean,
        ): String? {
            if (arr == null) return null
            var bestUrl: String? = null
            var bestTrackTier = -1
            var bestIsMp4 = false
            var bestIsWebm = false
            var bestBitrate = -1
            for (i in 0 until arr.length()) {
                val fmt = arr.optJSONObject(i) ?: continue
                val url = fmt.optString("url")
                if (url.isEmpty()) continue
                val mime = fmt.optString("mimeType")
                val isAudioOnly = mime.contains("audio/")
                val isMuxedMp4 = !isAdaptive && !preferCompactStreaming && mime.contains("video/mp4")
                if (!isAudioOnly && !isMuxedMp4) continue

                val trackTier = audioTrackOriginTier(fmt, url)
                val isMp4Audio = isAudioOnly && (mime.contains("audio/mp4") || mime.contains("mp4a"))
                val isWebmAudio = isAudioOnly && (mime.contains("audio/webm") || mime.contains("opus"))
                val bitrate = fmt.optInt("bitrate", 0)
                if (isCandidateBetter(
                        trackTier = trackTier,
                        isMp4Audio = isMp4Audio,
                        isWebmAudio = isWebmAudio,
                        bitrate = bitrate,
                        bestTrackTier = bestTrackTier,
                        bestIsMp4 = bestIsMp4,
                        bestIsWebm = bestIsWebm,
                        bestBitrate = bestBitrate,
                    )
                ) {
                    bestUrl = url
                    bestTrackTier = trackTier
                    bestIsMp4 = isMp4Audio
                    bestIsWebm = isWebmAudio
                    bestBitrate = bitrate
                }
            }
            return bestUrl
        }

        return findBest(adaptiveFormats, isAdaptive = true)
            ?: findBest(regularFormats, isAdaptive = false)
    }

    private fun audioTrackOriginTier(
        fmt: JSONObject,
        url: String,
    ): Int {
        val xtags = fmt.optString("xtags")
        val hasDubbedTag =
            xtags.contains("acont=dubbed", ignoreCase = true) ||
                url.contains("acont=dubbed", ignoreCase = true)
        val audioTrack = fmt.optJSONObject("audioTrack") ?: return if (hasDubbedTag) 0 else 1
        val isDefault = audioTrack.optBoolean("audioIsDefault", false)
        val displayName = audioTrack.optString("displayName")
        val isOriginalLabel = displayName.contains("original", ignoreCase = true)
        return when {
            isOriginalLabel || (isDefault && !hasDubbedTag) -> 2
            hasDubbedTag -> 0
            else -> 0
        }
    }
}
