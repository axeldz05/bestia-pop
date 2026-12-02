package com.bestiapop.android.ui.state

import androidx.compose.runtime.Immutable
import com.bestiapop.android.data.model.OfflineMessages
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.network.LyricsTranslationResult
import com.bestiapop.android.data.network.LyricsTranslationService
import com.bestiapop.android.data.network.LyricsTranslationSource
import com.bestiapop.android.data.preferences.JapanesePhoneticMode
import com.bestiapop.android.data.preferences.LyricsPreferencesRepository
import com.bestiapop.android.data.preferences.LyricsSettings
import com.bestiapop.android.data.util.LyricsPhoneticProcessor
import com.bestiapop.android.data.util.SongPathNormalizer
import com.bestiapop.android.domain.repository.IMusicRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * Bundled translation and phonetic status for lyrics displays like [com.bestiapop.android.ui.screens.NowPlayingScreen].
 */
@Immutable
data class LyricsTranslationState(
    val isTranslationActive: Boolean = false,
    val isFetchingTranslation: Boolean = false,
    val translationSource: LyricsTranslationSource? = null,
    val pendingGoogleTranslatePrompt: Boolean = false,
    val romanizationVersion: Int = 0,
    val translationVersion: Int = 0,
)

/**
 * Coordinator for lyrics retrieval (local and remote), translation caching, romanization,
 * and lyrics preferences. Keeps [com.bestiapop.android.ui.MusicPlayerViewModel] lean.
 */
class LyricsCoordinator(
    private val scope: CoroutineScope,
    private val repository: IMusicRepository,
    private val lyricsPreferences: LyricsPreferencesRepository,
    private val updateCurrentSongLyrics: (songId: Long, lyrics: String?) -> Unit,
    private val updateCurrentItemLyrics: (lyrics: String?) -> Unit,
    private val isOnline: () -> Boolean = { true },
    private val toast: (String) -> Unit = {},
) {
    val settings: StateFlow<LyricsSettings> =
        lyricsPreferences.settingsFlow.stateIn(
            scope = scope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = LyricsSettings(),
        )

    private val _translationState = MutableStateFlow(LyricsTranslationState())
    val translationState: StateFlow<LyricsTranslationState> = _translationState.asStateFlow()

    private val _isFetching = MutableStateFlow(false)
    val isFetching: StateFlow<Boolean> = _isFetching.asStateFlow()

    private val _fetchError = MutableStateFlow<String?>(null)
    val fetchError: StateFlow<String?> = _fetchError.asStateFlow()

    private val translationCache: MutableMap<Long, LyricsTranslationResult> =
        Collections.synchronizedMap(
            object : LinkedHashMap<Long, LyricsTranslationResult>(32, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, LyricsTranslationResult>?): Boolean = size > 50
            },
        )

    private val romanizationCache: MutableMap<Long, List<String>> =
        Collections.synchronizedMap(
            object : LinkedHashMap<Long, List<String>>(32, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<String>>?): Boolean = size > 50
            },
        )

    private val lyricsLookupAttempted: MutableSet<Long> =
        Collections.synchronizedSet(
            object : LinkedHashSet<Long>() {
                override fun add(element: Long): Boolean {
                    if (size >= 300) {
                        val it = iterator()
                        if (it.hasNext()) {
                            val first = it.next()
                            remove(first)
                        }
                    }
                    return super.add(element)
                }
            },
        )

    fun setPhoneticGuideEnabled(enabled: Boolean) {
        scope.launch { lyricsPreferences.setPhoneticGuideEnabled(enabled) }
    }

    fun setJapanesePhoneticMode(mode: JapanesePhoneticMode) {
        scope.launch { lyricsPreferences.setJapanesePhoneticMode(mode) }
    }

    fun setAskBeforeGoogleTranslate(ask: Boolean) {
        scope.launch { lyricsPreferences.setAskBeforeGoogleTranslate(ask) }
    }

    fun cancelGoogleTranslatePrompt() {
        _translationState.update { it.copy(pendingGoogleTranslatePrompt = false) }
    }

    fun confirmGoogleTranslate(
        song: Song,
        lines: List<String>,
    ) {
        _translationState.update { it.copy(pendingGoogleTranslatePrompt = false) }
        translateWithGoogleInternal(song, lines)
    }

    fun toggleLyricsTranslation(
        song: Song,
        lines: List<String>,
    ) {
        if (_translationState.value.isTranslationActive) {
            _translationState.update { it.copy(isTranslationActive = false) }
            return
        }
        translateCommunityInternal(song, lines)
    }

    private fun checkOnline(): Boolean {
        if (!isOnline()) {
            toast(OfflineMessages.connectionDisabled)
            return false
        }
        return true
    }

    private fun translateCommunityInternal(
        song: Song,
        lines: List<String>,
    ) {
        val cached = translationCache[song.id]
        if (cached != null) {
            _translationState.update {
                it.copy(
                    isTranslationActive = true,
                    translationSource = LyricsTranslationSource(cached.sourceName, cached.sourceUrl),
                )
            }
            return
        }

        if (!checkOnline()) return

        scope.launch {
            _translationState.update { it.copy(isFetchingTranslation = true) }
            val community = LyricsTranslationService.fetchCommunityTranslation(song.artist, song.title)
            if (community != null) {
                translationCache[song.id] = community
                _translationState.update {
                    it.copy(
                        isFetchingTranslation = false,
                        isTranslationActive = true,
                        translationSource = LyricsTranslationSource(community.sourceName, community.sourceUrl),
                        translationVersion = it.translationVersion + 1,
                    )
                }
            } else {
                if (settings.value.askBeforeGoogleTranslate) {
                    _translationState.update {
                        it.copy(
                            isFetchingTranslation = false,
                            pendingGoogleTranslatePrompt = true,
                        )
                    }
                } else {
                    _translationState.update { it.copy(isFetchingTranslation = false) }
                    translateWithGoogleInternal(song, lines)
                }
            }
        }
    }

    private fun translateWithGoogleInternal(
        song: Song,
        lines: List<String>,
    ) {
        if (!checkOnline()) return
        scope.launch {
            _translationState.update { it.copy(isFetchingTranslation = true) }
            val gResult = LyricsTranslationService.translateWithGoogle(lines)
            if (gResult != null) {
                translationCache[song.id] = gResult
                _translationState.update {
                    it.copy(
                        isFetchingTranslation = false,
                        isTranslationActive = true,
                        translationSource = LyricsTranslationSource(gResult.sourceName, gResult.sourceUrl),
                        translationVersion = it.translationVersion + 1,
                    )
                }
            } else {
                _translationState.update { it.copy(isFetchingTranslation = false) }
            }
        }
    }

    fun ensureRomanization(
        songId: Long,
        lines: List<String>,
    ) {
        if (!isOnline()) return
        if (romanizationCache.containsKey(songId)) return
        val hasNonLatin = lines.any { LyricsPhoneticProcessor.hasNonLatinScript(it) }
        if (!hasNonLatin) {
            romanizationCache[songId] = emptyList()
            return
        }

        scope.launch {
            val res = LyricsTranslationService.fetchRomanization(lines)
            if (res != null) {
                romanizationCache[songId] = res.lines
                _translationState.update { it.copy(romanizationVersion = it.romanizationVersion + 1) }
            }
        }
    }

    fun getTranslatedLines(songId: Long): List<String>? = translationCache[songId]?.lines

    fun getRomanizedLines(songId: Long): List<String>? = romanizationCache[songId]?.takeIf { it.isNotEmpty() }

    fun clearFetchError() {
        _fetchError.value = null
    }

    private var fetchJob: Job? = null
    private var fetchingSongId: Long? = null
    private val fetchGeneration = AtomicLong(0L)

    fun ensureLyrics(
        song: Song,
        force: Boolean = false,
    ) {
        if (song.id == 0L) return
        val currentLyrics = song.lyrics?.trim()?.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        if (currentLyrics != null && !force) return
        if (!force && lyricsLookupAttempted.contains(song.id)) return
        if (!force && fetchingSongId == song.id && fetchJob?.isActive == true) return

        val isRemoteStream = song.id < 0L

        fetchJob?.cancel()
        fetchingSongId = song.id
        val requestGeneration = fetchGeneration.incrementAndGet()
        fetchJob =
            scope.launch {
                _isFetching.value = true
                _fetchError.value = null
                try {
                    if (!isRemoteStream) {
                        val localLyrics =
                            repository.findLocalLyrics(song)?.trim()?.takeIf {
                                it.isNotBlank() && !it.equals("null", ignoreCase = true)
                            }
                        if (localLyrics != null) {
                            lyricsLookupAttempted.add(song.id)
                            repository.updateSongLyrics(song.id, localLyrics)
                            updateCurrentSongLyrics(song.id, localLyrics)
                            return@launch
                        }
                    }

                    if (!isOnline()) {
                        if (force) _fetchError.value = OfflineMessages.connectionDisabled
                        return@launch
                    }

                    when (val result = repository.fetchSongLyricsResult(song)) {
                        is com.bestiapop.android.domain.repository.LyricsLookupResult.Found -> {
                            lyricsLookupAttempted.add(song.id)
                            val onlineLyrics = result.lyrics
                            if (isRemoteStream) {
                                updateCurrentItemLyrics(onlineLyrics)
                            } else {
                                repository.updateSongLyrics(song.id, onlineLyrics)
                                updateCurrentSongLyrics(song.id, onlineLyrics)
                                repository.saveCompanionLrc(song, onlineLyrics)
                            }
                        }

                        com.bestiapop.android.domain.repository.LyricsLookupResult.NotFound -> {
                            lyricsLookupAttempted.add(song.id)
                            _fetchError.value = "No se encontró letra"
                        }

                        com.bestiapop.android.domain.repository.LyricsLookupResult.NetworkError -> {
                            _fetchError.value = "Error al buscar letra"
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    _fetchError.value = "Error al buscar letra"
                } finally {
                    if (fetchGeneration.get() == requestGeneration) {
                        _isFetching.value = false
                        fetchingSongId = null
                    }
                }
            }
    }

    fun retryFetchLyrics(song: Song) {
        ensureLyrics(song, force = true)
    }

    fun enhanceSongMetadataAndLyrics(song: Song) {
        requestMetadataEnhancement(song, force = true)
    }

    private fun songNeedsMetadataEnhancement(song: Song): Boolean {
        val artMissing = !SongPathNormalizer.hasUsableArtwork(song.artworkUri)
        val durationMissing = song.durationMs <= 0
        return artMissing || durationMissing
    }

    private fun requestMetadataEnhancement(
        song: Song,
        force: Boolean = false,
    ) {
        if (!force && !songNeedsMetadataEnhancement(song)) return
        scope.launch {
            repository.enhanceSongMetadataAndLyrics(song)
        }
    }

    fun updateSongLyrics(
        songId: Long,
        lyrics: String?,
    ) {
        scope.launch {
            repository.updateSongLyrics(songId, lyrics)
            updateCurrentSongLyrics(songId, lyrics)
        }
    }

    fun fetchSongLyrics(
        song: Song,
        onResult: (String?) -> Unit,
    ) {
        scope.launch {
            val lyrics =
                repository.fetchSongLyrics(song)?.trim()?.takeIf {
                    it.isNotBlank() && !it.equals("null", ignoreCase = true)
                }
            onResult(lyrics)
        }
    }
}
