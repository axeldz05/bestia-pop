package com.bestiapop.android.domain.util

import kotlin.math.max

/**
 * Phonetic normalizer and fuzzy similarity scorer tailored for Spanish-speaking
 * acoustic approximations of English music artist and song titles
 * (e.g. "gans an rous" -> "Guns N' Roses", "kueen" -> "Queen", "eisi disi" -> "AC/DC").
 */
object PhoneticMatchHelper {
    private val CONNECTOR_REGEX = Regex("""\s+(?:an|and|y|und|\&)\s+""")
    private val SHORT_U_GANS_REGEX = Regex("""\bgans\b""")
    private val SHORT_U_FAN_REGEX = Regex("""\bfan\b""")
    private val SHORT_U_RAN_REGEX = Regex("""\bran\b""")

    private const val MAX_FOLD_CACHE_SIZE = 2048

    private val foldCache: MutableMap<String, String> =
        java.util.Collections.synchronizedMap(
            object : java.util.LinkedHashMap<String, String>(256, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_FOLD_CACHE_SIZE
            },
        )

    /**
     * Clears the internal folded-representation cache.
     */
    fun clearFoldCache() {
        foldCache.clear()
    }

    /**
     * Clears phonetic helper caches.
     */
    fun clearCaches() {
        clearFoldCache()
    }

    /**
     * Folds a text string into a normalized phonetic representation.
     * Merges homophones in Spanish/English listening:
     * - v -> b
     * - z, ce, ci -> s
     * - qu, c, ck -> k
     * - ph -> f
     * - connectors: 'an', 'and', '&', 'y' -> 'n'
     * - common diphthongs: ee/ea -> i, oo/ou -> u, etc.
     */
    fun fold(raw: String): String {
        if (raw.isEmpty()) return ""
        foldCache[raw]?.let { return it }

        val base = TrackMatchKeys.normalize(raw)
        if (base.isEmpty()) {
            foldCache[raw] = ""
            return ""
        }

        var s = " $base "

        // 1. Common English/Spanish connector words
        s = s.replace(CONNECTOR_REGEX, " n ")

        // 1b. Iconic acoustic phonetic names & letter words
        s = s.replace("maicol", "michael")
        s = s.replace("yacson", "jackson")
        s = s.replace("eisi", "ac")
        s = s.replace("disi", "dc")

        // 2. Letter-by-letter phonetic substitutions
        s = s.replace("ph", "f")
        s = s.replace("v", "b")
        s = s.replace("z", "s")
        s = s.replace("ce", "se")
        s = s.replace("ci", "si")
        s = s.replace("ge", "je")
        s = s.replace("gi", "ji")
        s = s.replace("qu", "ku")
        s = s.replace("ck", "k")
        s = s.replace("c", "k")
        s = s.replace("ll", "y")
        s = s.replace("sh", "ch")

        // 3. Vowels and diphthongs
        s = s.replace("ee", "i")
        s = s.replace("ea", "i")
        s = s.replace("oo", "u")
        s = s.replace("ou", "u")
        s = s.replace("ow", "o")
        s = s.replace("ay", "ei")
        s = s.replace("ai", "ei")

        // 4. English short 'u' acoustic transcription to Spanish 'a' (word-bounded to avoid corrupting substrings)
        s = SHORT_U_GANS_REGEX.replace(s, "guns")
        s = SHORT_U_FAN_REGEX.replace(s, "fun")
        s = SHORT_U_RAN_REGEX.replace(s, "run")

        // 5. Deduplicate repeated letters
        val deduplicated = StringBuilder(s.length)
        var prev = ' '
        for (ch in s) {
            if (ch != prev || ch == ' ') {
                deduplicated.append(ch)
                prev = ch
            }
        }

        val result = deduplicated.toString().trim()
        foldCache[raw] = result
        return result
    }

    /**
     * Computes similarity between already-folded representations [fa] and [fb].
     */
    fun similarityFolded(
        fa: String,
        fb: String,
    ): Double {
        if (fa == fb) return 1.0
        if (fa.isEmpty() || fb.isEmpty()) return 0.0

        // Substring match on folded tokens
        if (fb.contains(fa) || fa.contains(fb)) {
            val shorter = minOf(fa.length, fb.length)
            val longer = max(fa.length, fb.length)
            return shorter.toDouble() / longer.toDouble().coerceAtLeast(1.0)
        }

        val gramsA = bitPacked2Grams(fa)
        val gramsB = bitPacked2Grams(fb)
        if (gramsA.isEmpty() || gramsB.isEmpty()) return 0.0

        var intersection = 0
        val matchedB = BooleanArray(gramsB.size)
        for (gram in gramsA) {
            for (j in gramsB.indices) {
                if (!matchedB[j] && gramsB[j] == gram) {
                    matchedB[j] = true
                    intersection++
                    break
                }
            }
        }

        return (2.0 * intersection) / (gramsA.size + gramsB.size)
    }

    /**
     * Computes the Sørensen–Dice coefficient of character bigrams/trigrams between [a] and [b].
     * Returns a score in the range [0.0, 1.0].
     */
    fun similarity(
        a: String,
        b: String,
    ): Double = similarityFolded(fold(a), fold(b))

    /**
     * Determines whether [queryFolded] phonetically matches [targetText] above [threshold].
     * Passing a pre-folded query avoids recomputing [fold] inside loops.
     */
    fun matchesPhoneticallyFolded(
        queryFolded: String,
        targetText: String,
        threshold: Double = 0.65,
        queryTokens: List<String> = queryFolded.split(' ').filter { it.length >= 2 },
    ): Boolean {
        if (queryFolded.isBlank() || targetText.isBlank()) return false
        val targetFolded = fold(targetText)
        val score = similarityFolded(queryFolded, targetFolded)
        if (score >= threshold) return true

        // Also test token-by-token for multi-word queries (e.g. "gans" in "guns n roses")
        if (queryTokens.isNotEmpty()) {
            val targetTokens = targetFolded.split(' ')
            val allTokensMatch =
                queryTokens.all { qToken ->
                    targetFolded.contains(qToken) ||
                        targetTokens.any { tToken -> similarityFolded(qToken, tToken) >= 0.75 }
                }
            if (allTokensMatch) return true
        }

        return false
    }

    /**
     * Determines whether [query] phonetically matches [targetText] above [threshold].
     */
    fun matchesPhonetically(
        query: String,
        targetText: String,
        threshold: Double = 0.65,
    ): Boolean {
        if (query.isBlank() || targetText.isBlank()) return false
        return matchesPhoneticallyFolded(fold(query), targetText, threshold)
    }

    private fun bitPacked2Grams(s: String): IntArray {
        val len = s.length
        if (len < 2) {
            return if (len == 0) IntArray(0) else intArrayOf(s[0].code)
        }
        val list = IntArray(len - 1)
        for (i in 0 until len - 1) {
            list[i] = (s[i].code shl 16) or s[i + 1].code
        }
        return list
    }

    fun levenshtein(
        a: String,
        b: String,
    ): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val s1 = if (a.length < b.length) b else a
        val s2 = if (a.length < b.length) a else b
        val prev = IntArray(s2.length + 1) { it }
        val cur = IntArray(s2.length + 1)
        for (i in 1..s1.length) {
            cur[0] = i
            val ca = s1[i - 1]
            for (j in 1..s2.length) {
                val cost = if (ca == s2[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            for (j in prev.indices) prev[j] = cur[j]
        }
        return prev[s2.length]
    }

    /**
     * Checks if a single query token fuzzily matches a target token allowing
     * an edit distance proportional to word length:
     * - length 1..2: exact match only
     * - length >= 3: prefix match (target token starts with query token)
     * - length 4..5: max edit distance 1 (e.g. "piggy" <-> "peggy", "dane" <-> "dance")
     * - length >= 6: max edit distance 2 (e.g. "kinikotekoku" <-> "kinokoteikoku", "nirvaa" <-> "nirvana")
     */
    fun matchesFuzzyToken(
        queryToken: String,
        targetToken: String,
    ): Boolean {
        if (queryToken == targetToken) return true
        if (queryToken.isEmpty() || targetToken.isEmpty()) return false
        val q = queryToken.replace('3', 'e').replace('0', 'o').replace('1', 'i')
        val t = targetToken.replace('3', 'e').replace('0', 'o').replace('1', 'i')
        if (q == t) return true
        if (q.length >= 3 && t.length >= 3 && t.startsWith(q)) return true
        val maxDist =
            when {
                q.length <= 3 -> 0
                q.length <= 5 -> 1
                else -> 2
            }
        if (maxDist == 0) return false
        if (kotlin.math.abs(q.length - t.length) > maxDist) return false
        return levenshtein(q, t) <= maxDist
    }
}
