package com.bestiapop.android.domain.util

import com.bestiapop.android.data.model.Artist
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Splits composite artist and genre strings into distinct individual entities
 * using dynamic detection against known library artists and explicit collaboration syntax,
 * without hardcoded artist lists.
 *
 * Also provides **identity key** and **display-name selector** functions that unify
 * variants differing only in diacritics, capitalization, connectors (`&`/`and`/`y`),
 * word order (genres), or script (CJK ↔ Latin romanizations).
 */
object MetadataSplitter {
    private val COLLAB_REGEX =
        Regex(
            """(?i)\s+(?:feat\.?|ft\.?|featuring|with|con|pres\.?|presents|vs\.?)\s+|(?<=\S)\s+x\s+(?=\S)""",
        )
    private val TAG_DELIM_REGEX = Regex("""\s*;\s*|\s*\\\\\s*|\u0000+""")
    private val SPACED_SLASH_REGEX = Regex("""\s+/\s+""")
    private val GUEST_DELIM_REGEX = Regex("""\s*,\s*|\s+&\s+""")
    private val COMPOSITE_ARTIST_SPLIT_REGEX =
        Regex(
            """(?i)\s+(?:feat\.?|ft\.?|featuring|with|con|pres\.?|presents|vs\.?)\s+|(?<=\S)\s+x\s+(?=\S)|\s*,\s*|\s+&\s+|\s*\+\s*|\s+/\s+""",
        )
    private val GENRE_DELIM_REGEX = Regex("""\s*[,;/|]\s*|\s*\\\\\s*|\u0000+""")

    // --- Identity-key internals -----------------------------------------------

    private val COMBINING_MARKS = Regex("\\p{Mn}+")
    private val CONNECTORS = Regex("""(?i)\s+(?:and|y)\s+|\s*&\s*|\s*\+\s*""")
    private val WHITESPACE = Regex("\\s+")
    private val HYPHENS_DASHES = Regex("[\\-–—]")

    private fun foldDiacritics(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD).replace(COMBINING_MARKS, "")

    /**
     * Algorithmic genre-token stemmer: strips common English/Spanish inflectional
     * suffixes so variant forms collapse to the same key without a lookup table.
     *
     * `-ks`/`-ts`/`-ns`/`-ps`/`-ds` (regular consonant-cluster plural):
     *   `soundtracks` → `soundtrack`, `elements` → `element`
     * `-ica` → `-ic` (Spanish/Latin feminine): `electronica` → `electronic`
     * `-iva` → `-ive` (Spanish/Latin feminine): `alternativa` → `alternative`
     *
     * Does **not** strip `-es` after vowels or sibilants (`blues`, `oldies`,
     * `bass`, `house`, `grunge`) to avoid false collapses.
     */
    private fun stemGenreToken(token: String): String =
        when {
            token.length > 4 && token.endsWith("ica") -> token.dropLast(1)

            token.length > 4 && token.endsWith("iva") -> token.dropLast(1) + "e"

            // Only strip trailing 's' after consonants that typically form regular plurals
            token.length > 3 && token.endsWith("s") && !token.endsWith("ss") &&
                token[token.length - 2].let { it in "ktnpd" } -> token.dropLast(1)

            else -> token
        }

    /**
     * Extracts the Latin-script content from a mixed-script string,
     * delegating to [IdentifyQueryVariants.latinLetters].
     *
     * Returns the original text if it's already purely Latin.
     * Used by [artistIdentityKey] to unify mixed-script names with their
     * Latin-only counterparts without hardcoded alias tables:
     * `"elephant gym 大象體操"` → `"elephant gym"`.
     */
    private fun extractLatinContent(text: String): String {
        if (!IdentifyQueryVariants.hasOtherLetterScript(text)) return text
        return IdentifyQueryVariants.latinLetters(text)
    }

    private val dynamicCanonicalKeys = ConcurrentHashMap<String, String>()
    private val dynamicArtistAliases = ConcurrentHashMap<String, CopyOnWriteArraySet<String>>()

    private const val MAX_ARTIST_KEY_CACHE_SIZE = 2048
    private const val MAX_GENRE_KEY_CACHE_SIZE = 1024

    private val artistKeyCache: MutableMap<String, String> =
        java.util.Collections.synchronizedMap(
            object : java.util.LinkedHashMap<String, String>(256, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_ARTIST_KEY_CACHE_SIZE
            },
        )

    private val genreKeyCache: MutableMap<String, String> =
        java.util.Collections.synchronizedMap(
            object : java.util.LinkedHashMap<String, String>(128, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_GENRE_KEY_CACHE_SIZE
            },
        )

    private val PARENTHESIS_ALIAS_REGEX =
        Regex("""^([^\(\[\{]+?)\s*[\(\[\{]([^\)\]\}]+)[\)\]\}]$""")

    private val NON_ALIAS_KEYWORDS =
        setOf(
            "live",
            "remix",
            "deluxe",
            "remaster",
            "remastered",
            "acoustic",
            "official",
            "prod",
            "version",
            "instrumental",
            "edit",
        )

    private const val MAX_DYNAMIC_ARTIST_ALIASES = 1000

    /**
     * Registers an alias association between [canonical] and [alias] dynamically at runtime.
     * Both names will share the same [artistIdentityKey] and be returned in [artistAliases].
     */
    fun registerArtistAlias(
        canonical: String,
        alias: String,
    ) {
        val cleanCanonical = canonical.trim()
        val cleanAlias = alias.trim()
        if (cleanCanonical.isBlank() || cleanAlias.isBlank() ||
            cleanCanonical.equals(cleanAlias, ignoreCase = true)
        ) {
            return
        }

        val cNorm = cleanCanonical.lowercase()
        val cCompact = cNorm.replace(" ", "")
        val aNorm = cleanAlias.lowercase()
        val aCompact = aNorm.replace(" ", "")

        // Avoid clearing the cache and repeating registration if alias is already registered
        if (dynamicCanonicalKeys[aNorm] != null &&
            dynamicArtistAliases[cNorm]?.contains(cleanAlias) == true
        ) {
            return
        }

        if (dynamicArtistAliases.size >= MAX_DYNAMIC_ARTIST_ALIASES ||
            dynamicCanonicalKeys.size >= MAX_DYNAMIC_ARTIST_ALIASES
        ) {
            clearDynamicArtistAliases()
        }

        artistKeyCache.clear()

        val key = artistIdentityKey(cleanCanonical)

        dynamicCanonicalKeys[cNorm] = key
        dynamicCanonicalKeys[cCompact] = key
        dynamicCanonicalKeys[aNorm] = key
        dynamicCanonicalKeys[aCompact] = key

        dynamicArtistAliases.computeIfAbsent(cNorm) { CopyOnWriteArraySet() }.add(cleanAlias)
        dynamicArtistAliases.computeIfAbsent(cCompact) { CopyOnWriteArraySet() }.add(cleanAlias)
        dynamicArtistAliases.computeIfAbsent(aNorm) { CopyOnWriteArraySet() }.add(cleanCanonical)
        dynamicArtistAliases.computeIfAbsent(aCompact) { CopyOnWriteArraySet() }.add(cleanCanonical)
    }

    /**
     * Registers a batch of aliases associated with a canonical artist name.
     */
    fun registerArtistAliases(
        canonical: String,
        aliases: Collection<String>,
    ) {
        for (alias in aliases) {
            registerArtistAlias(canonical, alias)
        }
    }

    /**
     * Clears all dynamically registered artist aliases and artist key cache.
     */
    fun clearDynamicArtistAliases() {
        dynamicCanonicalKeys.clear()
        dynamicArtistAliases.clear()
        artistKeyCache.clear()
    }

    /**
     * Clears bounded identity-key caches for artists and genres.
     */
    fun clearCaches() {
        artistKeyCache.clear()
        genreKeyCache.clear()
    }

    /**
     * Automatically extracts parenthesized or bracketed alias pairs from an artist name
     * (e.g. `"RADWIMPS (ラッドウィンプス)"` or `"宇多田ヒカル (Hikaru Utada)"`) and registers them dynamically.
     * Returns the `(primary, alias)` pair if detected, or `null`.
     */
    fun extractAndRegisterAliases(raw: String): Pair<String, String>? {
        if (COLLAB_REGEX.containsMatchIn(raw)) return null
        val match = PARENTHESIS_ALIAS_REGEX.find(raw.trim()) ?: return null
        val primary = match.groupValues[1].trim()
        val secondary = match.groupValues[2].trim()
        if (primary.isEmpty() || secondary.isEmpty()) return null
        if (secondary.lowercase() in NON_ALIAS_KEYWORDS) return null
        registerArtistAlias(primary, secondary)
        return primary to secondary
    }

    /**
     * Returns dynamically discovered alias representations for an artist, or an empty set if unaliased.
     */
    fun artistAliases(name: String): Set<String> {
        val trimmed = name.trim()
        val compact = trimmed.lowercase().replace(" ", "")
        return dynamicArtistAliases[compact]
            ?: dynamicArtistAliases[trimmed.lowercase()]
            ?: dynamicArtistAliases[trimmed]
            ?: emptySet()
    }

    /**
     * All dynamically known alias entries for search haystack expansion.
     */
    fun allKnownArtistAliases(): List<Pair<String, Set<String>>> {
        val visited = HashSet<String>()
        val result = mutableListOf<Pair<String, Set<String>>>()
        for ((key, aliases) in dynamicArtistAliases) {
            if (visited.add(key)) {
                val allGroup = aliases + key
                visited.addAll(allGroup.map { it.lowercase() })
                result.add(key to allGroup)
            }
        }
        return result
    }

    private val CYRILLIC_PHONETIC_PAIRS =
        listOf(
            "щ" to "shch",
            "Щ" to "Shch",
            "ч" to "ch",
            "Ч" to "Ch",
            "ш" to "sh",
            "Ш" to "Sh",
            "ж" to "zh",
            "Ж" to "Zh",
            "х" to "kh",
            "Х" to "Kh",
            "ц" to "ts",
            "Ц" to "Ts",
            "ю" to "yu",
            "Ю" to "Yu",
            "я" to "ya",
            "Я" to "Ya",
        )

    private fun transliterateCyrillicPhonetic(text: String): String {
        var result = text
        for ((cyr, lat) in CYRILLIC_PHONETIC_PAIRS) {
            result = result.replace(cyr, lat)
        }
        return result
    }

    private fun isTransliteratableScript(text: String): Boolean =
        text.any { ch ->
            if (!ch.isLetter()) return@any false
            when (Character.UnicodeScript.of(ch.code)) {
                Character.UnicodeScript.CYRILLIC,
                Character.UnicodeScript.GREEK,
                Character.UnicodeScript.ARMENIAN,
                Character.UnicodeScript.GEORGIAN,
                -> true

                else -> false
            }
        }

    // --- Public identity-key API ----------------------------------------------

    /**
     * Canonical identity key for an **artist** name.
     *
     * Folds diacritics, lowercases, normalizes connectors (`&`/`and`/`y` → space),
     * collapses whitespace.
     *
     * For **mixed-script** names (Latin + CJK/Cyrillic/etc.), the Latin portion
     * becomes the canonical key so that `"Elephant Gym 大象體操"` and
     * `"Elephant Gym"` share the same key — without hardcoded alias tables.
     *
     * Dynamically registered cross-script aliases map to a shared canonical key.
     * Pure alphabetic non-Latin scripts (Cyrillic, Greek) are transliterated algorithmically to Latin.
     * Arbitrary unaliased pure ideographic names (CJK) keep their original-script key.
     */
    fun artistIdentityKey(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return ""
        artistKeyCache[trimmed]?.let { return it }

        val compactKey = trimmed.lowercase().replace(" ", "")
        dynamicCanonicalKeys[compactKey]?.let {
            artistKeyCache[trimmed] = it
            return it
        }
        dynamicCanonicalKeys[trimmed.lowercase()]?.let {
            artistKeyCache[trimmed] = it
            return it
        }
        dynamicCanonicalKeys[trimmed]?.let {
            artistKeyCache[trimmed] = it
            return it
        }

        val folded =
            foldDiacritics(trimmed)
                .lowercase()
                .replace(CONNECTORS, " ")
                .replace(HYPHENS_DASHES, " ")
                .replace(WHITESPACE, " ")
                .trim()
        // For mixed-script names, use the Latin portion as canonical key
        val latinContent = extractLatinContent(folded)
        val result =
            if (latinContent.length >= 3 && latinContent != folded) {
                latinContent
            } else if (isTransliteratableScript(folded)) {
                // For phonetic alphabetic scripts (Cyrillic, Greek), transliterate to Latin
                val phonetic = transliterateCyrillicPhonetic(folded)
                val transliterated =
                    foldDiacritics(NaturalTextOrder.transliterateToLatin(phonetic))
                        .lowercase()
                        .replace(CONNECTORS, " ")
                        .replace(HYPHENS_DASHES, " ")
                        .replace(WHITESPACE, " ")
                        .trim()
                if (transliterated.isNotBlank() && transliterated != folded) {
                    transliterated
                } else {
                    folded
                }
            } else {
                folded
            }

        artistKeyCache[trimmed] = result
        return result
    }

    /**
     * Canonical identity key for a **genre** label.
     *
     * Folds diacritics, lowercases, normalizes connectors (`&`/`and`/`y`/`+`/`-`/`/` → space),
     * applies algorithmic suffix stemming (`soundtracks` → `soundtrack`,
     * `electronica` → `electronic`), and **sorts tokens alphabetically** so
     * `Pop Rock`, `Rock & Pop`, `rock pop`, and `pop-rock` all collapse to the same key.
     */
    fun genreIdentityKey(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return ""
        genreKeyCache[trimmed]?.let { return it }

        val folded =
            foldDiacritics(trimmed)
                .lowercase()
                .replace(CONNECTORS, " ")
                .replace(HYPHENS_DASHES, " ")
                .replace('/', ' ')
                .replace('\\', ' ')
                .replace(WHITESPACE, " ")
                .trim()
        val tokens = folded.split(' ').filter { it.isNotEmpty() }
        val stemmed = tokens.map { stemGenreToken(it) }
        val result = stemmed.sorted().joinToString(" ")
        genreKeyCache[trimmed] = result
        return result
    }

    // --- Display-name selectors -----------------------------------------------

    /**
     * Among a collection of variant surface forms for the **same artist** (they share
     * [artistIdentityKey]), picks the best display name applying these priorities:
     *
     * 1. **Original-script priority**: names containing non-Latin characters (CJK, Cyrillic,
     *    Icelandic diacritics not stripped by NFD, etc.) win over pure-ASCII romanizations.
     * 2. **Diacritics bonus**: `Diego Sáenz` beats `Diego Saenz`.
     * 3. **Mixed/Title Case preference**: `Asian Kung-Fu Generation` beats `ASIAN KUNG-FU GENERATION`
     *    and beats all-lowercase `asian kung-fu generation`.
     * 4. **Tie-break**: longer name (more detail), then lexicographic.
     */
    fun preferredArtistDisplayName(variants: Collection<String>): String {
        if (variants.size <= 1) return variants.firstOrNull().orEmpty()
        return variants.maxWithOrNull(Comparator { a, b -> compareArtistVariants(a, b) }).orEmpty()
    }

    private fun hasNonLatinScript(text: String): Boolean =
        text.any { ch ->
            ch.isLetter() &&
                Character.UnicodeScript.of(ch.code).let { script ->
                    script != Character.UnicodeScript.LATIN &&
                        script != Character.UnicodeScript.COMMON &&
                        script != Character.UnicodeScript.INHERITED
                }
        }

    private fun hasExtraDiacritics(text: String): Boolean {
        val nfd = Normalizer.normalize(text, Normalizer.Form.NFD)
        return nfd.any { ch ->
            Character.getType(ch) == Character.NON_SPACING_MARK.toInt()
        }
    }

    private fun isAllCaps(text: String): Boolean {
        val letters = text.filter { it.isLetter() }
        return letters.length > 4 && letters.all { it.isUpperCase() }
    }

    private fun hasMixedCase(text: String): Boolean {
        val letters = text.filter { it.isLetter() }
        return letters.any { it.isUpperCase() } && letters.any { it.isLowerCase() }
    }

    private fun compareArtistVariants(
        a: String,
        b: String,
    ): Int {
        // 1. Non-Latin beats Latin-only
        val aNonLatin = hasNonLatinScript(a)
        val bNonLatin = hasNonLatinScript(b)
        if (aNonLatin != bNonLatin) return if (aNonLatin) 1 else -1

        // 2. Diacritics (accented > non-accented)
        val aDiacritics = hasExtraDiacritics(a)
        val bDiacritics = hasExtraDiacritics(b)
        if (aDiacritics != bDiacritics) return if (aDiacritics) 1 else -1

        // 3. Mixed case (Title Case) beats ALL-CAPS and all-lowercase
        val aMixed = hasMixedCase(a)
        val bMixed = hasMixedCase(b)
        if (aMixed != bMixed) return if (aMixed) 1 else -1

        // 4. Penalize ALL-CAPS when neither is mixed
        val aAllCaps = isAllCaps(a)
        val bAllCaps = isAllCaps(b)
        if (aAllCaps != bAllCaps) return if (aAllCaps) -1 else 1

        // 5. Longer name (more detail)
        val lenDiff = a.length.compareTo(b.length)
        if (lenDiff != 0) return lenDiff

        // 6. Lexicographic (case-insensitive first, then prefer uppercase over lowercase)
        val caseInsensitive = a.compareTo(b, ignoreCase = true)
        if (caseInsensitive != 0) return caseInsensitive
        return b.compareTo(a)
    }

    /**
     * Deduplicates a collection of [Artist] instances:
     * 1. Groups variants sharing the same [artistIdentityKey], selecting the preferred display name
     *    via [preferredArtistDisplayName], keeping the highest album/song counts and non-empty photo.
     * 2. Removes redundant composite/collaboration artist entries when one or more of their
     *    constituent artists already exist independently in the collection.
     */
    fun deduplicateArtists(artists: Iterable<Artist>): List<Artist> {
        val candidates = mutableListOf<Artist>()
        val seenKeys = mutableMapOf<String, Int>()
        val variantsMap = mutableMapOf<String, MutableList<String>>()

        for (artist in artists) {
            val key = artistIdentityKey(artist.name)
            if (key.isBlank()) continue
            val existingIdx = seenKeys[key]
            if (existingIdx != null) {
                val existing = candidates[existingIdx]
                val variants = variantsMap.getOrPut(key) { mutableListOf(existing.name) }
                variants.add(artist.name)
                val bestName = preferredArtistDisplayName(variants)
                val bestPhoto = existing.photoUri?.takeIf { it.isNotBlank() } ?: artist.photoUri
                val bestAlbumCount = maxOf(existing.albumCount, artist.albumCount)
                val bestSongCount = maxOf(existing.songCount, artist.songCount)
                candidates[existingIdx] =
                    existing.copy(
                        name = bestName,
                        photoUri = bestPhoto,
                        albumCount = bestAlbumCount,
                        songCount = bestSongCount,
                    )
            } else {
                seenKeys[key] = candidates.size
                candidates.add(artist)
                variantsMap[key] = mutableListOf(artist.name)
            }
        }

        val identityMap = candidates.associateBy { artistIdentityKey(it.name) }
        val filtered = mutableListOf<Artist>()
        for (artist in candidates) {
            val rawName = artist.name
            val rawKey = artistIdentityKey(rawName)
            val hasCollabKeyword = COLLAB_REGEX.containsMatchIn(rawName)
            val hasDelim =
                hasCollabKeyword ||
                    rawName.contains(',') ||
                    rawName.contains('&') ||
                    rawName.contains('+') ||
                    rawName.contains('/')
            if (hasDelim) {
                val subParts =
                    rawName
                        .split(COMPOSITE_ARTIST_SPLIT_REGEX)
                        .map { it.trim().trim('(', ')', '[', ']', '"', '\'') }
                        .filter { it.isNotEmpty() }
                if (subParts.size > 1) {
                    val subPartKeys = subParts.map { artistIdentityKey(it) }
                    val allPartsKnown = subPartKeys.all { it != rawKey && identityMap.containsKey(it) }
                    if (allPartsKnown) {
                        continue
                    }
                    if (hasCollabKeyword && subPartKeys.any { it != rawKey && identityMap.containsKey(it) }) {
                        continue
                    }
                    val firstKey = subPartKeys.first()
                    val primaryArtist = if (firstKey != rawKey) identityMap[firstKey] else null
                    if (primaryArtist != null) {
                        val isMinorRelease = artist.albumCount <= 2 || artist.albumCount < primaryArtist.albumCount
                        if (isMinorRelease) {
                            continue
                        }
                    }
                }
            }
            filtered.add(artist)
        }
        return filtered
    }

    /**
     * Among a collection of variant surface forms for the **same genre** (they share
     * [genreIdentityKey]), picks the best display name:
     *
     * 1. Space-separated beats hyphenated or connector forms (`Pop Rock` > `Rock & Pop`).
     * 2. Singular over plural (`Soundtrack` > `Soundtracks`).
     * 3. Title Case preferred over lowercase or ALL-CAPS.
     * 4. Tie-break: shorter, then lexicographic.
     */
    fun preferredGenreDisplayName(variants: Collection<String>): String {
        if (variants.size <= 1) return toTitleCase(variants.firstOrNull().orEmpty())
        return variants
            .maxWithOrNull(Comparator { a, b -> compareGenreVariants(a, b) })
            ?.let { toTitleCase(it) }
            .orEmpty()
    }

    private fun isTitleCase(text: String): Boolean {
        val words = text.split(' ').filter { it.isNotEmpty() }
        return words.isNotEmpty() &&
            words.all { word ->
                word[0].isUpperCase() && (word.length == 1 || word.drop(1).any { it.isLowerCase() })
            }
    }

    private fun toTitleCase(text: String): String {
        if (text.isEmpty()) return text
        val cleaned =
            text
                .replace(HYPHENS_DASHES, " ")
                .replace(CONNECTORS, " ")
                .replace('/', ' ')
                .replace('\\', ' ')
                .replace(WHITESPACE, " ")
                .trim()
        return cleaned.split(' ').joinToString(" ") { word ->
            if (word.isEmpty()) {
                word
            } else {
                word[0].uppercaseChar() + word.substring(1).lowercase()
            }
        }
    }

    private fun compareGenreVariants(
        a: String,
        b: String,
    ): Int {
        // 1. Space-separated beats hyphenated / connector
        val aHasConnector = a.contains('&') || a.contains('-') || a.contains('–') || a.contains('/')
        val bHasConnector = b.contains('&') || b.contains('-') || b.contains('–') || b.contains('/')
        if (aHasConnector != bHasConnector) return if (aHasConnector) -1 else 1

        // 2. Singular beats plural
        val aPlural = a.endsWith("s", ignoreCase = true) && !a.endsWith("ss", ignoreCase = true)
        val bPlural = b.endsWith("s", ignoreCase = true) && !b.endsWith("ss", ignoreCase = true)
        if (aPlural != bPlural) return if (aPlural) -1 else 1

        // 3. Title Case beats non-Title Case
        val aTitle = isTitleCase(a)
        val bTitle = isTitleCase(b)
        if (aTitle != bTitle) return if (aTitle) 1 else -1

        // 4. Shorter (cleaner)
        val lenDiff = b.length.compareTo(a.length) // shorter preferred
        if (lenDiff != 0) return lenDiff

        // 5. Lexicographic
        return a.compareTo(b)
    }

    // --- Artist/genre splitting -----------------------------------------------

    /**
     * Splits artist strings into individual artists.
     *
     * 1. Universal tag multi-value delimiters (`;`, `\\`) and explicit collaboration markers
     *    (`feat.`, `ft.`, `with`, `vs.`) are always recognized.
     * 2. Delimiters like `&` or `,` are only split dynamically when all resulting parts match
     *    known artists in [knownArtists] (e.g. "Queen & David Bowie" when both exist in the library),
     *    preserving bands like "Simon & Garfunkel", "Earth, Wind & Fire", "Tyler, The Creator", or
     *    "MASS OF THE FERMENTING DREGS" without hardcoded whitelists.
     */
    fun splitArtists(
        rawArtist: String?,
        knownArtists: Collection<String> = emptySet(),
    ): List<String> {
        val raw = rawArtist?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("Unknown Artist", ignoreCase = true)) {
            return emptyList()
        }

        // 1. Tag multi-value delimiters (e.g. "Coldplay; BTS")
        if (raw.contains(';') || raw.contains("\\\\") || raw.contains('\u0000')) {
            val parts = raw.split(TAG_DELIM_REGEX)
            val result = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (part in parts) {
                for (artist in splitArtists(part, knownArtists)) {
                    val norm = normalizeKey(artist)
                    if (norm.isNotEmpty() && seen.add(norm)) {
                        result.add(artist)
                    }
                }
            }
            // Discard redundant composite headers: if a `;`-delimited field contains a
            // composite header (e.g. "A, B & C") followed by individual artists ("A","B","C"),
            // the individual tokens already cover all artists. Remove any token whose
            // sub-artists are all already present in the result set.
            if (result.size > 1) {
                discardRedundantComposites(result, knownArtists)
            }
            return if (result.isEmpty()) listOf(raw) else result
        }

        // 2. Explicit collaboration keywords (e.g. "Main feat. Guest")
        if (COLLAB_REGEX.containsMatchIn(raw)) {
            val collabParts = raw.split(COLLAB_REGEX)
            if (collabParts.size >= 2) {
                val mainPart = collabParts[0].trim()
                val result = mutableListOf<String>()
                val seen = mutableSetOf<String>()

                if (mainPart.isNotEmpty()) {
                    val mainArtists = splitArtists(mainPart, knownArtists)
                    for (a in mainArtists) {
                        val norm = normalizeKey(a)
                        if (norm.isNotEmpty() && seen.add(norm)) {
                            result.add(a)
                        }
                    }
                }

                for (i in 1 until collabParts.size) {
                    val guestBlock = collabParts[i].trim()
                    val guestNames = guestBlock.split(GUEST_DELIM_REGEX)
                    for (g in guestNames) {
                        val cleaned = g.trim().trim('(', ')', '[', ']', '"', '\'')
                        if (cleaned.isNotEmpty()) {
                            val norm = normalizeKey(cleaned)
                            if (norm.isNotEmpty() && seen.add(norm)) {
                                result.add(cleaned)
                            }
                        }
                    }
                }

                return if (result.isEmpty()) listOf(raw) else result
            }
        }

        // 3. Spaced slash " / " as tag separator (distinct from "AC/DC" which has no spaces)
        if (SPACED_SLASH_REGEX.containsMatchIn(raw)) {
            val parts = raw.split(SPACED_SLASH_REGEX)
            val result = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (part in parts) {
                val cleaned = part.trim()
                if (cleaned.isNotEmpty()) {
                    val norm = normalizeKey(cleaned)
                    if (norm.isNotEmpty() && seen.add(norm)) {
                        result.add(cleaned)
                    }
                }
            }
            if (result.size > 1) {
                return result
            }
        }

        // 4. Auto-discover parenthesized or bracketed aliases (e.g. "RADWIMPS (ラッドウィンプス)")
        val aliasPair = extractAndRegisterAliases(raw)
        if (aliasPair != null) {
            val preferred = preferredArtistDisplayName(listOf(aliasPair.first, aliasPair.second))
            return listOf(preferred)
        }

        // 5. Dynamic detection against known library artists for "&" or ","
        if (knownArtists.isNotEmpty()) {
            val dynamicSplit = trySplitUsingKnownArtists(raw, knownArtists)
            if (dynamicSplit != null && dynamicSplit.size > 1) {
                return dynamicSplit
            }
        }

        return listOf(raw)
    }

    /**
     * Removes composite header tokens from [result] when all their sub-artists already
     * appear individually. E.g. "Walter Ríos, Ulises Butrón & Popi Spatocco" is removed
     * if "Walter Ríos", "Ulises Butrón", "Popi Spatocco" are already present.
     */
    private fun discardRedundantComposites(
        result: MutableList<String>,
        knownArtists: Collection<String>,
    ) {
        val identityKeys = result.map { artistIdentityKey(it) }.toSet()
        val toRemove = mutableListOf<Int>()
        for (i in result.indices) {
            val token = result[i]
            // Only check tokens that look like composites (contain , or &)
            if (!token.contains(',') && !token.contains('&')) continue
            val subParts = token.split(GUEST_DELIM_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
            if (subParts.size < 2) continue
            // If all sub-parts have their identity key already in the result, this composite is redundant
            if (subParts.all { sub -> identityKeys.contains(artistIdentityKey(sub)) }) {
                toRemove.add(i)
            }
        }
        // Remove in reverse to preserve indices
        for (idx in toRemove.asReversed()) {
            result.removeAt(idx)
        }
    }

    private fun trySplitUsingKnownArtists(
        raw: String,
        knownArtists: Collection<String>,
    ): List<String>? {
        val normKnown =
            knownArtists
                .asSequence()
                .map { normalizeKey(it) }
                .filter { it.length >= 2 }
                .toSet()
        if (normKnown.isEmpty()) return null

        val parts =
            raw
                .split(GUEST_DELIM_REGEX)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        if (parts.size < 2) return null

        // Split only if all sub-parts are known artists in the library
        if (parts.all { normKnown.contains(normalizeKey(it)) }) {
            return parts
        }

        return null
    }

    fun splitGenres(rawGenre: String?): List<String> {
        val raw = rawGenre?.trim().orEmpty()
        if (raw.isEmpty() ||
            raw.equals("Unknown Genre", ignoreCase = true) ||
            raw.equals("Music", ignoreCase = true)
        ) {
            return emptyList()
        }

        val parts = raw.split(GENRE_DELIM_REGEX)
        val result = mutableListOf<String>()
        val seenNormalized = mutableSetOf<String>()

        for (part in parts) {
            val cleaned = part.trim()
            if (cleaned.isNotEmpty() &&
                !cleaned.equals("Music", ignoreCase = true) &&
                !cleaned.equals("Unknown Genre", ignoreCase = true)
            ) {
                val norm = normalizeKey(cleaned)
                if (norm.isNotEmpty() && seenNormalized.add(norm)) {
                    result.add(cleaned)
                }
            }
        }

        return if (result.isEmpty()) listOf(raw) else result
    }

    fun normalizeKey(name: String): String = TrackMatchKeys.normalize(name)

    /**
     * Builds the set of candidate artist names from a collection of items,
     * used by [splitArtists] for dynamic `,`/`&` splitting against known artists.
     *
     * Extracts raw artist strings and their feat-head prefixes, filtering out
     * placeholder values. This centralizes the logic repeated across
     * [GetLibrarySongsUseCase] and [MusicRepository].
     */
    fun <T> buildCandidateArtists(
        items: Collection<T>,
        artistOf: (T) -> String,
        isPlaceholder: (String) -> Boolean = { false },
    ): Set<String> {
        val candidates = HashSet<String>(items.size)
        for (item in items) {
            val a = artistOf(item).trim()
            if (a.isNotEmpty() && !isPlaceholder(a)) {
                val featHead =
                    a
                        .substringBefore(" feat.")
                        .substringBefore(" ft.")
                        .substringBefore(";")
                        .trim()
                if (featHead.isNotEmpty()) candidates.add(featHead)
                candidates.add(a)
            }
        }
        return candidates
    }
}
