package com.bestiapop.android.domain.util

/**
 * Generalist ranker and matcher for lyric search candidates.
 *
 * Evaluates candidate quality across:
 * 1. Script alignment: authentic native script (Hangul, Kana, Han, Cyrillic, etc.)
 *    vs incompatible foreign adaptations or romanized transliterations.
 * 2. Version and language adaptation matching: penalizes unsolicited language translations
 *    (e.g. "Japanese Ver", "Chinese Ver", "English Ver") while honoring explicit user requests.
 * 3. Performance modifiers: penalizes unsolicited "Instrumental", "Karaoke", "Live", etc.
 * 4. Title similarity and synchronization: rewards exact title matches and synchronized LRC.
 */
object LyricCandidateMatcher {
    data class Candidate(
        val lyrics: String,
        val isSynced: Boolean,
        val trackName: String,
        val albumName: String = "",
    )

    enum class ScriptGroup {
        LATIN,
        HANGUL,
        JAPANESE_KANA,
        HAN,
        CYRILLIC,
        ARABIC,
        DEVANAGARI,
        THAI,
        GREEK,
        HEBREW,
        OTHER,
    }

    private val LANGUAGE_TAG_REGEX =
        Regex(
            """(?i)(?:""" +
                """\b(japanese|korean|chinese|mandarin|cantonese|english|""" +
                """spanish|french|german|italian|portuguese|russian)\s+(?:ver(?:sion)?|mix|edit|dub)\b|""" +
                """\b(jp|kr|cn|eng|es|fr|de|it|pt|ru)\s+ver(?:sion)?\b|""" +
                """[\(\[\{]\s*(?:[^)\]}]*?\b)?""" +
                """(japanese|korean|chinese|mandarin|cantonese|english|spanish|""" +
                """french|german|italian|portuguese|russian|日本語|한국어|中文|español)\b[^)\]}]*[\)\]\}]|""" +
                """\b(日本語|한국어|中文)\b""" +
                """)""",
        )

    private val MODIFIER_TAG_REGEX =
        Regex(
            """(?i)(?:""" +
                """[\(\[\{]\s*(?:[^)\]}]*?\b)?(instrumental|karaoke|acoustic|live|remix|cover|demo|orchestral)\b[^)\]}]*[\)\]\}]|""" +
                """\b(instrumental|karaoke)\b""" +
                """)""",
        )

    fun extractLanguageTags(text: String): Set<String> {
        if (text.isEmpty()) return emptySet()
        val tags = mutableSetOf<String>()
        val matches = LANGUAGE_TAG_REGEX.findAll(text)
        for (m in matches) {
            val raw = (m.groups[1]?.value ?: m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value ?: "").lowercase()
            when (raw) {
                "jp", "japanese", "日本語" -> tags.add("japanese")
                "kr", "korean", "한국어" -> tags.add("korean")
                "cn", "chinese", "mandarin", "cantonese", "中文" -> tags.add("chinese")
                "en", "eng", "english" -> tags.add("english")
                "es", "spanish", "español" -> tags.add("spanish")
                "fr", "french" -> tags.add("french")
                "de", "german" -> tags.add("german")
                "it", "italian" -> tags.add("italian")
                "pt", "portuguese" -> tags.add("portuguese")
                "ru", "russian" -> tags.add("russian")
            }
        }
        return tags
    }

    fun extractModifierTags(text: String): Set<String> {
        if (text.isEmpty()) return emptySet()
        val tags = mutableSetOf<String>()
        val matches = MODIFIER_TAG_REGEX.findAll(text)
        for (m in matches) {
            val raw = (m.groups[1]?.value ?: m.groups[2]?.value ?: "").lowercase()
            when (raw) {
                "instrumental", "karaoke" -> tags.add("instrumental")
                "acoustic" -> tags.add("acoustic")
                "live" -> tags.add("live")
                "remix" -> tags.add("remix")
                "cover" -> tags.add("cover")
                "demo" -> tags.add("demo")
                "orchestral" -> tags.add("orchestral")
            }
        }
        return tags
    }

    fun detectScriptGroups(text: String): Set<ScriptGroup> {
        if (text.isEmpty()) return emptySet()
        val scripts = mutableSetOf<ScriptGroup>()
        var hasHan = false
        var hasKana = false
        var hasHangul = false

        for (i in 0 until text.length) {
            val cp = text.codePointAt(i)
            if (!Character.isLetter(cp)) continue
            when (Character.UnicodeScript.of(cp)) {
                Character.UnicodeScript.LATIN -> {
                    scripts.add(ScriptGroup.LATIN)
                }

                Character.UnicodeScript.HANGUL -> {
                    hasHangul = true
                    scripts.add(ScriptGroup.HANGUL)
                }

                Character.UnicodeScript.HIRAGANA,
                Character.UnicodeScript.KATAKANA,
                -> {
                    hasKana = true
                    scripts.add(ScriptGroup.JAPANESE_KANA)
                }

                Character.UnicodeScript.HAN -> {
                    hasHan = true
                }

                Character.UnicodeScript.CYRILLIC -> {
                    scripts.add(ScriptGroup.CYRILLIC)
                }

                Character.UnicodeScript.ARABIC -> {
                    scripts.add(ScriptGroup.ARABIC)
                }

                Character.UnicodeScript.DEVANAGARI -> {
                    scripts.add(ScriptGroup.DEVANAGARI)
                }

                Character.UnicodeScript.THAI -> {
                    scripts.add(ScriptGroup.THAI)
                }

                Character.UnicodeScript.GREEK -> {
                    scripts.add(ScriptGroup.GREEK)
                }

                Character.UnicodeScript.HEBREW -> {
                    scripts.add(ScriptGroup.HEBREW)
                }

                Character.UnicodeScript.COMMON,
                Character.UnicodeScript.INHERITED,
                -> {
                    Unit
                }

                else -> {
                    scripts.add(ScriptGroup.OTHER)
                }
            }
        }

        if (hasHan && !hasKana && !hasHangul) {
            scripts.add(ScriptGroup.HAN)
        }
        return scripts
    }

    fun nonLatinScripts(text: String): Set<ScriptGroup> = detectScriptGroups(text) - ScriptGroup.LATIN

    fun languageToScript(lang: String): ScriptGroup? =
        when (lang) {
            "japanese" -> ScriptGroup.JAPANESE_KANA
            "korean" -> ScriptGroup.HANGUL
            "chinese" -> ScriptGroup.HAN
            "russian" -> ScriptGroup.CYRILLIC
            else -> null
        }

    fun inferExpectedScripts(
        queryArtist: String,
        queryTitle: String,
        candidates: List<Candidate>,
    ): Set<ScriptGroup> {
        val queryScripts = nonLatinScripts("$queryArtist $queryTitle")
        if (queryScripts.isNotEmpty()) return queryScripts

        val queryLangTags = extractLanguageTags(queryTitle)
        val authenticCandidates =
            candidates.filter { candidate ->
                val candLangTags = extractLanguageTags("${candidate.trackName} ${candidate.albumName}")
                val unwantedLangs = candLangTags - queryLangTags
                val candModifiers = extractModifierTags("${candidate.trackName} ${candidate.albumName}")
                unwantedLangs.isEmpty() && "instrumental" !in candModifiers
            }

        val scriptCounts = mutableMapOf<ScriptGroup, Int>()
        for (candidate in authenticCandidates) {
            val nonLatin = nonLatinScripts(candidate.lyrics) + nonLatinScripts(candidate.trackName)
            for (script in nonLatin) {
                scriptCounts[script] = (scriptCounts[script] ?: 0) + 1
            }
        }

        if (scriptCounts.isEmpty()) return emptySet()

        val maxCount = scriptCounts.values.maxOrNull() ?: 0
        return scriptCounts.filterValues { it >= maxCount }.keys
    }

    fun scoreCandidate(
        candidate: Candidate,
        cleanTitle: String,
        expectedScripts: Set<ScriptGroup>,
        queryLangTags: Set<String>,
        queryModifiers: Set<String>,
    ): Int {
        var score = 0
        val candScripts = nonLatinScripts(candidate.lyrics)
        val decor = "${candidate.trackName} ${candidate.albumName}"
        val candLangTags = extractLanguageTags(decor)
        val candModifiers = extractModifierTags(decor)

        // 1. Script agreement
        if (expectedScripts.isNotEmpty()) {
            if (candScripts.intersect(expectedScripts).isNotEmpty()) {
                score += 150
            } else if (candScripts.isNotEmpty()) {
                // Incompatible foreign non-Latin script
                score -= 200
            }
        } else {
            // Expected Latin
            if (candScripts.isNotEmpty()) {
                score -= 100
            }
        }

        // 2. Language version alignment
        val unwantedLangs = candLangTags - queryLangTags
        val wantedLangs = candLangTags.intersect(queryLangTags)
        score -= unwantedLangs.size * 150
        score += wantedLangs.size * 100

        // 3. Modifier alignment
        val unwantedModifiers = candModifiers - queryModifiers
        val wantedModifiers = candModifiers.intersect(queryModifiers)
        if ("instrumental" in unwantedModifiers) {
            score -= 250
        }
        score -= (unwantedModifiers - "instrumental").size * 40
        score += wantedModifiers.size * 50

        // 4. Title similarity
        if (cleanTitle.isNotEmpty()) {
            if (candidate.trackName.equals(cleanTitle, ignoreCase = true)) {
                score += 30
            } else if (TrackMatchKeys.normalize(candidate.trackName) == TrackMatchKeys.normalize(cleanTitle)) {
                score += 20
            }
        }

        // 5. Synchronized lyrics preference
        if (candidate.isSynced) {
            score += 15
        }

        return score
    }

    fun selectBest(
        candidates: List<Candidate>,
        targetTitle: String,
        targetArtist: String = "",
    ): Candidate? {
        if (candidates.isEmpty()) return null
        val queryLangTags = extractLanguageTags(targetTitle)
        val queryModifiers = extractModifierTags(targetTitle)

        val explicitLangScripts = queryLangTags.mapNotNull { languageToScript(it) }.toSet()
        val explicitSourceScripts = nonLatinScripts("$targetArtist $targetTitle")

        val expectedScripts =
            when {
                explicitLangScripts.isNotEmpty() -> explicitLangScripts
                explicitSourceScripts.isNotEmpty() -> explicitSourceScripts
                else -> inferExpectedScripts(targetArtist, targetTitle, candidates)
            }

        var bestScore = Int.MIN_VALUE
        var bestCandidate: Candidate? = null

        for (candidate in candidates) {
            val score =
                scoreCandidate(
                    candidate = candidate,
                    cleanTitle = targetTitle,
                    expectedScripts = expectedScripts,
                    queryLangTags = queryLangTags,
                    queryModifiers = queryModifiers,
                )
            if (score > bestScore) {
                bestScore = score
                bestCandidate = candidate
            }
        }

        return bestCandidate
    }

    /**
     * Checks if exact lyrics retrieved from an endpoint match the target song without
     * foreign script incompatibility or unwanted language translation.
     */
    fun isValidExactMatch(
        lyrics: String,
        targetTitle: String,
        targetArtist: String = "",
    ): Boolean {
        if (lyrics.isBlank()) return false
        val candidate =
            Candidate(
                lyrics = lyrics,
                isSynced = false,
                trackName = targetTitle,
                albumName = "",
            )
        val queryLangTags = extractLanguageTags(targetTitle)
        val queryModifiers = extractModifierTags(targetTitle)

        val explicitLangScripts = queryLangTags.mapNotNull { languageToScript(it) }.toSet()
        val explicitSourceScripts = nonLatinScripts("$targetArtist $targetTitle")
        val expectedScripts =
            when {
                explicitLangScripts.isNotEmpty() -> explicitLangScripts
                explicitSourceScripts.isNotEmpty() -> explicitSourceScripts
                else -> emptySet()
            }

        val candScripts = nonLatinScripts(lyrics)
        if (expectedScripts.isNotEmpty()) {
            if (candScripts.isNotEmpty() && candScripts.intersect(expectedScripts).isEmpty()) {
                return false
            }
        } else if (explicitLangScripts.isEmpty()) {
            // Source is Latin and didn't request a foreign language
            // If the lyrics contain Japanese Kana, it is usually an unwanted Japanese version from LRCLIB
            if (ScriptGroup.JAPANESE_KANA in candScripts) {
                return false
            }
        }
        return true
    }
}
