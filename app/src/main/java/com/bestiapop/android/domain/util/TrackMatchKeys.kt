package com.bestiapop.android.domain.util

import com.bestiapop.android.data.model.Album
import com.bestiapop.android.data.model.CatalogAlbum
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackMeta
import com.bestiapop.android.data.model.isRemote
import com.bestiapop.android.data.util.albumTrackDisplayNumber
import java.text.Normalizer
import kotlin.math.abs

/**
 * Shared artist+title matching keys used by radio, downloads, imports, and library lookups.
 * [normalize] folds case, punctuation, and diacritics (so "canción" ≡ "cancion").
 */
object TrackMatchKeys {
    private val COMBINING_MARKS = Regex("\\p{Mn}+")
    private val PUNCT = Regex("[\\p{Punct}\\p{IsPunctuation}]")
    private val WHITESPACE = Regex("\\s+")

    const val DEFAULT_CACHE_CAPACITY = 2000
    const val MAX_CACHE_CEILING = 50_000

    @Volatile
    private var maxNormalizeEntries = DEFAULT_CACHE_CAPACITY

    @Volatile
    private var maxCandidateKeysEntries = DEFAULT_CACHE_CAPACITY

    private val normalizeCache =
        object : java.util.LinkedHashMap<String, String>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > maxNormalizeEntries
        }

    private val candidateKeysCache =
        object : java.util.LinkedHashMap<String, List<String>>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<String>>?): Boolean = size > maxCandidateKeysEntries
        }

    private val cacheLock = Any()

    val currentNormalizeCacheCapacity: Int
        get() = maxNormalizeEntries

    val currentCandidateKeysCacheCapacity: Int
        get() = maxCandidateKeysEntries

    val normalizeCacheSize: Int
        get() = synchronized(cacheLock) { normalizeCache.size }

    val candidateKeysCacheSize: Int
        get() = synchronized(cacheLock) { candidateKeysCache.size }

    /**
     * Level 1: Dynamically scales the normalization and candidate match key LRU caches
     * based on library size to prevent cache thrashing for libraries with >1,000 songs.
     * Capped at [MAX_CACHE_CEILING] to maintain clean memory behavior.
     */
    fun ensureCapacity(librarySize: Int) {
        if (librarySize <= 0) return
        val target = (librarySize * 3).coerceIn(DEFAULT_CACHE_CAPACITY, MAX_CACHE_CEILING)
        synchronized(cacheLock) {
            if (target > maxNormalizeEntries) {
                maxNormalizeEntries = target
            }
            if (target > maxCandidateKeysEntries) {
                maxCandidateKeysEntries = target
            }
        }
    }

    fun clearCaches() {
        synchronized(cacheLock) {
            normalizeCache.clear()
            candidateKeysCache.clear()
            maxNormalizeEntries = DEFAULT_CACHE_CAPACITY
            maxCandidateKeysEntries = DEFAULT_CACHE_CAPACITY
        }
    }

    private fun hasNonAscii(s: String): Boolean {
        for (i in 0 until s.length) {
            if (s[i].code > 127) return true
        }
        return false
    }

    fun normalize(value: String): String {
        if (value.isEmpty()) return ""
        val cacheCandidate = value.length <= 80
        if (cacheCandidate) {
            synchronized(cacheLock) {
                normalizeCache[value]?.let { return it }
            }
        }

        val base =
            if (hasNonAscii(value)) {
                Normalizer.normalize(value, Normalizer.Form.NFD).replace(COMBINING_MARKS, "")
            } else {
                value
            }

        val result =
            base
                .lowercase()
                .replace(PUNCT, " ")
                .replace(WHITESPACE, " ")
                .trim()

        if (cacheCandidate) {
            synchronized(cacheLock) {
                normalizeCache[value] = result
            }
        }
        return result
    }

    /** Substring match after [normalize] (blank [needle] matches everything). */
    fun containsNormalized(
        haystack: String,
        needle: String,
    ): Boolean {
        if (needle.isBlank()) return true
        val n = normalize(needle)
        if (n.isEmpty()) return false
        return normalize(haystack).contains(n)
    }

    /**
     * Checks if [haystack] matches a query using full substring matching first,
     * and multi-token matching (all tokens must be present in the normalized haystack) as fallback.
     */
    fun matchesQuery(
        haystack: String,
        query: String,
    ): Boolean {
        if (query.isBlank()) return true
        val normalizedQuery = normalize(query)
        if (normalizedQuery.isEmpty()) return false
        val tokens = normalizedQuery.split(' ').filter { it.isNotEmpty() }
        return matchesQuery(haystack, normalizedQuery, tokens)
    }

    fun foldRomajiVowels(text: String): String {
        if (text.isEmpty()) return ""
        return text
            .replace("ou", "o")
            .replace("oo", "o")
            .replace("oh", "o")
            .replace("ei", "e")
            .replace("ee", "e")
    }

    internal val SEARCH_STOP_WORDS =
        setOf(
            "the",
            "a",
            "an",
            "el",
            "la",
            "los",
            "las",
            "un",
            "una",
            "unos",
            "unas",
            "de",
            "del",
            "by",
            "and",
            "y",
            "und",
            "et",
            "con",
            "with",
            "feat",
            "ft",
            "featuring",
            "vs",
            "versus",
            "cancion",
            "tema",
            "song",
            "track",
            "album",
            "disco",
            "musica",
        )

    /**
     * Level 1 primitive: Ultra-fast match against a pre-normalized haystack (from searchHaystack).
     * Zero string allocations, zero ICU Normalizer calls, zero regex executions.
     */
    fun matchesNormalizedHaystack(
        haystack: String,
        normalizedQuery: String,
        queryTokens: List<String> = emptyList(),
        foldedQuery: String? = null,
        meaningfulTokens: List<String>? = null,
    ): Boolean {
        if (normalizedQuery.isEmpty()) return true
        if (haystack.contains(normalizedQuery)) return true

        val tokens = if (queryTokens.isNotEmpty()) queryTokens else normalizedQuery.split(' ').filter { it.isNotEmpty() }
        if (tokens.size > 1 && tokens.all { token -> haystack.contains(token) }) return true

        val mTokens =
            meaningfulTokens ?: if (tokens.size > 1) {
                tokens.filterNot { it in SEARCH_STOP_WORDS }
            } else {
                emptyList()
            }
        if (mTokens.isNotEmpty() && mTokens.size < tokens.size && mTokens.all { token -> haystack.contains(token) }) {
            return true
        }

        val fQuery = foldedQuery ?: foldRomajiVowels(normalizedQuery)
        if (fQuery != normalizedQuery && haystack.contains(fQuery)) {
            return true
        }

        return false
    }

    /**
     * Level 1 primitive: Checks if [haystack] matches pre-computed [normalizedQuery] and [queryTokens].
     * Avoids re-normalizing the query or re-splitting tokens when filtering collections.
     */
    fun matchesQuery(
        haystack: String,
        normalizedQuery: String,
        queryTokens: List<String> = emptyList(),
    ): Boolean {
        if (normalizedQuery.isEmpty()) return true
        if (matchesNormalizedHaystack(haystack, normalizedQuery, queryTokens)) return true
        val normalizedHaystack = normalize(haystack)
        if (normalizedHaystack.contains(normalizedQuery)) return true
        val tokens = if (queryTokens.isNotEmpty()) queryTokens else normalizedQuery.split(' ').filter { it.isNotEmpty() }
        if (tokens.size > 1 && tokens.all { token -> normalizedHaystack.contains(token) }) return true

        // Stop words / connector filtering (e.g. "Yellow by Coldplay", "The Beatles", "Guns and Roses")
        val meaningfulTokens = if (tokens.size > 1) tokens.filterNot { it in SEARCH_STOP_WORDS } else emptyList()
        if (meaningfulTokens.isNotEmpty() && meaningfulTokens.size < tokens.size &&
            meaningfulTokens.all { token -> normalizedHaystack.contains(token) }
        ) {
            return true
        }

        // 1. Romaji vowel folding check (e.g. teikoku <-> tekoku, tokyo <-> toukyou)
        val foldedHaystack = foldRomajiVowels(normalizedHaystack)
        val foldedQuery = foldRomajiVowels(normalizedQuery)
        if (foldedHaystack != normalizedHaystack || foldedQuery != normalizedQuery) {
            if (foldedHaystack.contains(foldedQuery)) return true
            val foldedTokens =
                if (queryTokens.isNotEmpty()) {
                    queryTokens.map { foldRomajiVowels(it) }
                } else {
                    foldedQuery.split(' ').filter { it.isNotEmpty() }
                }
            if (foldedTokens.size > 1 && foldedTokens.all { token -> foldedHaystack.contains(token) }) return true
        }

        // 2. Japanese & non-Latin aliases expansion
        for ((_, aliases) in MetadataSplitter.allKnownArtistAliases()) {
            val matchingAlias = aliases.firstOrNull { normalizedHaystack.contains(normalize(it)) }
            if (matchingAlias != null) {
                for (alias in aliases) {
                    val normAlias = normalize(alias)
                    if (normAlias == normalize(matchingAlias)) continue
                    val expanded = normalizedHaystack.replace(normalize(matchingAlias), normAlias)
                    if (expanded.contains(normalizedQuery) || foldRomajiVowels(expanded).contains(foldedQuery)) return true
                }
            } else {
                val queryAlias = aliases.firstOrNull { normalizedQuery.contains(normalize(it)) }
                if (queryAlias != null) {
                    for (alias in aliases) {
                        val normAlias = normalize(alias)
                        if (normAlias == normalize(queryAlias)) continue
                        val expandedQuery = normalizedQuery.replace(normalize(queryAlias), normAlias)
                        if (normalizedHaystack.contains(expandedQuery) ||
                            foldedHaystack.contains(foldRomajiVowels(expandedQuery))
                        ) {
                            return true
                        }
                    }
                }
            }
        }

        // 3. Transliteration for non-Latin scripts in haystack
        if (hasNonAscii(haystack)) {
            val transliterated = normalize(NaturalTextOrder.transliterateToLatin(haystack))
            if (transliterated.isNotEmpty() && transliterated != normalizedHaystack) {
                if (transliterated.contains(normalizedQuery) || transliterated.contains(foldedQuery)) return true
                val foldedTrans = foldRomajiVowels(transliterated)
                if (foldedTrans.contains(normalizedQuery) || foldedTrans.contains(foldedQuery)) return true
                val tTokens = if (queryTokens.isNotEmpty()) queryTokens else normalizedQuery.split(' ').filter { it.isNotEmpty() }
                if (tTokens.size > 1 &&
                    tTokens.all { token -> transliterated.contains(token) || foldedTrans.contains(foldRomajiVowels(token)) }
                ) {
                    return true
                }
            }
        }

        // 4. Transliteration for non-Latin scripts in query (e.g. searching Cyrillic/Greek/Japanese against Latin library)
        if (hasNonAscii(normalizedQuery)) {
            val transQuery = normalize(NaturalTextOrder.transliterateToLatin(normalizedQuery))
            if (transQuery.isNotEmpty() && transQuery != normalizedQuery) {
                if (normalizedHaystack.contains(transQuery)) return true
                val foldedTransQuery = foldRomajiVowels(transQuery)
                if (foldedHaystack.contains(foldedTransQuery) || normalizedHaystack.contains(foldedTransQuery)) return true
                val qTokens = transQuery.split(' ').filter { it.isNotEmpty() }
                if (qTokens.size > 1 &&
                    qTokens.all { token -> normalizedHaystack.contains(token) || foldedHaystack.contains(foldRomajiVowels(token)) }
                ) {
                    return true
                }
            }
        }

        return false
    }

    fun matchKey(
        artist: String,
        title: String,
    ): String {
        val a = normalize(artist)
        val t = normalize(title)
        return composeKey(a, t)
    }

    /** Level 1: Combines two pre-normalized strings into a composite key ($part1|$part2). */
    fun composeKey(
        part1: String,
        part2: String,
    ): String {
        if (part1.isEmpty() || part2.isEmpty()) return ""
        return "$part1|$part2"
    }

    /** Level 1: Combines pre-normalized components without re-executing Normalizer or Regex. */
    fun matchKeyPreNormalized(
        normalizedArtist: String,
        normalizedTitle: String,
    ): String = composeKey(normalizedArtist, normalizedTitle)

    private val PARENTHESES_REGEX = Regex("""[\(\[\{]([^\)\]\}]+)[\)\]\}]""")

    private fun isJapaneseText(text: String): Boolean {
        for (i in 0 until text.length) {
            val ch = text[i]
            if (ch in '\u3040'..'\u309F' || ch in '\u30A0'..'\u30FF' || ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF') {
                return true
            }
        }
        return false
    }

    private fun katakanaToHiragana(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch in '\u30A1'..'\u30F6') {
                sb.append((ch.code - 0x60).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun phoneticTextVariants(text: String): Set<String> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptySet()
        val variants = LinkedHashSet<String>()
        variants.add(trimmed)

        // 1. Compact & underscore normalizations (e.g. "Nichijou_seikatsu" <-> "Nichijou seikatsu" <-> "nichijouseikatsu")
        val compact = trimmed.replace(" ", "").replace("_", "")
        if (compact.isNotEmpty() && compact != trimmed) {
            variants.add(compact)
        }
        if (trimmed.contains('_')) {
            variants.add(trimmed.replace('_', ' '))
        }

        // 2. Word-final / loanword ending: -i <-> -y, -ii <-> -y (e.g. neoteni <-> neoteny, party <-> parti)
        if (trimmed.endsWith("i", ignoreCase = true) && !trimmed.endsWith("ii", ignoreCase = true)) {
            variants.add(trimmed.dropLast(1) + (if (trimmed.last().isUpperCase()) "Y" else "y"))
        } else if (trimmed.endsWith("ii", ignoreCase = true)) {
            variants.add(trimmed.dropLast(2) + (if (trimmed.last().isUpperCase()) "Y" else "y"))
        } else if (trimmed.endsWith("y", ignoreCase = true)) {
            variants.add(trimmed.dropLast(1) + (if (trimmed.last().isUpperCase()) "I" else "i"))
            variants.add(trimmed.dropLast(1) + (if (trimmed.last().isUpperCase()) "II" else "ii"))
        }

        // 3. Romaji long vowels: ou <-> o, oo <-> o, oh <-> o, ei <-> e, ee <-> e
        if (trimmed.contains("ou", ignoreCase = true)) {
            variants.add(trimmed.replace("ou", "o").replace("OU", "O").replace("Ou", "O"))
        }
        if (trimmed.contains("oo", ignoreCase = true)) {
            variants.add(trimmed.replace("oo", "o").replace("OO", "O").replace("Oo", "O"))
        }
        if (trimmed.contains("oh", ignoreCase = true)) {
            variants.add(trimmed.replace("oh", "o").replace("OH", "O").replace("Oh", "O"))
        }
        if (trimmed.contains("ei", ignoreCase = true)) {
            variants.add(trimmed.replace("ei", "e").replace("EI", "E").replace("Ei", "E"))
        }
        if (trimmed.contains("ee", ignoreCase = true)) {
            variants.add(trimmed.replace("ee", "e").replace("EE", "E").replace("Ee", "E"))
        }

        // 4. Consonant variations: jyo <-> jo / zyo, jya <-> ja, jyu <-> ju, shi <-> si, chi <-> ti, tsu <-> tu, fu <-> hu
        if (trimmed.contains("jyo", ignoreCase = true)) {
            variants.add(trimmed.replace("jyo", "jo").replace("Jyo", "Jo").replace("JYO", "JO"))
            variants.add(trimmed.replace("jyo", "zyo").replace("Jyo", "Zyo").replace("JYO", "ZYO"))
        } else if (trimmed.contains("jo", ignoreCase = true)) {
            variants.add(trimmed.replace("jo", "jyo").replace("Jo", "Jyo").replace("JO", "JYO"))
        }
        if (trimmed.contains("jya", ignoreCase = true)) {
            variants.add(trimmed.replace("jya", "ja").replace("Jya", "Ja").replace("JYA", "JA"))
        } else if (trimmed.contains("ja", ignoreCase = true)) {
            variants.add(trimmed.replace("ja", "jya").replace("Ja", "Jya").replace("JA", "JYA"))
        }
        if (trimmed.contains("jyu", ignoreCase = true)) {
            variants.add(trimmed.replace("jyu", "ju").replace("Jyu", "Ju").replace("JYU", "JU"))
        } else if (trimmed.contains("ju", ignoreCase = true)) {
            variants.add(trimmed.replace("ju", "jyu").replace("Ju", "Jyu").replace("JU", "JYU"))
        }
        if (trimmed.contains("shi", ignoreCase = true)) {
            variants.add(trimmed.replace("shi", "si").replace("Shi", "Si").replace("SHI", "SI"))
        } else if (trimmed.contains("si", ignoreCase = true)) {
            variants.add(trimmed.replace("si", "shi").replace("Si", "Shi").replace("SI", "SHI"))
        }
        if (trimmed.contains("chi", ignoreCase = true)) {
            variants.add(trimmed.replace("chi", "ti").replace("Chi", "Ti").replace("CHI", "TI"))
        } else if (trimmed.contains("ti", ignoreCase = true)) {
            variants.add(trimmed.replace("ti", "chi").replace("Ti", "Chi").replace("TI", "CHI"))
        }
        if (trimmed.contains("tsu", ignoreCase = true)) {
            variants.add(trimmed.replace("tsu", "tu").replace("Tsu", "Tu").replace("TSU", "TU"))
        } else if (trimmed.contains("tu", ignoreCase = true)) {
            variants.add(trimmed.replace("tu", "tsu").replace("Tu", "Tsu").replace("TU", "TSU"))
        }
        if (trimmed.contains("fu", ignoreCase = true)) {
            variants.add(trimmed.replace("fu", "hu").replace("Fu", "Hu").replace("FU", "HU"))
        } else if (trimmed.contains("hu", ignoreCase = true)) {
            variants.add(trimmed.replace("hu", "fu").replace("Hu", "Fu").replace("HU", "FU"))
        }

        return variants
    }

    /**
     * Level 1: Generates candidate match keys for an artist + title pair.
     * Includes canonical matchKey, transliterated non-Latin characters,
     * Japanese Romaji loanwords/phonetics, r/l variations, bilingual/parenthesized sub-parts,
     * and cosmetic-noise-stripped titles.
     */
    fun candidateMatchKeys(
        artist: String,
        title: String,
    ): List<String> {
        val cacheKey = "$artist\u0000$title"
        synchronized(cacheLock) {
            candidateKeysCache[cacheKey]?.let { return it }
        }

        val canonical = matchKey(artist, title)
        if (canonical.isEmpty()) return emptyList()

        val cleanArt = artist.trimEnd('.', ' ', '-', ':')
        val transArtist = NaturalTextOrder.transliterateToLatin(artist)
        val cleanTransArtist = NaturalTextOrder.transliterateToLatin(cleanArt)
        val artistVariants = LinkedHashSet<String>()
        artistVariants.add(artist)
        if (cleanArt.isNotBlank()) artistVariants.add(cleanArt)
        if (transArtist.isNotBlank()) artistVariants.add(transArtist)
        if (cleanTransArtist.isNotBlank()) artistVariants.add(cleanTransArtist)
        if (artist.contains('-')) artistVariants.add(artist.replace("-", " "))
        if (transArtist.contains('-')) artistVariants.add(transArtist.replace("-", " "))
        if (isJapaneseText(artist)) {
            val hira = katakanaToHiragana(artist)
            if (hira.isNotBlank() && hira != artist) {
                artistVariants.add(hira)
                val transHira = NaturalTextOrder.transliterateToLatin(hira)
                if (transHira.isNotBlank()) artistVariants.add(transHira)
            }
        }
        for (alias in MetadataSplitter.artistAliases(artist)) {
            artistVariants.add(alias)
            val transAlias = NaturalTextOrder.transliterateToLatin(alias)
            if (transAlias.isNotBlank()) artistVariants.add(transAlias)
        }
        val baseArtists = ArrayList(artistVariants)
        for (a in baseArtists) {
            artistVariants.addAll(phoneticTextVariants(a))
            val folded = foldRomajiVowels(normalize(a))
            if (folded.isNotEmpty()) artistVariants.add(folded)
        }

        val out = LinkedHashSet<String>()

        fun emitRlVariants(
            art: String,
            t: String,
        ) {
            if (t.contains('r', ignoreCase = true) || t.contains('l', ignoreCase = true)) {
                val rToL = t.replace('r', 'l').replace('R', 'L')
                val lToR = t.replace('l', 'r').replace('L', 'R')
                if (rToL != t) {
                    val k = matchKey(art, rToL)
                    if (k.isNotEmpty()) out.add(k)
                }
                if (lToR != t) {
                    val k = matchKey(art, lToR)
                    if (k.isNotEmpty()) out.add(k)
                }
            }
        }

        fun emitTitle(t: String) {
            val trimmed = t.trim()
            if (trimmed.isEmpty()) return
            val trans = NaturalTextOrder.transliterateToLatin(trimmed)
            val titlesToProcess = LinkedHashSet<String>()
            titlesToProcess.add(trimmed)
            if (trans.isNotBlank() && trans != trimmed) {
                titlesToProcess.add(trans)
            }
            if (isJapaneseText(trimmed)) {
                val hira = katakanaToHiragana(trimmed)
                if (hira.isNotBlank() && hira != trimmed) {
                    titlesToProcess.add(hira)
                    val transHira = NaturalTextOrder.transliterateToLatin(hira)
                    if (transHira.isNotBlank()) titlesToProcess.add(transHira)
                }
            }

            for (rawTitle in titlesToProcess) {
                val variants = phoneticTextVariants(rawTitle).toMutableSet()
                val folded = foldRomajiVowels(normalize(rawTitle))
                if (folded.isNotEmpty()) variants.add(folded)
                for (v in variants) {
                    val foldedV = foldRomajiVowels(normalize(v))
                    for (art in artistVariants) {
                        val key = matchKey(art, v)
                        if (key.isNotEmpty()) out.add(key)
                        if (foldedV.isNotEmpty() && foldedV != normalize(v)) {
                            val fKey = matchKey(art, foldedV)
                            if (fKey.isNotEmpty()) out.add(fKey)
                        }
                        emitRlVariants(art, v)
                    }
                }
            }
        }

        // 1. Primary title (canonical, transliterated, phonetic, r/l)
        emitTitle(title)

        // 2. Parenthesized / bilingual portions
        for (match in PARENTHESES_REGEX.findAll(title)) {
            emitTitle(match.groupValues[1])
        }
        val outside = PARENTHESES_REGEX.replace(title, " ").trim()
        if (outside != title) {
            emitTitle(outside)
        }

        // 3. Delimiter-separated titles
        if (title.contains('/')) {
            for (part in title.split('/')) {
                emitTitle(part)
            }
        }

        // 4. Cosmetic noise stripping
        val clean = IdentifyRanking.cleanIdentityTitle(title, artist)
        if (clean != title) {
            emitTitle(clean)
        }

        val result = out.toList()
        synchronized(cacheLock) {
            candidateKeysCache[cacheKey] = result
        }
        return result
    }

    /** Level 2: Candidate match keys directly from [TrackMeta] without unpacking. */
    fun candidateMatchKeys(meta: TrackMeta): List<String> = candidateMatchKeys(meta.artist, meta.title)

    /** Level 2: Candidate match keys set across an iterable of [TrackMeta] without unpacking. */
    fun candidateMatchKeys(tracks: Iterable<TrackMeta>): Set<String> {
        if (tracks is Collection<TrackMeta>) {
            ensureCapacity(tracks.size)
        }
        return tracks.flatMap { candidateMatchKeys(it) }.toHashSet()
    }

    /** L2: stable [ActiveDownload] / queue id from artist+title (empty if either blank). */
    fun downloadIdFor(
        artist: String,
        title: String,
    ): String = matchKey(artist, title)

    /** Level 2: stable download id directly from [TrackMeta] without unpacking. */
    fun downloadIdFor(meta: TrackMeta): String = meta.matchKey()

    /** Batch catalog job id; pairs with [downloadIdFor] for [findByTrack] lookup. */
    fun batchDownloadIdFor(
        artist: String,
        title: String,
    ): String {
        val key = downloadIdFor(artist, title)
        return if (key.isEmpty()) "" else "batch:$key"
    }

    /**
     * Every id a download of this track can carry (plain + `batch:`). They are distinct ids but they
     * resolve to the same destination filename, so any check for "is this track already downloading"
     * has to span the whole set — single source of truth for `findByTrack` and the enqueue gate.
     */
    fun downloadIdVariantsFor(
        artist: String,
        title: String,
    ): List<String> {
        val keys = candidateMatchKeys(artist, title)
        if (keys.isEmpty()) return emptyList()
        val out = ArrayList<String>(keys.size * 2)
        for (key in keys) {
            out.add(key)
            out.add("batch:$key")
        }
        return out
    }

    /** Level 2: Download ID variants directly from [TrackMeta] without unpacking. */
    fun downloadIdVariantsFor(meta: TrackMeta): List<String> = downloadIdVariantsFor(meta.artist, meta.title)

    fun buildLibraryIndex(library: List<Song>): Map<String, Song> {
        ensureCapacity(library.size)
        val map = HashMap<String, Song>(library.size * 2)
        // Pass 1: Local songs canonical keys take absolute top priority
        for (song in library) {
            if (!song.isRemote) {
                val canonical = matchKey(song.artist, song.title)
                if (canonical.isNotEmpty()) {
                    map[canonical] = song
                }
            }
        }
        // Pass 2: Local songs candidate/alias keys
        for (song in library) {
            if (!song.isRemote) {
                for (key in candidateMatchKeys(song)) {
                    map.putIfAbsent(key, song)
                }
            }
        }
        // Pass 3: Remote songs (only fill unoccupied slots)
        for (song in library) {
            if (song.isRemote) {
                for (key in candidateMatchKeys(song)) {
                    map.putIfAbsent(key, song)
                }
            }
        }
        return map
    }

    fun <T> buildIndex(
        items: List<T>,
        artistOf: (T) -> String,
        titleOf: (T) -> String,
    ): Map<String, T> {
        val map = HashMap<String, T>(items.size * 2)
        for (item in items) {
            val key = matchKey(artistOf(item), titleOf(item))
            if (key.isNotEmpty()) {
                map.putIfAbsent(key, item)
            }
        }
        for (item in items) {
            for (key in candidateMatchKeys(artistOf(item), titleOf(item))) {
                map.putIfAbsent(key, item)
            }
        }
        return map
    }

    /** Resolve a library song from a pre-built [buildLibraryIndex] map, prioritizing local tracks. */
    fun lookupLocalSong(
        index: Map<String, Song>,
        meta: TrackMeta,
        allowRemote: Boolean = false,
        songsByArtistKey: Map<String, List<Song>>? = null,
    ): Song? {
        var remoteFallback: Song? = null
        for (candidate in candidateMatchKeys(meta)) {
            val found = index[candidate] ?: continue
            if (!found.isRemote) return found
            if (remoteFallback == null) remoteFallback = found
        }

        // Secondary cross-script / translated title match:
        // When the title is translated into another language (e.g. English vs Japanese/Russian)
        // or transliterated differently, but artist matches and either duration or album+trackNumber matches:
        if (meta.artist.isNotBlank()) {
            val normArtist = normalize(meta.artist)
            val transArtist = normalize(NaturalTextOrder.transliterateToLatin(meta.artist))
            val aliases = MetadataSplitter.artistAliases(meta.artist).map { normalize(it) }

            val candidateSongs: Iterable<Song> =
                if (songsByArtistKey != null) {
                    val bucketKeys = LinkedHashSet<String>()
                    bucketKeys.add(MetadataSplitter.artistIdentityKey(meta.artist))
                    for (alias in MetadataSplitter.artistAliases(meta.artist)) {
                        bucketKeys.add(MetadataSplitter.artistIdentityKey(alias))
                    }
                    bucketKeys.flatMap { key -> songsByArtistKey[key].orEmpty() }
                } else {
                    index.values
                }

            // Short-circuit immediately when an indexed artist has zero matching local songs
            if (songsByArtistKey != null && !candidateSongs.iterator().hasNext()) {
                return remoteFallback
            }

            fun artistMatches(song: Song): Boolean {
                val sNorm = normalize(song.artist)
                if (sNorm == normArtist || (transArtist.isNotEmpty() && sNorm == transArtist)) return true
                val sTrans = normalize(NaturalTextOrder.transliterateToLatin(song.artist))
                if (sTrans.isNotEmpty() && (sTrans == normArtist || sTrans == transArtist)) return true
                if (aliases.any { it == sNorm || it == sTrans }) return true
                return false
            }

            // Loop invariants: computed once for meta before scanning
            val normMetaTitle = normalize(meta.title)
            val transMeta = normalize(NaturalTextOrder.transliterateToLatin(meta.title))
            val foldedMeta = foldRomajiVowels(transMeta).replace(" ", "")

            val seenSongIds = HashSet<Long>(if (songsByArtistKey != null) 16 else index.size)

            for (song in candidateSongs) {
                if ((!allowRemote && song.isRemote) || !seenSongIds.add(song.id)) continue
                if (!artistMatches(song)) continue

                val hasTrackNumbers = meta.trackNumber > 0 && song.trackNumber > 0
                val trackNumbersConflict = hasTrackNumbers && meta.trackNumber != song.trackNumber
                if (trackNumbersConflict) continue

                val hasDuration = meta.durationMs > 0L && song.durationMs > 0L
                val durationDiff = if (hasDuration) abs(meta.durationMs - song.durationMs) else Long.MAX_VALUE

                val albumsMatch =
                    meta.album.isNotBlank() && song.album.isNotBlank() &&
                        albumNamesMatch(meta.album, song.album)

                // Match 1: Same album and same track number (for releases with translated titles like English vs Japanese)
                if (hasTrackNumbers && meta.trackNumber == song.trackNumber && albumsMatch &&
                    (!hasDuration || durationDiff <= 4000L)
                ) {
                    return song
                }

                // Match 2: Transliterated non-Latin title match with compatible duration (±3.5s)
                if (transMeta.isNotEmpty()) {
                    val transSong = normalize(NaturalTextOrder.transliterateToLatin(song.title))
                    val foldedSong = foldRomajiVowels(transSong).replace(" ", "")
                    if (
                        transMeta == transSong || transMeta == normalize(song.title) || transSong == normMetaTitle ||
                        (foldedMeta.isNotEmpty() && foldedMeta == foldedSong)
                    ) {
                        if (!hasDuration || durationDiff <= 3500L) {
                            return song
                        }
                    }
                }

                // Match 3: Cross-script / translated title match where track numbers match and duration is very close (±2.5s)
                if (hasTrackNumbers && meta.trackNumber == song.trackNumber && hasDuration && durationDiff <= 2500L) {
                    return song
                }
            }
        }

        return remoteFallback
    }

    /**
     * L2: build a library index once and map each item (via [metaOf]) to a result.
     * When [skipBlank] is true, rows with blank title or artist are omitted.
     * Level 1 ([buildLibraryIndex], [lookupLocalSong]) stays public for radio/dedupe paths.
     */
    fun <T, R> matchAgainstLibrary(
        items: List<T>,
        library: List<Song>,
        metaOf: (T) -> TrackMeta,
        skipBlank: Boolean = false,
        transform: (T, Song?) -> R?,
    ): List<R> {
        val index = buildLibraryIndex(library)
        val out = ArrayList<R>(items.size)
        for (item in items) {
            val meta = metaOf(item)
            if (skipBlank && (meta.title.isBlank() || meta.artist.isBlank())) continue
            val result = transform(item, lookupLocalSong(index, meta)) ?: continue
            out.add(result)
        }
        return out
    }

    /** L2 convenience when items themselves are [TrackMeta]. */
    fun <T : TrackMeta, R> matchMetasAgainstLibrary(
        items: List<T>,
        library: List<Song>,
        skipBlank: Boolean = false,
        transform: (T, Song?) -> R?,
    ): List<R> =
        matchAgainstLibrary(
            items = items,
            library = library,
            metaOf = { it },
            skipBlank = skipBlank,
            transform = transform,
        )

    /** Level 2: Determines which catalog candidates are truly missing from an album's local songs. */
    fun <T : TrackMeta> filterMissingAlbumCandidates(
        candidates: List<T>,
        localSongs: List<Song>,
    ): List<T> =
        com.bestiapop.android.domain.util
            .filterMissingAlbumCandidates(candidates, localSongs)

    /** Level 2: Deduplicates songs by giving strict priority to local tracks over remote tracks. */
    fun deduplicateLocalOverRemote(songs: List<Song>): List<Song> = songs.deduplicateLocalOverRemote()
}

fun TrackMeta.matchKey(): String = TrackMatchKeys.matchKey(artist, title)

/** Level 1: Deduplicate any collection using an explicit track/album matching key. */
inline fun <T> List<T>.distinctByTrackKey(
    limit: Int = size,
    crossinline keyOf: (T) -> String,
): List<T> = distinctBy { keyOf(it).ifEmpty { it.hashCode().toString() } }.take(limit)

/** Level 2: Deduplicate tracks that implement [TrackMeta] by artist + title match key. */
fun <T : TrackMeta> List<T>.distinctCatalogTracks(limit: Int = size): List<T> = distinctByTrackKey(limit) { it.matchKey() }

/** Level 2: Deduplicate albums by artist + title match key. */
inline fun <T> List<T>.distinctCatalogAlbums(
    limit: Int = size,
    crossinline artistOf: (T) -> String,
    crossinline titleOf: (T) -> String,
): List<T> = distinctByTrackKey(limit) { TrackMatchKeys.matchKey(artistOf(it), titleOf(it)) }

/** Level 2: Match key for [CatalogAlbum] using normalized artist + title. */
fun CatalogAlbum.matchKey(): String = TrackMatchKeys.matchKey(artist, title)

/** Level 2: Deduplicate catalog albums using their artist + title match key. */
@JvmName("distinctCatalogAlbumsModel")
fun List<CatalogAlbum>.distinctCatalogAlbums(limit: Int = size): List<CatalogAlbum> =
    distinctCatalogAlbums(limit, artistOf = { it.artist }, titleOf = { it.title })

/** Level 1: Filter out catalog tracks matching a local membership predicate. */
fun List<OnlineCatalogTrack>.filterNotMatchingSongs(isLocal: (TrackMeta) -> Boolean): List<OnlineCatalogTrack> {
    if (isEmpty()) return this
    return filterNot { isLocal(it) }
}

/** Level 1: Filter out catalog tracks whose exact match exists in a pre-built [localIndex]. */
fun List<OnlineCatalogTrack>.filterNotMatchingSongs(localIndex: Map<String, Song>): List<OnlineCatalogTrack> {
    if (isEmpty() || localIndex.isEmpty()) return this
    return filter { track ->
        TrackMatchKeys.lookupLocalSong(localIndex, track) == null
    }
}

/** Level 2: Filter out catalog tracks whose exact match exists in [localSongs]. */
fun List<OnlineCatalogTrack>.filterNotMatchingSongs(localSongs: Collection<Song>): List<OnlineCatalogTrack> {
    if (isEmpty() || localSongs.isEmpty()) return this
    val localIndex = TrackMatchKeys.buildLibraryIndex(localSongs.toList())
    return filterNotMatchingSongs(localIndex)
}

/** Level 2: Filter out catalog albums whose exact match exists in [localAlbums]. */
fun List<CatalogAlbum>.filterNotMatchingAlbums(localAlbums: Collection<Album>): List<CatalogAlbum> {
    if (isEmpty() || localAlbums.isEmpty()) return this
    val keys = HashSet<String>(localAlbums.size * 4)
    for (alb in localAlbums) {
        keys.addAll(TrackMatchKeys.candidateMatchKeys(alb.artist, alb.name))
        if (alb.displayName.isNotBlank() && alb.displayName != alb.name) {
            keys.addAll(TrackMatchKeys.candidateMatchKeys(alb.artist, alb.displayName))
        }
    }
    return filter { catAlb ->
        val candidates = TrackMatchKeys.candidateMatchKeys(catAlb.artist, catAlb.title)
        candidates.none { it in keys } &&
            localAlbums.none { localAlb ->
                TrackMatchKeys.normalize(localAlb.artist) == TrackMatchKeys.normalize(catAlb.artist) &&
                    (
                        albumNamesMatch(localAlb.name, catAlb.title) ||
                            (localAlb.displayName.isNotBlank() && albumNamesMatch(localAlb.displayName, catAlb.title))
                    )
            }
    }
}

/** Level 2: Determines which catalog candidates are truly missing from an album's local songs. */
fun <T : TrackMeta> filterMissingAlbumCandidates(
    candidates: List<T>,
    localSongs: List<Song>,
): List<T> {
    if (candidates.isEmpty()) return emptyList()
    if (localSongs.isEmpty()) return candidates

    val localKeys = HashSet<String>(localSongs.size * 8)
    val localNormTitles = HashSet<String>(localSongs.size * 2)
    val localCompactTitles = HashSet<String>(localSongs.size * 2)
    val localTransTitles = HashSet<String>(localSongs.size * 2)
    val localByTrackNum = HashMap<Int, MutableList<Song>>()

    for (local in localSongs) {
        val trackNum = albumTrackDisplayNumber(local.trackNumber)
        if (trackNum > 0) {
            localByTrackNum.getOrPut(trackNum) { ArrayList() }.add(local)
        }
        val norm = TrackMatchKeys.normalize(local.title)
        if (norm.isNotEmpty()) {
            localNormTitles.add(norm)
            localCompactTitles.add(norm.replace(" ", "").replace("_", ""))
        }
        val trans = TrackMatchKeys.normalize(NaturalTextOrder.transliterateToLatin(local.title))
        if (trans.isNotEmpty()) {
            localTransTitles.add(trans)
            localCompactTitles.add(trans.replace(" ", "").replace("_", ""))
        }
        localKeys.addAll(TrackMatchKeys.candidateMatchKeys(local))
    }

    return candidates.filter { candidate ->
        val candTrackNum = albumTrackDisplayNumber(candidate.trackNumber)
        // 1. Same track position on the album with compatible duration
        // This is the primary anchor for multilingual releases (e.g. Japanese original
        // titles vs English translated catalog titles on albums like LSC or Jyocho).
        if (candTrackNum > 0) {
            val matchingLocalTracks = localByTrackNum[candTrackNum]
            if (matchingLocalTracks != null &&
                matchingLocalTracks.any {
                    durationCloseForKnownAlbum(it.durationMs, candidate.durationMs)
                }
            ) {
                return@filter false
            }
        }

        // 2. Direct normalized title
        val candNorm = TrackMatchKeys.normalize(candidate.title)
        if (candNorm.isNotEmpty() && candNorm in localNormTitles) {
            return@filter false
        }

        // 3. Compact title (without spaces, underscores, hyphens)
        val candCompact = candNorm.replace(" ", "").replace("_", "")
        if (candCompact.isNotEmpty() && candCompact in localCompactTitles) {
            return@filter false
        }

        // 4. Candidate match keys intersection (phonetics, loanwords -i/-y, bilingual, etc.)
        val cKeys = TrackMatchKeys.candidateMatchKeys(candidate)
        if (cKeys.any { it in localKeys }) {
            return@filter false
        }

        // 5. Transliterated Latin title match
        val candTrans = TrackMatchKeys.normalize(NaturalTextOrder.transliterateToLatin(candidate.title))
        if (candTrans.isNotEmpty()) {
            if (candTrans in localTransTitles) return@filter false
            val candTransCompact = candTrans.replace(" ", "").replace("_", "")
            if (candTransCompact in localCompactTitles) return@filter false
        }

        // 6. High similarity title when duration is compatible
        val matchesFuzzy =
            localSongs.any { local ->
                durationCloseForKnownAlbum(local.durationMs, candidate.durationMs) &&
                    IdentifyRanking.titleFieldSimilarity(candidate.title, local.title) >= 0.70f
            }
        !matchesFuzzy
    }
}

/** Level 2: Candidate match keys set across an iterable of [TrackMeta] without unpacking. */
fun Iterable<TrackMeta>.candidateMatchKeys(): Set<String> = TrackMatchKeys.candidateMatchKeys(this)

/**
 * Level 2: Deduplicates songs by giving strict priority to local downloaded tracks over remote streaming tracks.
 * If a local track matches a remote track (by canonical key, alias, or secondary match), the remote track is omitted.
 * Duplicate remote tracks among themselves are also deduplicated.
 */
fun List<Song>.deduplicateLocalOverRemote(): List<Song> {
    if (isEmpty() || none { it.isRemote }) return this

    val localSongs = filter { !it.isRemote }
    if (localSongs.isEmpty()) {
        val seenKeys = HashSet<String>(size * 2)
        return filter { remote ->
            val key = TrackMatchKeys.matchKey(remote.artist, remote.title)
            key.isEmpty() || seenKeys.add(key)
        }
    }

    val localIndex = TrackMatchKeys.buildLibraryIndex(localSongs)
    val seenRemoteKeys = HashSet<String>(size * 2)
    val result = ArrayList<Song>(size)

    for (song in this) {
        if (!song.isRemote) {
            result.add(song)
        } else {
            if (TrackMatchKeys.lookupLocalSong(localIndex, song) != null) {
                continue
            }
            val key = TrackMatchKeys.matchKey(song.artist, song.title)
            if (key.isNotEmpty() && !seenRemoteKeys.add(key)) {
                continue
            }
            result.add(song)
        }
    }
    return result
}
