package com.bestiapop.android.domain.util

import com.bestiapop.android.data.model.IdentifyCandidate
import com.bestiapop.android.data.model.IdentifyConfidence
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.withIdentity
import kotlin.math.abs
import kotlin.math.max

/**
 * Multi-signal scoring for identify candidates (title/artist/duration/album/provider/filename).
 * Pure: no I/O. Used by [com.bestiapop.android.data.repository.MusicRepository.proposeSongIdentity].
 */
object IdentifyRanking {
    const val HIGH_SCORE = 0.85f
    const val HIGH_GAP = 0.12f
    const val MEDIUM_SCORE = 0.55f
    const val TOP_N = 5

    fun scoreToConfidence(score: Float): IdentifyConfidence =
        when {
            score >= HIGH_SCORE -> IdentifyConfidence.HIGH
            score >= MEDIUM_SCORE -> IdentifyConfidence.MEDIUM
            score > 0f -> IdentifyConfidence.LOW
            else -> IdentifyConfidence.NONE
        }

    /** Page size for “mostrar más” in identify review. */
    const val PAGE_SIZE = 5

    /** Catalog fetch page (Deezer/iTunes limit). */
    const val CATALOG_PAGE = 25

    /** Drop trailing candidates whose score is this far below the top. */
    const val TAIL_RELATIVE_CUTOFF = 0.4f
    const val CONTAINMENT_BOOST = 0.60f
    private const val VERSION_MISMATCH_PENALTY = 0.20f
    private const val SOURCE_AGREE_SIM = 0.85f
    private const val SOURCE_CONFLICT_SIM = 0.55f
    private const val SOURCE_ALBUM_AGREE_BOOST = 0.08f
    private const val YEAR_EXACT_BOOST = 0.06f
    private const val YEAR_NEAR_BOOST = 0.03f
    private const val UNINFORMATIVE_TITLE_WEIGHT = 0.15f
    private const val UNINFORMATIVE_DURATION_CLOSE = 0.35f
    private const val UNINFORMATIVE_DURATION_NEAR = 0.20f
    private const val DURATION_FAR_PENALTY = 0.25f
    private const val CLOSE_DURATION_MS = 2_000L
    private const val TITLE_OVERLAP = 0.55f

    data class Query(
        val artist: String,
        val title: String,
        val durationMs: Long = 0L,
        val filenameArtist: String? = null,
        val filenameTitle: String? = null,
        val artistIsPlaceholder: Boolean = false,
        /** Predominant tags (WiFi ID3 / library). Used to boost agreement and block HIGH on severe conflict. */
        val sourceArtist: String? = null,
        val sourceTitle: String? = null,
        val sourceAlbum: String? = null,
        /** Optional refine year from identify filters / song tag. */
        val preferYear: Int = 0,
    ) {
        val cleanTitle: String by lazy(LazyThreadSafetyMode.NONE) { stripTitleNoise(title) }
        val cleanCombinedAll: String by lazy(LazyThreadSafetyMode.NONE) {
            val qArtist = if (artistIsPlaceholder) "" else artist
            stripTitleNoise("$qArtist $title")
        }
        val cleanSourceTitle: String by lazy(LazyThreadSafetyMode.NONE) {
            sourceTitle?.let { stripTitleNoise(it) }.orEmpty()
        }
        val cleanFilenameTitle: String by lazy(LazyThreadSafetyMode.NONE) {
            filenameTitle?.let { stripTitleNoise(it) }.orEmpty()
        }
        val isUninformativeTitle: Boolean by lazy(LazyThreadSafetyMode.NONE) {
            titleUninformative(this)
        }
        val queryMarkers: Set<String> by lazy(LazyThreadSafetyMode.NONE) {
            strongVersionMarkers(title) + strongVersionMarkers(filenameTitle.orEmpty())
        }
        val cleanArtist: String by lazy(LazyThreadSafetyMode.NONE) {
            if (artistIsPlaceholder) "" else TrackMatchKeys.normalize(artist)
        }
        val cleanHintArtist: String by lazy(LazyThreadSafetyMode.NONE) {
            filenameArtist?.let { TrackMatchKeys.normalize(it) }.orEmpty()
        }
        val cleanSourceArtist: String by lazy(LazyThreadSafetyMode.NONE) {
            sourceArtist?.trim().orEmpty()
        }
        val cleanSourceAlbum: String by lazy(LazyThreadSafetyMode.NONE) {
            sourceAlbum?.trim().orEmpty()
        }
        val cleanSourceAll: String by lazy(LazyThreadSafetyMode.NONE) {
            val sa = cleanSourceArtist.takeUnless { isPlaceholderArtist(it) }.orEmpty()
            val st = sourceTitle.orEmpty()
            if (sa.isEmpty() && st.isEmpty()) "" else stripTitleNoise("$sa $st")
        }
    }

    private val titleNoiseCache: MutableMap<String, String> =
        java.util.Collections.synchronizedMap(
            object : java.util.LinkedHashMap<String, String>(256, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 1024
            },
        )

    /**
     * Clears internal noise stripping caches.
     */
    fun clearCaches() {
        titleNoiseCache.clear()
    }

    fun stripTitleNoise(raw: String): String {
        if (raw.isEmpty()) return ""
        titleNoiseCache[raw]?.let { return it }
        var t = raw
        t = FEAT_PAREN.replace(t, " ")
        var prev = ""
        while (prev != t) {
            prev = t
            t = SCORE_NOISE_PAREN.replace(t, " ")
            t = SCORE_NOISE_SUFFIX.replace(t, " ")
            t = PLUS_LYRICS.replace(t, " ")
            t = TRAILING_LYRICS.replace(t, " ")
            t = EMPTY_PARENS_BRACKETS.replace(t, " ")
            t = t.replace(WHITESPACE, " ").trim()
        }
        val result = TrackMatchKeys.normalize(t)
        titleNoiseCache[raw] = result
        return result
    }

    /**
     * Display/apply title: drop artist prefixes/suffixes, leading track numbers,
     * cosmetic mix/lyrics/video noise, while keeping live/remix/acoustic versions.
     */
    fun cleanIdentityTitle(
        raw: String,
        artist: String? = null,
    ): String {
        var t = raw.trim()
        if (t.isEmpty()) return t

        // 1. Initial pass stripping cosmetic brackets/parentheses and suffixes
        var prev = ""
        while (prev != t) {
            prev = t
            t = COSMETIC_PAREN.replace(t, " ")
            t = COSMETIC_SUFFIX.replace(t, " ")
            t = PLUS_LYRICS.replace(t, " ")
            t = TRAILING_LYRICS.replace(t, " ")
            t = EMPTY_PARENS_BRACKETS.replace(t, " ")
            t = t.replace(WHITESPACE, " ").trim()
        }

        // 2. Strip leading track numbers (e.g. "01. ", "01 - ", "1. ")
        t = stripLeadingTrackNumber(t)

        // 3. Strip artist name if present as prefix or suffix
        if (!artist.isNullOrBlank() && !isPlaceholderArtist(artist)) {
            t = stripArtistFromTitle(t, artist)
        }

        // 4. Secondary pass of track number and cosmetic noise
        t = stripLeadingTrackNumber(t)
        prev = ""
        while (prev != t) {
            prev = t
            t = COSMETIC_PAREN.replace(t, " ")
            t = COSMETIC_SUFFIX.replace(t, " ")
            t = PLUS_LYRICS.replace(t, " ")
            t = TRAILING_LYRICS.replace(t, " ")
            t = EMPTY_PARENS_BRACKETS.replace(t, " ")
            t = t.replace(WHITESPACE, " ").trim()
        }

        // 5. Strip enclosing quotes ("...", '...', “...”, «...»)
        t = stripEnclosingQuotes(t)

        // 6. Clean leading/trailing punctuation junk
        t = stripPunctuationJunk(t)

        return t.replace(WHITESPACE, " ").trim().ifBlank { raw.trim() }
    }

    fun stripLeadingTrackNumber(text: String): String {
        val s = text.trim()
        TRACK_NUMBER_PREFIX.matchEntire(s)?.let { return it.groupValues[1].trim() }
        ZERO_PADDED_TRACK.matchEntire(s)?.let { return it.groupValues[1].trim() }
        UNDERSCORE_TRACK.matchEntire(s)?.let { return it.groupValues[1].trim() }
        return s
    }

    fun stripArtistFromTitle(
        titleText: String,
        artist: String,
    ): String {
        var t = titleText.trim()
        val normArtist = TrackMatchKeys.normalize(artist)
        if (normArtist.isEmpty()) return t

        // Check prefix separated by dash, colon, pipe, or tilde: "Artist - Title"
        val sepMatch = ARTIST_TITLE_SEPARATOR.find(t)
        if (sepMatch != null) {
            val prefix = t.substring(0, sepMatch.range.first).trim()
            val suffix = t.substring(sepMatch.range.last + 1).trim()
            val normPrefix = TrackMatchKeys.normalize(prefix)
            val normSuffix = TrackMatchKeys.normalize(suffix)

            if (normPrefix == normArtist ||
                normPrefix.startsWith("$normArtist ") ||
                isArtistWithFeatures(normPrefix, normArtist)
            ) {
                if (suffix.isNotBlank()) t = suffix
            } else if (normSuffix == normArtist) {
                if (prefix.isNotBlank()) t = prefix
            }
        }

        // Check "Artist \"Title\"" without dash
        val quoteMatch = ARTIST_QUOTED_TITLE.matchEntire(t)
        if (quoteMatch != null) {
            val prefix = quoteMatch.groupValues[1].trim()
            val body = quoteMatch.groupValues[2].trim()
            if (TrackMatchKeys.normalize(prefix) == normArtist && body.isNotBlank()) {
                t = body
            }
        }

        // Check suffix "(by Artist)", "[by Artist]", "by Artist"
        val byParenMatch = BY_ARTIST_PAREN.find(t)
        if (byParenMatch != null) {
            val byArt = TrackMatchKeys.normalize(byParenMatch.groupValues[1])
            if (byArt == normArtist || byArt.contains(normArtist)) {
                t = t.substring(0, byParenMatch.range.first).trim()
            }
        }
        val bySuffixMatch = BY_ARTIST_SUFFIX.find(t)
        if (bySuffixMatch != null) {
            val byArt = TrackMatchKeys.normalize(bySuffixMatch.groupValues[1])
            if (byArt == normArtist) {
                t = t.substring(0, bySuffixMatch.range.first).trim()
            }
        }

        return t
    }

    private fun isArtistWithFeatures(
        normPrefix: String,
        normArtist: String,
    ): Boolean {
        if (!normPrefix.startsWith(normArtist)) return false
        val rest = normPrefix.removePrefix(normArtist).trimStart()
        return rest.startsWith("feat") || rest.startsWith("ft") || rest.startsWith("&") || rest.startsWith("x ")
    }

    private fun stripEnclosingQuotes(text: String): String {
        val s = text.trim()
        if (s.length >= 2) {
            val first = s.first()
            val last = s.last()
            if ((first == '"' && last == '"') ||
                (first == '\'' && last == '\'') ||
                (first == '“' && last == '”') ||
                (first == '«' && last == '»') ||
                (first == '「' && last == '」')
            ) {
                return s.substring(1, s.length - 1).trim()
            }
        }
        return s
    }

    private fun stripPunctuationJunk(text: String): String {
        var s = text.trim()
        while (s.isNotEmpty() && (
                s.startsWith("-") || s.startsWith("–") || s.startsWith("—") ||
                    s.startsWith(":") || s.startsWith("|") || s.startsWith("~") || s.startsWith(".") ||
                    s.startsWith(",") || s.startsWith("_") || s.startsWith("/") || s.startsWith("\\")
            )
        ) {
            s = s.drop(1).trim()
        }
        while (s.isNotEmpty() && (
                s.endsWith("-") || s.endsWith("–") || s.endsWith("—") ||
                    s.endsWith(":") || s.endsWith("|") || s.endsWith("~") || s.endsWith(",") ||
                    s.endsWith(".") || s.endsWith(";") || s.endsWith("_") || s.endsWith("/") || s.endsWith("\\")
            )
        ) {
            s = s.dropLast(1).trim()
        }
        return s.trim()
    }

    fun similarity(
        a: String,
        b: String,
    ): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1f
        val ta = a.split(' ').filter { it.isNotEmpty() }.toSet()
        val tb = b.split(' ').filter { it.isNotEmpty() }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0f
        val inter = ta.intersect(tb).size.toFloat()
        val union = ta.union(tb).size.toFloat()
        val j = inter / union
        val extra = (ta - tb) + (tb - ta)
        if ((a.contains(b) || b.contains(a)) && extra.size <= 1) {
            return max(j, CONTAINMENT_BOOST).coerceIn(0f, 1f)
        }
        return j.coerceIn(0f, 1f)
    }

    /**
     * Space-stripped similarity for sanitizer holes (`Fog n` ≈ `Fogón`) and
     * apostrophes (`I m` ≈ `I'm`). Token Jaccard stays the default.
     */
    fun compactSimilarity(
        a: String,
        b: String,
    ): Float {
        val ca = a.replace(" ", "")
        val cb = b.replace(" ", "")
        if (ca.isEmpty() || cb.isEmpty()) return 0f
        if (ca == cb) return 1f
        val short = if (ca.length <= cb.length) ca else cb
        val long = if (ca.length <= cb.length) cb else ca
        if (long.contains(short) && short.length >= 4) {
            return max(short.length.toFloat() / long.length, CONTAINMENT_BOOST).coerceIn(0f, 1f)
        }
        if (ca.length > 80 || cb.length > 80) return 0f
        val dist = PhoneticMatchHelper.levenshtein(ca, cb)
        return (1f - dist.toFloat() / max(ca.length, cb.length)).coerceIn(0f, 1f)
    }

    fun fieldSimilarity(
        a: String,
        b: String,
    ): Float = max(similarity(a, b), compactSimilarity(a, b))

    /** Title-only: also compare latin vs CJK/kana runs and pinyin heads. */
    fun titleFieldSimilarity(
        a: String,
        b: String,
    ): Float = max(fieldSimilarity(a, b), scriptRunSimilarity(a, b))

    /**
     * Compare latin vs CJK/kana runs separately so `Mirror Jing Zi` ≈ `Mirror`
     * and `夜鷹` ≈ a haystack that also contains `Yodaka`.
     */
    fun scriptRunSimilarity(
        a: String,
        b: String,
    ): Float {
        val ra = IdentifyQueryVariants.letterRuns(a)
        val rb = IdentifyQueryVariants.letterRuns(b)
        var best = 0f
        for (x in ra) {
            for (y in rb) {
                if (x.kind != y.kind) continue
                best =
                    max(
                        best,
                        max(similarity(x.normalized, y.normalized), compactSimilarity(x.normalized, y.normalized)),
                    )
            }
        }
        IdentifyQueryVariants.latinHeadDroppingPinyin(a)?.let { head ->
            val n = TrackMatchKeys.normalize(head)
            best = max(best, max(similarity(n, b), compactSimilarity(n, b)))
        }
        IdentifyQueryVariants.latinHeadDroppingPinyin(b)?.let { head ->
            val n = TrackMatchKeys.normalize(head)
            best = max(best, max(similarity(a, n), compactSimilarity(a, n)))
        }
        return best
    }

    /**
     * Keep catalog script + source script/pinyin when they complement each other.
     * Does not invent romanization: `夜鷹` + `Yodaka` → `夜鷹 (Yodaka)`.
     */
    fun preferBilingualTitle(
        catalog: String,
        source: String,
    ): String {
        val cat = cleanIdentityTitle(catalog).ifBlank { catalog.trim() }
        val src = source.trim()
        if (cat.isEmpty()) return src
        if (src.isEmpty()) return cat
        if (TrackMatchKeys.normalize(cat) == TrackMatchKeys.normalize(src)) return cat

        val catOther = IdentifyQueryVariants.hasOtherLetterScript(cat)
        val srcOther = IdentifyQueryVariants.hasOtherLetterScript(src)
        val catLatin = IdentifyQueryVariants.hasLatinLetter(cat)
        val srcLatin = IdentifyQueryVariants.hasLatinLetter(src)

        if (catOther && srcLatin && !catLatin) {
            val latin = IdentifyQueryVariants.latinLetters(src)
            if (latin.isNotEmpty() &&
                !TrackMatchKeys.normalize(cat).contains(TrackMatchKeys.normalize(latin))
            ) {
                return "$cat ($latin)"
            }
        }
        if (catLatin && srcOther && !catOther) {
            val other = IdentifyQueryVariants.otherLetters(src)
            if (other.isNotEmpty() &&
                !TrackMatchKeys.normalize(cat).contains(TrackMatchKeys.normalize(other))
            ) {
                return "$cat ($other)"
            }
        }
        val tail = IdentifyQueryVariants.pinyinTail(src)
        val head = IdentifyQueryVariants.latinHeadDroppingPinyin(src)
        if (tail != null && head != null && catLatin && !srcOther) {
            if (TrackMatchKeys.normalize(head) == TrackMatchKeys.normalize(cat)) {
                return "$cat ($tail)"
            }
        }
        return cat
    }

    fun shouldApplyBilingualTitle(
        catalog: String,
        source: String,
    ): Boolean {
        val merged = preferBilingualTitle(catalog, source)
        if (merged.isBlank()) return false
        val src = source.trim()
        if (merged == src) return false
        val catOther = IdentifyQueryVariants.hasOtherLetterScript(catalog)
        val srcOther = IdentifyQueryVariants.hasOtherLetterScript(source)
        if (catOther != srcOther) return true
        return IdentifyQueryVariants.pinyinTail(source) != null &&
            TrackMatchKeys.normalize(merged) != TrackMatchKeys.normalize(src)
    }

    /** Generic/blank album → `"$artist - Single"`; otherwise keep [current]. */
    fun fallbackAlbum(
        artist: String,
        current: String = "",
    ): String {
        val trimmed = current.trim()
        if (trimmed.isNotEmpty() && !isGenericAlbum(trimmed)) return trimmed
        return "${artist.ifBlank { "Unknown" }} - Single"
    }

    fun isGenericAlbum(album: String): Boolean {
        val a = album.trim()
        if (a.isEmpty()) return true
        return a.equals("Unknown Album", ignoreCase = true) ||
            a.equals("YouTube Music", ignoreCase = true) ||
            a.equals("YouTube", ignoreCase = true) ||
            a.equals("Single", ignoreCase = true) ||
            a.equals("Álbum", ignoreCase = true) ||
            a.equals("Album", ignoreCase = true)
    }

    fun isPreferredProvider(provider: String): Boolean {
        val p = provider.lowercase()
        return p.contains("deezer") ||
            p.contains("itunes") ||
            p.contains("apple") ||
            p.contains("listenbrainz") ||
            p.contains("musicbrainz") ||
            p == "catalog"
    }

    fun isYouTubeProvider(provider: String): Boolean = provider.contains("youtube", ignoreCase = true)

    fun strongVersionMarkers(raw: String): Set<String> {
        if (raw.isBlank()) return emptySet()
        return STRONG_MARKER_REGEX
            .findAll(raw.lowercase())
            .mapNotNull { canonicalizeStrongMarker(it.groupValues[1]) }
            .toSet()
    }

    /**
     * Score one catalog hit against the library query. Returns score in 0..1 and UI reasons.
     */
    fun score(
        query: Query,
        track: OnlineCatalogTrack,
    ): Pair<Float, List<String>> {
        val reasons = ArrayList<String>(4)
        var total = 0f

        val qTitle = query.cleanTitle
        val cTitle = stripTitleNoise(track.title)
        val qAll = query.cleanCombinedAll
        val cAll = stripTitleNoise("${track.artist} ${track.title}")
        val combinedSim = fieldSimilarity(qAll, cAll)
        val titleSim = titleFieldSimilarity(qTitle, cTitle)
        val identityBagMatch = combinedSim >= SOURCE_AGREE_SIM
        val uninformativeTitle = query.isUninformativeTitle

        if (uninformativeTitle) {
            total += UNINFORMATIVE_TITLE_WEIGHT * titleSim
        } else if (identityBagMatch) {
            // Filename was `Artist_Title` with spaces as `_`, so the query split is
            // wrong (`The` / `Doors Roadhouse Blues`) but artist+title together match.
            total += 0.70f * combinedSim
            when {
                combinedSim >= 0.98f -> reasons.add("título exacto")
                combinedSim >= 0.70f -> reasons.add("título similar")
            }
        } else {
            total += 0.40f * titleSim
            when {
                titleSim >= 0.98f -> reasons.add("título exacto")
                titleSim >= 0.70f -> reasons.add("título similar")
            }
        }

        val cArtist = TrackMatchKeys.normalize(track.artist)
        if (!identityBagMatch) {
            if (!query.artistIsPlaceholder) {
                val qArtist = query.cleanArtist
                val artistSim = fieldSimilarity(qArtist, cArtist)
                total += 0.30f * artistSim
                when {
                    artistSim >= 0.98f -> reasons.add("artista exacto")
                    artistSim >= 0.70f -> reasons.add("artista similar")
                }
            } else {
                val hintArtist = query.cleanHintArtist
                if (hintArtist.isNotEmpty()) {
                    val hintSim = fieldSimilarity(hintArtist, cArtist)
                    total += 0.30f * hintSim
                    if (hintSim >= 0.85f) reasons.add("archivo")
                } else {
                    // Unknown artist: do not punish the top hit hard.
                    total += 0.15f
                }
            }
        }

        val fileDur = query.durationMs
        val candDur = track.durationMs
        if (fileDur > 0L && candDur > 0L) {
            val diffSec = abs(fileDur - candDur) / 1000f
            val closeBoost = if (uninformativeTitle) UNINFORMATIVE_DURATION_CLOSE else 0.20f
            val nearBoost = if (uninformativeTitle) UNINFORMATIVE_DURATION_NEAR else 0.10f
            when {
                diffSec <= 2f -> {
                    total += closeBoost
                    val rounded = diffSec.toInt()
                    reasons.add(if (rounded <= 0) "duración exacta" else "duración ±${rounded}s")
                }

                diffSec <= 5f -> {
                    total += nearBoost
                }

                else -> {
                    total -= DURATION_FAR_PENALTY
                }
            }
        } else {
            total += 0.08f
        }

        val album = track.album
        when {
            album.isNotBlank() && !isGenericAlbum(album) -> total += 0.05f
            isGenericAlbum(album) -> total -= 0.03f
        }

        val srcAlbum = query.cleanSourceAlbum
        if (srcAlbum.isNotEmpty() && !isGenericAlbum(srcAlbum) &&
            album.isNotBlank() && !isGenericAlbum(album)
        ) {
            if (isLiveSessionAlbum(album) && !isLiveSessionAlbum(srcAlbum)) {
                reasons.add("álbum distinto")
            } else {
                val albumSim = sourceAlbumSimilarity(srcAlbum, album)
                when {
                    albumSim >= SOURCE_AGREE_SIM -> {
                        total += SOURCE_ALBUM_AGREE_BOOST
                        reasons.add("álbum coincidente")
                    }

                    albumSim < SOURCE_CONFLICT_SIM -> {
                        reasons.add("álbum distinto")
                    }
                }
            }
        }

        val srcArtist = query.cleanSourceArtist
        val srcTitle = query.cleanSourceTitle
        val srcAll = query.cleanSourceAll
        val srcCombined = if (srcAll.isNotEmpty()) fieldSimilarity(srcAll, cAll) else 0f
        // A first-underscore split (`Anibal` / `Troilo Barrio de Tango`) is not a real
        // artist/title conflict when the concatenated tags match the candidate.
        if (!identityBagMatch && srcCombined < SOURCE_AGREE_SIM) {
            if (srcArtist.isNotEmpty() && !isPlaceholderArtist(srcArtist)) {
                val srcArtistSim = fieldSimilarity(TrackMatchKeys.normalize(srcArtist), cArtist)
                if (srcArtistSim < SOURCE_CONFLICT_SIM) {
                    reasons.add("artista distinto")
                }
            }
        }
        // Filename `{artist}_{title}` with spaces as `_` stores artist+title in sourceTitle
        // (`Clever Girl Elm` vs catalog `Elm`). That is not a title conflict.
        // Real mismatch: ID3 title `Radiohead` vs catalog `Creep`.
        val sourceIsArtistPlusTitle =
            srcTitle.isNotEmpty() &&
                fieldSimilarity(srcTitle, cAll) >= SOURCE_AGREE_SIM
        if (srcTitle.isNotEmpty() &&
            !sourceIsArtistPlusTitle &&
            titleFieldSimilarity(srcTitle, cTitle) < SOURCE_CONFLICT_SIM
        ) {
            reasons.add("título distinto")
        }

        when {
            isPreferredProvider(track.provider) -> total += 0.03f
            isYouTubeProvider(track.provider) -> total -= 0.02f
        }

        val hintTitle = query.cleanFilenameTitle
        if (hintTitle.isNotEmpty()) {
            val hintSim = max(titleFieldSimilarity(hintTitle, cTitle), fieldSimilarity(hintTitle, cAll))
            if (hintSim >= 0.85f) {
                total += 0.05f
                if ("archivo" !in reasons) reasons.add("archivo")
            }
        }

        val preferYear = query.preferYear
        if (preferYear in 1000..9999 && track.year in 1000..9999) {
            val delta = abs(track.year - preferYear)
            when {
                delta == 0 -> {
                    total += YEAR_EXACT_BOOST
                    reasons.add("año coincidente")
                }

                delta <= 1 -> {
                    total += YEAR_NEAR_BOOST
                }
            }
        }

        val extraMarkers = strongVersionMarkers(track.title) - query.queryMarkers
        if (extraMarkers.isNotEmpty()) {
            total -= VERSION_MISMATCH_PENALTY
            val label = extraMarkers.first()
            reasons.add("versión distinta ($label)")
        }

        return total.coerceIn(0f, 1f) to reasons
    }

    fun toCandidate(
        track: OnlineCatalogTrack,
        score: Float,
        reasons: List<String>,
    ): IdentifyCandidate {
        val cleaned = cleanIdentityTitle(track.title, track.artist).ifBlank { track.title }
        return IdentifyCandidate(
            track =
                if (cleaned == track.title) {
                    track
                } else {
                    track.withIdentity { copy(title = cleaned) }
                },
            score = score,
            reasons = reasons,
        )
    }

    /**
     * Dedupe by normalized (artist, title, album), keep best score, sort desc, trim to [limit]
     * and drop weak tail relative to #1. Prefer catalog providers over YouTube when both exist.
     * Pass [limit] = [Int.MAX_VALUE] (or a large page) when expanding “mostrar más”.
     */
    fun rank(
        query: Query,
        tracks: List<OnlineCatalogTrack>,
        limit: Int = TOP_N,
    ): List<IdentifyCandidate> {
        if (tracks.isEmpty() || limit <= 0) return emptyList()

        val preferred = tracks.filter { !isYouTubeProvider(it.provider) }
        val pool =
            if (preferred.isEmpty()) {
                tracks
            } else {
                val bestPreferred =
                    preferred.maxOfOrNull<OnlineCatalogTrack, Float> { t ->
                        if (t.title.isBlank() || TrackMatchKeys.normalize(t.artist).isEmpty()) 0f else score(query, t).first
                    } ?: 0f
                if (bestPreferred < MEDIUM_SCORE && tracks.size > preferred.size) tracks else preferred
            }

        val bestByKey = LinkedHashMap<String, IdentifyCandidate>()
        for (track in pool) {
            if (track.title.isBlank()) continue
            if (TrackMatchKeys.normalize(track.artist).isEmpty()) continue
            val (s, reasons) = score(query, track)
            val key = dedupeKey(track.artist, track.title, track.album)
            val existing = bestByKey[key]
            if (existing != null && s <= existing.score) continue
            val candidate = toCandidate(track, s, reasons)
            bestByKey[key] = candidate
        }

        val markerCounts = java.util.IdentityHashMap<IdentifyCandidate, Int>(bestByKey.size)
        for (c in bestByKey.values) {
            markerCounts[c] = strongVersionMarkers(c.title).size
        }
        val ranked =
            bestByKey.values.sortedWith(
                compareByDescending<IdentifyCandidate> { it.score }
                    .thenBy { markerCounts[it] ?: 0 },
            )
        if (ranked.isEmpty()) return emptyList()

        val topScore = ranked.first().score
        val capped = if (limit == Int.MAX_VALUE) ranked else ranked.take(limit)
        val trimmed =
            capped.filterIndexed { index, c ->
                index < 3 || c.score >= topScore - TAIL_RELATIVE_CUTOFF
            }
        return trimmed
    }

    /**
     * Keep [existing] order (already shown), append new ranked hits not already present.
     * Avoids reshuffling the visible list when loading more pages.
     */
    fun appendCandidates(
        existing: List<IdentifyCandidate>,
        newcomers: List<IdentifyCandidate>,
    ): List<IdentifyCandidate> {
        if (newcomers.isEmpty()) return existing
        if (existing.isEmpty()) return newcomers
        val seen = existing.map { dedupeKey(it.artist, it.title, it.album) }.toHashSet()
        val out = existing.toMutableList()
        for (c in newcomers.sortedByDescending { it.score }) {
            val key = dedupeKey(c.artist, c.title, c.album)
            if (key in seen) continue
            seen.add(key)
            out.add(c)
        }
        return out
    }

    fun confidence(
        ranked: List<IdentifyCandidate>,
        query: Query? = null,
    ): IdentifyConfidence {
        if (ranked.isEmpty()) return IdentifyConfidence.NONE
        val top = ranked.first()
        val gap = if (ranked.size >= 2) top.score - ranked[1].score else 1f
        var base =
            when {
                top.score >= HIGH_SCORE && gap >= HIGH_GAP -> IdentifyConfidence.HIGH
                top.score >= MEDIUM_SCORE -> IdentifyConfidence.MEDIUM
                else -> IdentifyConfidence.LOW
            }
        val genericTitle =
            query != null &&
                (titleUninformative(query) || isGenericIdentifyTitle(query.title))
        if (isYouTubeProvider(top.provider) || hasSevereConflict(top.reasons) || genericTitle) {
            if (base == IdentifyConfidence.HIGH) base = IdentifyConfidence.MEDIUM
        }
        if (query != null &&
            base != IdentifyConfidence.HIGH &&
            !genericTitle &&
            !isYouTubeProvider(top.provider) &&
            !hasSevereConflict(top.reasons) &&
            uniqueCloseDuration(ranked, query) &&
            titleOverlaps(query, top.track)
        ) {
            return IdentifyConfidence.HIGH
        }
        if (query != null &&
            base != IdentifyConfidence.HIGH &&
            query.artistIsPlaceholder &&
            !genericTitle &&
            !isYouTubeProvider(top.provider) &&
            !hasSevereConflict(top.reasons) &&
            top.score >= MEDIUM_SCORE &&
            sourceMatchesConcatenatedIdentity(query, top.track)
        ) {
            return IdentifyConfidence.HIGH
        }
        return base
    }

    private fun sourceMatchesConcatenatedIdentity(
        query: Query,
        track: OnlineCatalogTrack,
    ): Boolean {
        val src = query.sourceTitle?.let { query.cleanSourceTitle } ?: query.cleanTitle
        if (src.isEmpty()) return false
        val cAll = stripTitleNoise("${track.artist} ${track.title}")
        return fieldSimilarity(src, cAll) >= SOURCE_AGREE_SIM
    }

    private fun uniqueCloseDuration(
        ranked: List<IdentifyCandidate>,
        query: Query,
    ): Boolean {
        if (query.durationMs <= 0L) return false
        val close =
            ranked.filter { candidate ->
                candidate.durationMs > 0L &&
                    abs(candidate.durationMs - query.durationMs) <= CLOSE_DURATION_MS
            }
        return close.size == 1 && close.first().track.id == ranked.first().track.id
    }

    private fun titleOverlaps(
        query: Query,
        track: OnlineCatalogTrack,
    ): Boolean {
        val qTitle = query.cleanTitle
        val cTitle = stripTitleNoise(track.title)
        if (qTitle.isEmpty() || cTitle.isEmpty()) return false
        if (titleFieldSimilarity(qTitle, cTitle) >= TITLE_OVERLAP) return true
        val hint = query.cleanFilenameTitle
        return hint.isNotEmpty() && titleFieldSimilarity(hint, cTitle) >= TITLE_OVERLAP
    }

    private fun titleUninformative(query: Query): Boolean {
        val title = query.sourceTitle ?: query.title
        val artist =
            query.sourceArtist
                ?: query.artist.takeUnless { query.artistIsPlaceholder || isPlaceholderArtist(it) }
        return titleCollidesWithArtistOrAlbum(title, artist, query.sourceAlbum)
    }

    /** Short/common titles that match too many catalog hits (`Castle`, `Black Hole`). */
    fun isGenericIdentifyTitle(title: String): Boolean {
        val t = TrackMatchKeys.normalize(title)
        if (t.isEmpty() || t in GENERIC_IDENTIFY_TITLES) return true
        val tokens = t.split(' ').filter { it.isNotEmpty() }
        return tokens.size == 1 && tokens[0].length <= 2
    }

    fun hasSevereConflict(reasons: List<String>): Boolean =
        reasons.any { reason ->
            reason.startsWith("versión distinta") ||
                reason.startsWith("álbum distinto") ||
                reason.startsWith("artista distinto") ||
                reason.startsWith("título distinto")
        }

    private fun sourceAlbumSimilarity(
        source: String,
        candidate: String,
    ): Float {
        if (albumNamesMatch(source, candidate)) return 1f
        return similarity(TrackMatchKeys.normalize(source), TrackMatchKeys.normalize(candidate))
    }

    /**
     * Title tag is the artist or album name (rips / MediaStore), so it is not a
     * usable recording title. Placeholder artist / generic album do not count.
     */
    fun titleCollidesWithArtistOrAlbum(
        title: String,
        artist: String? = null,
        album: String? = null,
    ): Boolean {
        val t = TrackMatchKeys.normalize(title)
        if (t.isEmpty()) return false
        val a = artist?.trim().orEmpty()
        if (a.isNotEmpty() && !isPlaceholderArtist(a) && TrackMatchKeys.normalize(a) == t) {
            return true
        }
        val alb = album?.trim().orEmpty()
        return alb.isNotEmpty() && !isGenericAlbum(alb) && TrackMatchKeys.normalize(alb) == t
    }

    /**
     * Default catalog query. When the title is the artist name, search artist+album
     * (or artist alone) instead of repeating the artist as a track title.
     */
    fun catalogSearchText(
        artist: String,
        title: String,
        album: String = "",
        artistIsPlaceholder: Boolean = false,
    ): String {
        val artistOk = !artistIsPlaceholder && artist.isNotBlank() && !isPlaceholderArtist(artist)
        val albumOk = album.isNotBlank() && !isGenericAlbum(album)
        if (!artistOk) return title.trim()
        if (titleCollidesWithArtistOrAlbum(title, artist, album = null)) {
            return if (albumOk) "$artist $album".trim() else artist.trim()
        }
        return "$artist $title".trim()
    }

    fun isPlaceholderArtist(artist: String): Boolean {
        val a = artist.trim()
        return a.isEmpty() ||
            a.equals("Unknown Artist", ignoreCase = true) ||
            a == "YouTube Artist" ||
            a == "Enlace Web" ||
            isTrackNumberLabel(a)
    }

    fun dedupeKey(
        artist: String,
        title: String,
        album: String,
    ): String = "${TrackMatchKeys.normalize(artist)}|${stripTitleNoise(title)}|${TrackMatchKeys.normalize(album)}"

    private fun canonicalizeStrongMarker(token: String): String? {
        val t = token.lowercase()
        return when (t) {
            "live", "concert", "performance", "session" -> "live"
            "letra", "letras", "lyric", "lyrics" -> "lyrics"
            "remix", "bootleg", "cover", "karaoke", "acoustic" -> t
            else -> null
        }
    }

    private val FEAT_PAREN =
        Regex(
            """\s*[\(\[][^)\]]*?\bfeat\.?\b[^)\]]*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
    private val COSMETIC_BODY =
        """(?:official\s+)?(?:music\s+)?video|""" +
            """video\s+oficial|v[ií]deo\s+oficial|videoclip(?:\s+oficial)?|video\s*clip|""" +
            """(?:official\s+)?(?:hd|4k|uhd)\s+video|video\s+(?:hd|4k|uhd)|""" +
            """(?:official\s+)?audio|audio\s+oficial|audio(?:\s+completo)?|full\s+(?:audio|song|track)|""" +
            """hq\s+audio|high\s+quality(?:\s+audio)?|""" +
            """(?:official\s+)?lyrics?\s+video|video\s+con\s+letra|video\s+l[ií]rico|with\s+lyrics?|con\s+letra|""" +
            """lyrics?|letras?|""" +
            """(?:official\s+)?visuali[sz]er|""" +
            """\d{4}\s+remaster(?:ed)?(?:\s+version)?|""" +
            """(?:digital|anniversary)?\s*remaster(?:ed)?(?:\s+\d{4})?(?:\s+version)?|""" +
            """album\s+version|single\s+version|album\s+track|""" +
            """original\s+mix|radio\s+edit|explicit(?:\s+version)?|clean(?:\s+version)?|""" +
            """(?:1080p|720p|4k|hd|hq|uhd|320\s*kbps|lossless|flac|mp3)"""

    private val SCORE_NOISE_BODY =
        """$COSMETIC_BODY|live|concert|performance|session|remix|bootleg|cover|karaoke|acoustic"""

    private val SCORE_NOISE_PAREN =
        Regex(
            """\s*[\(\[]\s*($SCORE_NOISE_BODY)\s*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
    private val SCORE_NOISE_SUFFIX =
        Regex(
            """\s*[-–—|~]\s*($SCORE_NOISE_BODY)\s*$""",
            RegexOption.IGNORE_CASE,
        )
    private val COSMETIC_PAREN =
        Regex(
            """\s*[\(\[]\s*($COSMETIC_BODY)\s*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
    private val COSMETIC_SUFFIX =
        Regex(
            """\s*[\-–—|~]\s*($COSMETIC_BODY)\s*$""",
            RegexOption.IGNORE_CASE,
        )
    private val PLUS_LYRICS =
        Regex(
            """\s*[+|]\s*(?:letras?|lyrics?)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val TRAILING_LYRICS =
        Regex(
            """\s+(?:letras?|lyrics?)\s*$""",
            RegexOption.IGNORE_CASE,
        )
    private val EMPTY_PARENS_BRACKETS = Regex("""\s*[\(\[\{【]\s*[\)\]\}】]""")
    private val ARTIST_TITLE_SEPARATOR = Regex("""\s*[\-–—:|~]\s+|\s+[\-–—]\s*|_-_""")
    private val ARTIST_QUOTED_TITLE = Regex("""^(.+?)\s+["“'«](.+)["”'»]$""")
    private val BY_ARTIST_PAREN = Regex("""\s*[\(\[]\s*by\s+(.+?)\s*[\)\]]\s*$""", RegexOption.IGNORE_CASE)
    private val BY_ARTIST_SUFFIX = Regex("""\s+by\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val TRACK_NUMBER_PREFIX = Regex("""^(?:(?:\d{1,3}[-.]\d{1,2})|\d{1,3})\s*[\.\-–—]\s*(.+)$""")
    private val ZERO_PADDED_TRACK = Regex("""^0\d{1,2}\s+(.+)$""")
    private val UNDERSCORE_TRACK = Regex("""^\d{1,3}_+(.+)$""")
    private val GENERIC_IDENTIFY_TITLES =
        setOf(
            "black hole",
            "castle",
            "computer",
            "d",
            "rose",
            "flashback",
            "sauna",
            "demo",
            "instrumental",
            "remix",
            "intro",
            "outro",
            "untitled",
            "title",
            "theme",
            "ost",
            "soundtrack",
            "bonus",
            "bonus track",
            "track",
            "pista",
        )
    private val WHITESPACE = Regex("""\s+""")
    private val STRONG_MARKER_REGEX =
        Regex(
            """\b(live|concert|performance|session|letra|letras|lyrics?|remix|bootleg|cover|karaoke|acoustic)\b""",
            RegexOption.IGNORE_CASE,
        )
}
