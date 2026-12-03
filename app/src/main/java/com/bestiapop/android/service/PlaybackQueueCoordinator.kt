package com.bestiapop.android.service

import androidx.media3.common.Player
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.model.RepeatMode
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.isLocalArtworkUri
import com.bestiapop.android.data.model.isYouTubeArtworkUri
import com.bestiapop.android.data.model.toPlayableItem
import com.bestiapop.android.data.model.withFreshQueueEntryIds
import com.bestiapop.android.data.playback.PlaybackChangeHint
import com.bestiapop.android.data.playback.PlaybackQueueOrder
import com.bestiapop.android.data.playback.PlaybackQueueSlots
import com.bestiapop.android.data.preferences.PlaybackModeClear
import com.bestiapop.android.data.preferences.PlaybackModeRestore
import com.bestiapop.android.domain.util.IdentifyRanking
import com.bestiapop.android.domain.util.TrackMatchKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal data class ResolvedLaunchModes(
    val willShuffle: Boolean,
    val nextRepeat: RepeatMode,
)

internal class PlaybackQueueCoordinator(
    private val scope: CoroutineScope,
    private val dependencies: PlaybackRuntimeDependencies,
    private val getQueue: () -> List<PlayableItem>,
    private val onSetQueue: (List<PlayableItem>) -> Unit,
    private val getCurrentItem: () -> PlayableItem?,
    private val onSetCurrentItem: (PlayableItem?, persistLastPlayed: Boolean, hint: PlaybackChangeHint) -> Unit,
    private val getRepeatMode: () -> RepeatMode,
    private val onSetRepeatModeState: (RepeatMode) -> Unit,
    private val isShuffle: () -> Boolean,
    private val onSetShuffleState: (Boolean) -> Unit,
    private val getPlaybackPositionMs: () -> Long,
    private val onSetPlaybackPositionMs: (Long) -> Unit,
    private val isPlayWhenReadyIntent: () -> Boolean,
    private val onSetPlayWhenReadyIntent: (Boolean) -> Unit,
    private val getController: () -> PlaybackControllerFacade?,
    private val hasMaterializedTimeline: () -> Boolean,
    private val setTimelineMaterialized: (Boolean) -> Unit,
    private val getLastMediaItemIndex: () -> Int,
    private val setLastMediaItemIndex: (Int) -> Unit,
    private val currentQueueIndex: () -> Int,
    private val onInvalidatePlaybackWork: (clearRejectedEntries: Boolean) -> Unit,
    private val onRestartAsyncPlaybackWork: () -> Unit,
    private val onPersistPlaybackSession: (force: Boolean) -> Unit,
    private val onBumpQueueFocus: () -> Unit,
    private val onStopRadio: () -> Unit,
    private val onStartAutoRadioOnQueueEnd: () -> Unit,
    private val onCancelPendingPlayIntent: () -> Unit,
    private val onClearDiscoverPlaybackOrigin: () -> Unit,
    private val onReleaseControllerIfIdle: () -> Unit,
    private val onEnsureControllerConnection: () -> Unit,
    private val applyQueueReorder: (newOrder: List<PlayableItem>, focusIndex: Int, positionMs: Long, startPlaying: Boolean) -> Unit,
    private val mutateMaterializedTimeline: (syncShuffle: Boolean, mutation: (PlaybackControllerFacade) -> Unit) -> Unit,
    private val onBatchAppended: (previousQueueSize: Int, additions: List<PlayableItem>) -> Unit,
    private val onBatchInserted: (insertAt: Int, additions: List<PlayableItem>) -> Unit,
    private val onItemRemovedFromTimeline: (globalIndex: Int, previousQueueSize: Int) -> Unit,
    private val onItemMovedInTimeline: (fromIndex: Int, toIndex: Int, focusIndex: Int) -> Unit,
    private val toPlayerIndex: (Int) -> Int,
    private val hasPartialWindow: () -> Boolean,
    private val syncChangedTimelineItems: (oldQueue: List<PlayableItem>, newQueue: List<PlayableItem>) -> Unit,
    private val resetTimelineWindowBounds: (Int) -> Unit,
    private val onSetPendingExternalPlaybackModes: (Pair<Boolean, RepeatMode>?) -> Unit,
) {
    var preShuffleOrder: List<String>? = null
        internal set

    fun toggleRepeatMode() {
        setRepeatMode(
            when (getRepeatMode()) {
                RepeatMode.OFF -> RepeatMode.ALL
                RepeatMode.ALL -> RepeatMode.ONE
                RepeatMode.ONE -> RepeatMode.OFF
            },
        )
    }

    fun setShuffleMode(enabled: Boolean) {
        if (enabled == isShuffle()) return
        onInvalidatePlaybackWork(false)
        val items = getQueue()
        val position =
            if (hasMaterializedTimeline()) {
                getController()?.currentPosition?.coerceAtLeast(0L) ?: getPlaybackPositionMs()
            } else {
                getPlaybackPositionMs()
            }
        val wasPlaying = isPlayWhenReadyIntent()
        if (enabled) {
            setShuffleEnabled(true)
            if (items.isNotEmpty()) {
                val (shuffled, index) =
                    permuteQueueToPlayOrder(
                        items,
                        currentQueueIndex(),
                        backupSource = true,
                    )
                applyQueueReorder(shuffled, index, position, wasPlaying)
            }
        } else {
            val restored = preShuffleQueueOrNull()
            val currentSlot = getCurrentItem()?.queueEntryId
            setShuffleEnabled(false)
            if (!restored.isNullOrEmpty()) {
                val index =
                    restored
                        .indexOfFirst { it.queueEntryId == currentSlot }
                        .takeIf { it >= 0 } ?: 0
                applyQueueReorder(restored, index, position, wasPlaying)
            }
        }
        onBumpQueueFocus()
        onPersistPlaybackSession(true)
        onRestartAsyncPlaybackWork()
    }

    fun toggleShuffle() {
        setShuffleMode(!isShuffle())
    }

    fun addPlayableBatch(items: List<PlayableItem>) {
        if (items.isEmpty()) return
        onInvalidatePlaybackWork(false)
        val additions = items.withFreshQueueEntryIds()
        val previousSize = getQueue().size
        onSetQueue(getQueue() + additions)
        if (previousSize == 0) {
            setLastMediaItemIndex(0)
            onSetCurrentItem(additions.first(), true, PlaybackChangeHint.NEW_PLAYBACK)
        }
        onBatchAppended(previousSize, additions)
        onEnsureControllerConnection()
        onPersistPlaybackSession(true)
        onRestartAsyncPlaybackWork()
    }

    fun playNextBatch(items: List<PlayableItem>) {
        if (items.isEmpty()) return
        onInvalidatePlaybackWork(false)
        val additions = items.withFreshQueueEntryIds()
        val live = getQueue().toMutableList()
        val wasEmpty = live.isEmpty()
        val currentIndex = currentQueueIndex().coerceAtLeast(0)
        val insertAt = if (wasEmpty) 0 else (currentIndex + 1).coerceAtMost(live.size)
        live.addAll(insertAt, additions)
        onSetQueue(live)
        if (wasEmpty) {
            setLastMediaItemIndex(0)
            onSetCurrentItem(additions.first(), true, PlaybackChangeHint.NEW_PLAYBACK)
        }
        onBatchInserted(insertAt, additions)
        onEnsureControllerConnection()
        onPersistPlaybackSession(true)
        onRestartAsyncPlaybackWork()
    }

    fun updateAlbumArtworkInQueue(
        albumKey: String,
        artworkUri: String?,
        artistKey: String? = null,
    ) {
        val expectedArtist =
            artistKey
                ?.trim()
                ?.takeIf { it.isNotBlank() && !IdentifyRanking.isPlaceholderArtist(it) }

        fun matchesAlbum(
            itemAlbum: String,
            itemArtist: String,
        ): Boolean {
            val albumMatched =
                itemAlbum.equals(albumKey, ignoreCase = true) ||
                    com.bestiapop.android.domain.util
                        .albumIdentityKey(itemAlbum) ==
                    com.bestiapop.android.domain.util
                        .albumIdentityKey(albumKey)
            if (!albumMatched) return false
            if (expectedArtist == null) return true
            return com.bestiapop.android.domain.util
                .artistsCompatible(itemArtist, expectedArtist)
        }

        fun shouldAdoptArtwork(existingArt: String?): Boolean =
            existingArt.isNullOrBlank() ||
                (!isLocalArtworkUri(existingArt) && isLocalArtworkUri(artworkUri)) ||
                (isYouTubeArtworkUri(existingArt) && !isYouTubeArtworkUri(artworkUri) && !artworkUri.isNullOrBlank())

        val current = getCurrentItem()
        if (current != null) {
            when (current) {
                is PlayableItem.Local -> {
                    if (matchesAlbum(current.song.album, current.song.artist) && shouldAdoptArtwork(current.artworkUri)) {
                        onSetCurrentItem(
                            current.copy(resolvedArtworkUri = artworkUri),
                            false,
                            PlaybackChangeHint.METADATA_UPDATE,
                        )
                    }
                }

                is PlayableItem.Remote -> {
                    if (matchesAlbum(current.identity.album, current.identity.artist) && shouldAdoptArtwork(current.artworkUri)) {
                        onSetCurrentItem(
                            current.copy(identity = current.identity.copy(artworkUri = artworkUri)),
                            false,
                            PlaybackChangeHint.METADATA_UPDATE,
                        )
                    }
                }
            }
        }
        val q = getQueue()
        var changed = false
        val newQ =
            q.map { item ->
                when (item) {
                    is PlayableItem.Local -> {
                        if (matchesAlbum(item.song.album, item.song.artist) && shouldAdoptArtwork(item.artworkUri)) {
                            changed = true
                            item.copy(resolvedArtworkUri = artworkUri)
                        } else {
                            item
                        }
                    }

                    is PlayableItem.Remote -> {
                        if (matchesAlbum(item.identity.album, item.identity.artist) && shouldAdoptArtwork(item.artworkUri)) {
                            changed = true
                            item.copy(identity = item.identity.copy(artworkUri = artworkUri))
                        } else {
                            item
                        }
                    }
                }
            }
        if (changed) {
            onSetQueue(newQ)
            syncChangedTimelineItems(q, newQ)
        }
    }

    fun upgradeMatchingRemoteQueueEntries(song: Song) {
        val q = getQueue()
        val songKeys = TrackMatchKeys.candidateMatchKeys(song.artist, song.title).toSet()
        if (songKeys.isEmpty()) return
        var changed = false
        val newQ =
            q.map { item ->
                if (item is PlayableItem.Remote) {
                    val itemKeys = TrackMatchKeys.candidateMatchKeys(item.artist, item.title)
                    if (itemKeys.any { it in songKeys }) {
                        changed = true
                        val adoptedArtwork =
                            when {
                                isLocalArtworkUri(song.artworkUri) -> song.artworkUri

                                isLocalArtworkUri(item.artworkUri) -> item.artworkUri

                                isYouTubeArtworkUri(item.artworkUri) && !song.artworkUri.isNullOrBlank() &&
                                    !isYouTubeArtworkUri(song.artworkUri) -> song.artworkUri

                                !song.artworkUri.isNullOrBlank() -> song.artworkUri

                                else -> item.artworkUri
                            }
                        song.toPlayableItem(
                            queueEntryId = item.queueEntryId,
                            artworkUri = adoptedArtwork,
                        )
                    } else {
                        item
                    }
                } else {
                    item
                }
            }
        if (!changed) return
        onSetQueue(newQ)
        syncChangedTimelineItems(q, newQ)
        val current = getCurrentItem()
        if (current is PlayableItem.Remote) {
            val matching = newQ.firstOrNull { it.queueEntryId == current.queueEntryId }
            if (matching != null && matching is PlayableItem.Local) {
                onSetCurrentItem(matching, false, PlaybackChangeHint.METADATA_UPDATE)
            }
        }
        if (isLocalArtworkUri(song.artworkUri) && !IdentifyRanking.isGenericAlbum(song.album)) {
            updateAlbumArtworkInQueue(song.album, song.artworkUri, song.artist)
        }
    }

    fun removeFromQueue(queueEntryId: String): Boolean {
        val index = getQueue().indexOfFirst { it.queueEntryId == queueEntryId }
        if (index !in getQueue().indices) return false
        removeFromQueue(index)
        return true
    }

    fun removeFromQueue(index: Int) {
        val old = getQueue()
        if (index !in old.indices) return
        onInvalidatePlaybackWork(false)
        val currentSlot = getCurrentItem()?.queueEntryId
        val currentIndex = currentQueueIndex().coerceIn(old.indices)
        val live = old.toMutableList().apply { removeAt(index) }
        onSetQueue(live)
        if (live.isEmpty()) {
            onStopRadio()
            onSetPlayWhenReadyIntent(false)
            onCancelPendingPlayIntent()
            getController()?.pause()
            mutateMaterializedTimeline(true) { it.clearMediaItems() }
            resetTimelineWindowBounds(0)
            setLastMediaItemIndex(-1)
            onSetPlaybackPositionMs(0L)
            onClearDiscoverPlaybackOrigin()
            onSetCurrentItem(null, false, PlaybackChangeHint.METADATA_UPDATE)
            setTimelineMaterialized(false)
        } else {
            onItemRemovedFromTimeline(index, old.size)
            val nextIndex =
                when {
                    index < currentIndex -> currentIndex - 1
                    index == currentIndex -> index.coerceAtMost(live.lastIndex)
                    else -> currentIndex
                }.coerceIn(live.indices)
            setLastMediaItemIndex(nextIndex)
            if (currentSlot == old[index].queueEntryId) {
                onSetPlaybackPositionMs(0L)
                onSetCurrentItem(live[nextIndex], true, PlaybackChangeHint.NEW_PLAYBACK)
            }
        }
        onPersistPlaybackSession(true)
        if (live.isNotEmpty()) {
            onRestartAsyncPlaybackWork()
        }
        onReleaseControllerIfIdle()
    }

    fun clearQueue() {
        onInvalidatePlaybackWork(false)
        onStopRadio()
        onSetPlayWhenReadyIntent(false)
        onCancelPendingPlayIntent()
        getController()?.pause()
        onSetQueue(emptyList())
        mutateMaterializedTimeline(true) { it.clearMediaItems() }
        resetTimelineWindowBounds(0)
        setLastMediaItemIndex(-1)
        onSetPlaybackPositionMs(0L)
        onClearDiscoverPlaybackOrigin()
        onSetCurrentItem(null, false, PlaybackChangeHint.METADATA_UPDATE)
        setTimelineMaterialized(false)
        onPersistPlaybackSession(true)
        onReleaseControllerIfIdle()
    }

    fun moveQueueItem(
        fromIndex: Int,
        toIndex: Int,
    ) {
        val live = getQueue().toMutableList()
        if (fromIndex !in live.indices || toIndex !in live.indices || fromIndex == toIndex) return
        onInvalidatePlaybackWork(false)
        val currentSlot = getCurrentItem()?.queueEntryId
        live.add(toIndex, live.removeAt(fromIndex))
        onSetQueue(live)
        val focusIndex =
            live
                .indexOfFirst { it.queueEntryId == currentSlot }
                .takeIf { it >= 0 }
                ?: getLastMediaItemIndex().coerceIn(live.indices)
        setLastMediaItemIndex(focusIndex)
        onItemMovedInTimeline(fromIndex, toIndex, focusIndex)
        onPersistPlaybackSession(true)
        onRestartAsyncPlaybackWork()
    }

    fun permuteQueueToPlayOrder(
        items: List<PlayableItem>,
        currentIndex: Int,
        backupSource: Boolean,
    ): Pair<List<PlayableItem>, Int> {
        if (items.isEmpty()) return items to 0
        if (backupSource) preShuffleOrder = PlaybackQueueSlots.capturePreShuffleOrder(items)
        val order = PlaybackQueueOrder.shufflePlayOrder(items.size, currentIndex)
        return PlaybackQueueOrder.applyPlayOrder(items, order) to 0
    }

    fun preShuffleQueueOrNull(): List<PlayableItem>? {
        val order = preShuffleOrder ?: return null
        return PlaybackQueueSlots.restorePreShuffleOrder(getQueue(), order)
    }

    fun setShuffleEnabled(
        enabled: Boolean,
        syncPlayer: Boolean = true,
    ) {
        val wasEnabled = isShuffle()
        onSetShuffleState(enabled)
        scope.launch { dependencies.persistShuffle(enabled) }
        if (!enabled && wasEnabled) {
            preShuffleOrder = null
        }
        if (syncPlayer) {
            syncShuffleToPlayer()
        }
    }

    fun disableShuffleRestoringOrder() {
        if (!isShuffle()) return
        val restored = preShuffleQueueOrNull()
        val currentSlot = getCurrentItem()?.queueEntryId
        val position =
            if (hasMaterializedTimeline()) {
                getController()?.currentPosition ?: getPlaybackPositionMs()
            } else {
                getPlaybackPositionMs()
            }
        val wasPlaying = isPlayWhenReadyIntent()
        setShuffleEnabled(false)
        if (!restored.isNullOrEmpty()) {
            val index =
                restored
                    .indexOfFirst { it.queueEntryId == currentSlot }
                    .takeIf { it >= 0 } ?: 0
            applyQueueReorder(restored, index, position, wasPlaying)
        }
    }

    fun syncShuffleToPlayer() {
        if (hasMaterializedTimeline()) {
            getController()?.shuffleModeEnabled = isShuffle()
        }
    }

    fun setRepeatMode(
        mode: RepeatMode,
        syncPlayer: Boolean = true,
    ) {
        onSetRepeatModeState(mode)
        if (syncPlayer) {
            applyRepeatModeToController(mode)
        }
        scope.launch { dependencies.persistRepeat(mode) }
    }

    fun applyRepeatModeToController(mode: RepeatMode) {
        getController()?.repeatMode =
            when (mode) {
                RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                RepeatMode.ALL -> Player.REPEAT_MODE_ALL
                RepeatMode.ONE -> Player.REPEAT_MODE_ONE
            }
    }

    fun repeatModeFromPlayer(value: Int): RepeatMode =
        when (value) {
            Player.REPEAT_MODE_ONE -> RepeatMode.ONE
            Player.REPEAT_MODE_ALL -> RepeatMode.ALL
            else -> RepeatMode.OFF
        }

    fun resolveLaunchModes(
        startShuffled: Boolean,
        applyManualModes: Boolean,
        fromRadio: Boolean,
    ): ResolvedLaunchModes {
        val isManual = !fromRadio && (applyManualModes || startShuffled)
        val (shuffleAfterManual, repeatAfterManual) =
            if (isManual) {
                PlaybackModeClear.afterManualPlay(
                    isShuffle(),
                    getRepeatMode(),
                    dependencies.playbackSettings.value,
                )
            } else {
                isShuffle() to getRepeatMode()
            }
        val willShuffle =
            when {
                fromRadio -> false
                startShuffled -> true
                applyManualModes -> shuffleAfterManual
                else -> isShuffle()
            }
        val nextRepeat =
            when {
                fromRadio -> PlaybackModeClear.afterRadioStart(getRepeatMode()).second
                isManual -> repeatAfterManual
                else -> getRepeatMode()
            }
        return ResolvedLaunchModes(willShuffle = willShuffle, nextRepeat = nextRepeat)
    }

    fun applyLaunchModes(
        resolved: ResolvedLaunchModes,
        deferPlayerSync: Boolean = false,
    ) {
        if (deferPlayerSync) {
            onSetShuffleState(resolved.willShuffle)
            onSetRepeatModeState(resolved.nextRepeat)
            scope.launch { dependencies.persistShuffle(resolved.willShuffle) }
            scope.launch { dependencies.persistRepeat(resolved.nextRepeat) }
            onSetPendingExternalPlaybackModes(resolved.willShuffle to resolved.nextRepeat)
        } else {
            setShuffleEnabled(resolved.willShuffle)
            if (resolved.nextRepeat != getRepeatMode()) {
                setRepeatMode(resolved.nextRepeat)
            }
        }
    }

    fun applyManualPlayModes(deferPlayerSync: Boolean = false) {
        val resolved =
            resolveLaunchModes(
                startShuffled = false,
                applyManualModes = true,
                fromRadio = false,
            )
        applyLaunchModes(resolved, deferPlayerSync)
    }

    fun applySkipModes() {
        val (shuffle, repeat) =
            PlaybackModeClear.afterSkip(
                isShuffle(),
                getRepeatMode(),
                dependencies.playbackSettings.value,
            )
        if (shuffle != isShuffle()) {
            setShuffleEnabled(shuffle)
        }
        if (repeat != getRepeatMode()) setRepeatMode(repeat)
    }

    fun skipToNext(onSkipToIndex: (Int) -> Unit) {
        applySkipModes()
        val q = getQueue()
        val currentIndex = currentQueueIndex()
        val isLastInQueue = q.isNotEmpty() && currentIndex >= q.lastIndex
        if (isLastInQueue && getRepeatMode() != RepeatMode.ALL && getRepeatMode() != RepeatMode.ONE) {
            onStartAutoRadioOnQueueEnd()
            return
        }
        val player = getController()
        if (player != null) {
            if (player.repeatMode == Player.REPEAT_MODE_ONE && q.isNotEmpty()) {
                val nextGlobal = (currentIndex + 1) % q.size
                val mapped = toPlayerIndex(nextGlobal)
                if (mapped in 0 until player.mediaItemCount) {
                    player.seekTo(mapped, 0L)
                } else {
                    onSkipToIndex(nextGlobal)
                }
            } else if (hasPartialWindow() && q.isNotEmpty()) {
                val nextGlobal =
                    if (isLastInQueue && getRepeatMode() == RepeatMode.ALL) {
                        0
                    } else {
                        (currentIndex + 1).coerceAtMost(q.lastIndex)
                    }
                val mapped = toPlayerIndex(nextGlobal)
                if (mapped in 0 until player.mediaItemCount) {
                    player.seekTo(mapped, 0L)
                } else {
                    onSkipToIndex(nextGlobal)
                }
            } else {
                player.seekToNextMediaItem()
            }
        } else {
            val q = getQueue()
            if (q.isEmpty()) return
            val nextIndex =
                if (getRepeatMode() == RepeatMode.ALL || getRepeatMode() == RepeatMode.ONE) {
                    (getLastMediaItemIndex() + 1) % q.size
                } else {
                    (getLastMediaItemIndex() + 1).coerceAtMost(q.lastIndex)
                }
            onSkipToIndex(nextIndex)
        }
    }

    fun skipToPrevious(onSkipToIndex: (Int) -> Unit) {
        val player = getController()
        if (player != null && player.currentPosition > 3000L) {
            player.seekTo(0L)
            return
        }
        if (player == null && getPlaybackPositionMs() > 3000L) {
            onSkipToIndex(getLastMediaItemIndex().coerceAtLeast(0))
            return
        }
        applySkipModes()
        if (player != null) {
            val q = getQueue()
            val currentIndex = currentQueueIndex().coerceAtLeast(0)
            if (player.repeatMode == Player.REPEAT_MODE_ONE && q.isNotEmpty()) {
                val prevGlobal = if (currentIndex > 0) currentIndex - 1 else q.lastIndex
                val mapped = toPlayerIndex(prevGlobal)
                if (mapped in 0 until player.mediaItemCount) {
                    player.seekTo(mapped, 0L)
                } else {
                    onSkipToIndex(prevGlobal)
                }
            } else if (hasPartialWindow() && q.isNotEmpty()) {
                val prevGlobal =
                    when {
                        currentIndex > 0 -> currentIndex - 1
                        q.size > 1 && getRepeatMode() != RepeatMode.OFF -> q.lastIndex
                        else -> -1
                    }
                if (prevGlobal >= 0) {
                    val mapped = toPlayerIndex(prevGlobal)
                    if (mapped in 0 until player.mediaItemCount) {
                        player.seekTo(mapped, 0L)
                    } else {
                        onSkipToIndex(prevGlobal)
                    }
                } else {
                    player.seekTo(0L)
                }
            } else {
                when {
                    player.hasPreviousMediaItem() -> {
                        player.seekToPreviousMediaItem()
                    }

                    player.mediaItemCount > 1 && getRepeatMode() != RepeatMode.OFF -> {
                        player.seekTo(player.mediaItemCount - 1, 0L)
                    }

                    else -> {
                        player.seekTo(0L)
                    }
                }
            }
        } else {
            val q = getQueue()
            if (q.isEmpty()) return
            val prevIndex =
                if (getRepeatMode() == RepeatMode.ALL || getRepeatMode() == RepeatMode.ONE) {
                    if (getLastMediaItemIndex() > 0) getLastMediaItemIndex() - 1 else q.lastIndex
                } else {
                    (getLastMediaItemIndex() - 1).coerceAtLeast(0)
                }
            onSkipToIndex(prevIndex)
        }
    }

    fun restorePlaybackModes(
        hasLiveSession: Boolean,
        liveRepeat: RepeatMode,
        liveShuffle: Boolean = dependencies.playbackSettings.value.lastShuffleEnabled,
    ) {
        if (!dependencies.playbackSettingsReady.value) return
        val settings = dependencies.playbackSettings.value
        val resolved = PlaybackModeRestore.resolve(settings, hasLiveSession, liveRepeat, liveShuffle)
        onSetShuffleState(resolved.shuffle)
        onSetRepeatModeState(resolved.repeat)
        if (resolved.applyRepeatToPlayer) applyRepeatModeToController(resolved.repeat)
        syncShuffleToPlayer()
    }

    fun shouldReshuffleOnWrap(
        reason: Int,
        lastIndex: Int,
        newIndex: Int,
        queueSize: Int,
    ): Boolean =
        isShuffle() &&
            getRepeatMode() == RepeatMode.ALL &&
            (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) &&
            lastIndex == queueSize - 1 &&
            newIndex == 0 &&
            queueSize > 1

    fun applyRadioStartModes() {
        val (shuffle, repeat) =
            PlaybackModeClear.afterRadioStart(
                getRepeatMode(),
            )
        if (shuffle != isShuffle()) {
            setShuffleEnabled(shuffle)
            syncShuffleToPlayer()
        }
        preShuffleOrder = null
        if (repeat != getRepeatMode()) setRepeatMode(repeat)
    }

    fun applyResolvedModes(
        shuffle: Boolean,
        repeat: RepeatMode,
    ) {
        if (shuffle != isShuffle()) {
            if (shuffle) setShuffleEnabled(true) else disableShuffleRestoringOrder()
        }
        if (repeat != getRepeatMode()) setRepeatMode(repeat)
    }
}
