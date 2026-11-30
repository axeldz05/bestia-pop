package com.bestiapop.android.service

import androidx.media3.common.Player
import com.bestiapop.android.data.model.PlayableItem
import com.bestiapop.android.data.playback.PlaybackChangeHint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val INITIAL_PLAYBACK_WINDOW_SIZE = 30
private const val QUEUE_APPEND_CHUNK_SIZE = 100

internal class PlaybackTimelineSynchronizer(
    private val scope: CoroutineScope,
    private val dependencies: PlaybackRuntimeDependencies,
    private val getController: () -> PlaybackControllerFacade?,
    private val getQueue: () -> List<PlayableItem>,
    private val setQueue: (List<PlayableItem>) -> Unit,
    private val getCurrentItem: () -> PlayableItem?,
    private val setCurrentItem: (item: PlayableItem?, persistLastPlayed: Boolean, hint: PlaybackChangeHint) -> Unit,
    private val setPlaybackPositionMs: (Long) -> Unit,
    private val getLastMediaItemIndex: () -> Int,
    private val setLastMediaItemIndex: (Int) -> Unit,
    private val getPlayWhenReadyIntent: () -> Boolean,
    private val setPlayWhenReadyIntent: (Boolean) -> Unit,
    private val getPendingPlayIntentEpoch: () -> Long?,
    private val cancelPendingPlayIntent: () -> Unit,
    private val getPlaybackGeneration: () -> Long,
    private val isPlaybackGenerationCurrent: (Long) -> Boolean,
    private val ensureRemoteReadyAt: (index: Int, startPlaying: Boolean) -> Unit,
    private val prefetchAround: (index: Int) -> Unit,
    private val syncShuffleToPlayer: () -> Unit,
    private val updateTickerLifecycle: () -> Unit,
    private val invalidatePlaybackWork: (clearRejectedEntries: Boolean) -> Unit,
    private val clearDiscoverPlaybackOrigin: () -> Unit,
    private val persistPlaybackSession: (force: Boolean) -> Unit,
    private val applyPendingExternalPlaybackModes: () -> Unit,
    private val restartAsyncPlaybackWork: () -> Unit,
    private val setLiveSessionHydrated: (Boolean) -> Unit,
) {
    var timelineMaterialized = false
    var suppressPlaylistMutationCallbacks = false

    private var materializedStart = 0
    private var materializedEnd = 0
    private var queueAppendJob: Job? = null

    val isQueueAppendActive: Boolean
        get() = queueAppendJob?.isActive == true

    fun cancelQueueAppend() {
        queueAppendJob?.cancel()
        queueAppendJob = null
    }

    fun resetWindowBounds(fullSize: Int = 0) {
        materializedStart = 0
        materializedEnd = fullSize.coerceAtLeast(0)
    }

    fun hasPartialWindow(queueSize: Int = getQueue().size): Boolean {
        val player = getController() ?: return false
        return timelineMaterialized &&
            player.mediaItemCount in 1 until queueSize &&
            (materializedStart > 0 || materializedEnd < queueSize)
    }

    fun toPlayerIndex(queueIndex: Int): Int {
        if (!hasMaterializedTimeline()) return -1
        val queue = getQueue()
        if (queueIndex !in queue.indices) return -1
        val player = getController() ?: return -1
        if (player.mediaItemCount == queue.size && materializedStart == 0) {
            return queueIndex
        }
        if (queueIndex in materializedStart until materializedEnd) {
            val playerIndex = queueIndex - materializedStart
            return playerIndex.takeIf { it in 0 until player.mediaItemCount } ?: -1
        }
        return -1
    }

    fun toQueueIndex(playerIndex: Int): Int {
        if (!hasMaterializedTimeline()) return -1
        val queue = getQueue()
        if (queue.isEmpty() || playerIndex < 0) return -1
        val player = getController() ?: return -1
        if (player.mediaItemCount == queue.size && materializedStart == 0) {
            return playerIndex.takeIf { it in queue.indices } ?: -1
        }
        val queueIndex = materializedStart + playerIndex
        return queueIndex.takeIf { it in queue.indices } ?: -1
    }

    fun hasMaterializedTimeline(): Boolean = timelineMaterialized && (getController()?.mediaItemCount ?: 0) > 0

    fun mutateMaterializedTimeline(
        syncShuffle: Boolean = true,
        mutation: (PlaybackControllerFacade) -> Unit,
    ) {
        val player = getController() ?: return
        if (!hasMaterializedTimeline()) return
        suppressPlaylistMutationCallbacks = true
        try {
            mutation(player)
        } finally {
            suppressPlaylistMutationCallbacks = false
        }
        if (syncShuffle) {
            syncShuffleToPlayer()
        }
    }

    fun appendBatchToTimeline(
        previousQueueSize: Int,
        additions: List<PlayableItem>,
    ) {
        if (additions.isEmpty() || !hasMaterializedTimeline()) return
        if (!hasPartialWindow(previousQueueSize) || materializedEnd == previousQueueSize) {
            mutateMaterializedTimeline(syncShuffle = true) { it.addMediaItems(additions) }
            materializedEnd += additions.size
        } else {
            scheduleRemainingWindowAppend()
        }
    }

    fun insertBatchToTimeline(
        insertAt: Int,
        additions: List<PlayableItem>,
    ) {
        if (additions.isEmpty() || !hasMaterializedTimeline()) return
        val player = getController() ?: return
        if (player.mediaItemCount == getQueue().size - additions.size && materializedStart == 0) {
            mutateMaterializedTimeline(syncShuffle = true) { it.addMediaItems(insertAt, additions) }
            materializedEnd += additions.size
            return
        }
        when {
            insertAt < materializedStart -> {
                materializedStart += additions.size
                materializedEnd += additions.size
                scheduleRemainingWindowAppend()
            }

            insertAt in materializedStart..materializedEnd -> {
                val playerInsert = (insertAt - materializedStart).coerceIn(0, player.mediaItemCount)
                mutateMaterializedTimeline(syncShuffle = true) { it.addMediaItems(playerInsert, additions) }
                materializedEnd += additions.size
                if (hasPartialWindow()) scheduleRemainingWindowAppend()
            }

            else -> {
                scheduleRemainingWindowAppend()
            }
        }
    }

    fun removeItemFromTimeline(
        globalIndex: Int,
        previousQueueSize: Int,
    ) {
        if (!hasMaterializedTimeline()) return
        val player = getController() ?: return
        if (player.mediaItemCount == previousQueueSize && materializedStart == 0) {
            mutateMaterializedTimeline(syncShuffle = true) { it.removeMediaItem(globalIndex) }
            materializedEnd = (materializedEnd - 1).coerceAtLeast(0)
            return
        }
        when {
            globalIndex < materializedStart -> {
                materializedStart = (materializedStart - 1).coerceAtLeast(0)
                materializedEnd = (materializedEnd - 1).coerceAtLeast(materializedStart)
            }

            globalIndex in materializedStart until materializedEnd -> {
                val playerIndex = globalIndex - materializedStart
                if (playerIndex in 0 until player.mediaItemCount) {
                    mutateMaterializedTimeline(syncShuffle = true) { it.removeMediaItem(playerIndex) }
                }
                materializedEnd = (materializedEnd - 1).coerceAtLeast(materializedStart)
            }
        }
        if (hasPartialWindow()) scheduleRemainingWindowAppend()
    }

    fun moveItemInTimeline(
        fromIndex: Int,
        toIndex: Int,
        focusIndex: Int,
    ) {
        if (!hasMaterializedTimeline()) return
        val player = getController() ?: return
        val queueSize = getQueue().size
        if (player.mediaItemCount == queueSize && materializedStart == 0) {
            mutateMaterializedTimeline(syncShuffle = true) { it.moveMediaItem(fromIndex, toIndex) }
            return
        }
        if (fromIndex in materializedStart until materializedEnd &&
            toIndex in materializedStart until materializedEnd
        ) {
            val fromPlayer = fromIndex - materializedStart
            val toPlayer = toIndex - materializedStart
            if (fromPlayer in 0 until player.mediaItemCount && toPlayer in 0 until player.mediaItemCount) {
                mutateMaterializedTimeline(syncShuffle = true) { it.moveMediaItem(fromPlayer, toPlayer) }
                return
            }
        }
        val position = player.currentPosition.coerceAtLeast(0L)
        reloadPlayerTimeline(
            items = getQueue(),
            startIndex = focusIndex,
            startPositionMs = position,
            startPlaying = getPlayWhenReadyIntent(),
        )
    }

    fun syncChangedTimelineItems(
        oldQueue: List<PlayableItem>,
        newQueue: List<PlayableItem>,
    ) {
        val player = getController()
        val currentPlayerIndex = player?.currentMediaItemIndex ?: -1
        val currentQueueEntryId = getCurrentItem()?.queueEntryId
        mutateMaterializedTimeline(syncShuffle = false) { p ->
            val playerItems = p.items()
            val playerIndexByEntryId = playerItems.mapIndexed { idx, it -> it.queueEntryId to idx }.toMap()
            newQueue.forEachIndexed { index, item ->
                val oldItem = oldQueue.getOrNull(index)
                if (item !== oldItem && hasVisibleTimelineChange(oldItem, item)) {
                    val targetIndex = playerIndexByEntryId[item.queueEntryId]
                    if (targetIndex != null && targetIndex in 0 until p.mediaItemCount) {
                        val isRemoteToLocalUpgrade = oldItem is PlayableItem.Remote && item is PlayableItem.Local
                        val isCurrent =
                            (targetIndex == currentPlayerIndex) ||
                                (currentQueueEntryId != null && item.queueEntryId == currentQueueEntryId)
                        if (isCurrent && isRemoteToLocalUpgrade) {
                            val wasPlaying = p.isPlaying || getPlayWhenReadyIntent()
                            val resumePositionMs = p.currentPosition.coerceAtLeast(0L)
                            setPlaybackPositionMs(resumePositionMs)
                            p.replaceMediaItem(targetIndex, item)
                            if (targetIndex == p.currentMediaItemIndex) {
                                p.seekTo(targetIndex, resumePositionMs)
                                p.prepare()
                                if (wasPlaying) p.play()
                            }
                        } else {
                            p.replaceMediaItem(targetIndex, item)
                        }
                    }
                }
            }
        }
    }

    private fun hasVisibleTimelineChange(
        oldItem: PlayableItem?,
        newItem: PlayableItem,
    ): Boolean {
        if (oldItem == null) return true
        if (oldItem::class != newItem::class) return true
        return when {
            oldItem is PlayableItem.Local && newItem is PlayableItem.Local -> {
                oldItem.song.uriString != newItem.song.uriString ||
                    oldItem.title != newItem.title ||
                    oldItem.artist != newItem.artist ||
                    oldItem.song.album != newItem.song.album ||
                    oldItem.artworkUri != newItem.artworkUri ||
                    oldItem.durationMs != newItem.durationMs ||
                    oldItem.song.trackNumber != newItem.song.trackNumber
            }

            oldItem is PlayableItem.Remote && newItem is PlayableItem.Remote -> {
                oldItem.resolved?.audioUrl != newItem.resolved?.audioUrl ||
                    oldItem.resolved?.userAgent != newItem.resolved?.userAgent ||
                    oldItem.identity != newItem.identity
            }

            else -> {
                true
            }
        }
    }

    fun rebuildPlayerQueueAroundCurrent(newOrder: List<PlayableItem>): Boolean {
        val player = getController() ?: return false
        if (!hasMaterializedTimeline() || newOrder.isEmpty()) return false
        val current = getCurrentItem() ?: return false
        val playIndex =
            newOrder
                .indexOfFirst { it.queueEntryId == current.queueEntryId }
                .takeIf { it >= 0 } ?: return false
        val playerIndex = player.currentMediaItemIndex
        if (playerIndex !in 0 until player.mediaItemCount) return false
        cancelQueueAppend()
        suppressPlaylistMutationCallbacks = true
        try {
            if (playerIndex + 1 < player.mediaItemCount) {
                player.removeMediaItems(playerIndex + 1, player.mediaItemCount)
            }
            if (playerIndex > 0) player.removeMediaItems(0, playerIndex)
            if (playIndex > 0) player.addMediaItems(0, newOrder.subList(0, playIndex))
            if (playIndex < newOrder.lastIndex) {
                player.addMediaItems(newOrder.subList(playIndex + 1, newOrder.size))
            }
            resetWindowBounds(newOrder.size)
            setLastMediaItemIndex(playIndex)
        } finally {
            suppressPlaylistMutationCallbacks = false
        }
        syncShuffleToPlayer()
        return true
    }

    fun applyQueueReorder(
        newOrder: List<PlayableItem>,
        focusIndex: Int,
        positionMs: Long,
        startPlaying: Boolean,
    ) {
        setQueue(newOrder)
        setLastMediaItemIndex(focusIndex)
        setCurrentItem(newOrder[focusIndex], false, PlaybackChangeHint.METADATA_UPDATE)
        setPlaybackPositionMs(positionMs)
        if (!hasMaterializedTimeline()) return
        if (!rebuildPlayerQueueAroundCurrent(newOrder)) {
            reloadPlayerTimeline(newOrder, focusIndex, positionMs, startPlaying)
        }
    }

    fun reloadPlayerTimeline(
        items: List<PlayableItem>,
        startIndex: Int,
        startPositionMs: Long,
        startPlaying: Boolean,
        newPlayback: Boolean = false,
    ) {
        val player = getController() ?: return
        if (items.isEmpty()) return
        val validIndex = startIndex.coerceIn(items.indices)
        setPlayWhenReadyIntent(startPlaying)
        if (!startPlaying || (newPlayback && player.isPlaying)) player.pause()

        cancelQueueAppend()

        val useWindow = items.size > INITIAL_PLAYBACK_WINDOW_SIZE
        val windowStart = if (useWindow) (validIndex - 10).coerceAtLeast(0) else 0
        val windowEnd =
            if (useWindow) (windowStart + INITIAL_PLAYBACK_WINDOW_SIZE).coerceAtMost(items.size) else items.size
        val initialItems = if (useWindow) items.subList(windowStart, windowEnd) else items
        val initialIndex = validIndex - windowStart

        materializedStart = windowStart
        materializedEnd = windowEnd

        suppressPlaylistMutationCallbacks = true
        try {
            player.setMediaItems(
                initialItems,
                initialIndex,
                startPositionMs.coerceAtLeast(0L),
            )
        } finally {
            suppressPlaylistMutationCallbacks = false
        }
        timelineMaterialized = true
        setLastMediaItemIndex(validIndex)
        val remote = items[validIndex] as? PlayableItem.Remote
        if (remote != null && dependencies.streamAccess.needsResolve(remote)) {
            if (startPlaying) ensureRemoteReadyAt(validIndex, true)
        } else {
            player.prepare()
            if (startPlaying) prefetchAround(validIndex)
        }
        if (startPlaying) {
            player.play()
        }
        syncShuffleToPlayer()
        updateTickerLifecycle()

        if (useWindow) {
            scheduleRemainingWindowAppend()
        }
    }

    private fun scheduleRemainingWindowAppend() {
        queueAppendJob?.cancel()
        val generation = getPlaybackGeneration()
        queueAppendJob =
            scope.launch(Dispatchers.Default) {
                var addedAny = false
                while (isActive && isPlaybackGenerationCurrent(generation)) {
                    val tailBatch =
                        withContext(scope.coroutineContext) {
                            val live = getQueue()
                            if (!hasMaterializedTimeline() || !isPlaybackGenerationCurrent(generation)) {
                                null
                            } else if (materializedEnd < live.size) {
                                val expectedEnd = materializedEnd
                                val end = (expectedEnd + QUEUE_APPEND_CHUNK_SIZE).coerceAtMost(live.size)
                                expectedEnd to live.subList(expectedEnd, end).toList()
                            } else {
                                null
                            }
                        }
                    if (tailBatch != null) {
                        delay(40L)
                        withContext(scope.coroutineContext) {
                            if (hasMaterializedTimeline() &&
                                isPlaybackGenerationCurrent(generation) &&
                                tailBatch.first == materializedEnd
                            ) {
                                mutateMaterializedTimeline(syncShuffle = false) { it.addMediaItems(tailBatch.second) }
                                materializedEnd += tailBatch.second.size
                                addedAny = true
                            }
                        }
                        continue
                    }

                    val headBatch =
                        withContext(scope.coroutineContext) {
                            val live = getQueue()
                            if (!hasMaterializedTimeline() || !isPlaybackGenerationCurrent(generation)) {
                                null
                            } else if (materializedStart > 0 && materializedStart <= live.size) {
                                val expectedStart = materializedStart
                                val start = (expectedStart - QUEUE_APPEND_CHUNK_SIZE).coerceAtLeast(0)
                                expectedStart to live.subList(start, expectedStart).toList()
                            } else {
                                null
                            }
                        }
                    if (headBatch != null) {
                        delay(40L)
                        withContext(scope.coroutineContext) {
                            if (hasMaterializedTimeline() &&
                                isPlaybackGenerationCurrent(generation) &&
                                headBatch.first == materializedStart
                            ) {
                                mutateMaterializedTimeline(syncShuffle = false) { it.addMediaItems(0, headBatch.second) }
                                materializedStart -= headBatch.second.size
                                addedAny = true
                            }
                        }
                        continue
                    }

                    break
                }
                if (addedAny && isActive && isPlaybackGenerationCurrent(generation)) {
                    withContext(scope.coroutineContext) {
                        if (hasMaterializedTimeline() && isPlaybackGenerationCurrent(generation)) {
                            syncShuffleToPlayer()
                        }
                    }
                }
            }
    }

    fun reconcileTimelineFromController() {
        if (suppressPlaylistMutationCallbacks || queueAppendJob?.isActive == true) return
        val player = getController() ?: return
        val itemCount = player.mediaItemCount
        if (itemCount <= 0) {
            if (getPlayWhenReadyIntent() || getPendingPlayIntentEpoch() != null || timelineMaterialized) return
            val changed = getQueue().isNotEmpty()
            if (changed) invalidatePlaybackWork(false)
            setQueue(emptyList())
            setLastMediaItemIndex(-1)
            timelineMaterialized = false
            resetWindowBounds(0)
            setPlayWhenReadyIntent(false)
            cancelPendingPlayIntent()
            setPlaybackPositionMs(0L)
            setCurrentItem(null, false, PlaybackChangeHint.METADATA_UPDATE)
            if (changed) {
                clearDiscoverPlaybackOrigin()
                persistPlaybackSession(true)
            }
            return
        }
        val rebuilt = player.items()
        if (rebuilt.size != itemCount || rebuilt.isEmpty()) return
        val oldQueue = getQueue()
        val oldQueueEntryIds = oldQueue.map { it.queueEntryId }
        val newQueueEntryIds = rebuilt.map { it.queueEntryId }

        val firstIndexInOld =
            if (oldQueue.size > INITIAL_PLAYBACK_WINDOW_SIZE &&
                newQueueEntryIds.size < oldQueueEntryIds.size &&
                newQueueEntryIds.isNotEmpty()
            ) {
                oldQueueEntryIds.indexOf(newQueueEntryIds.first()).takeIf { idx ->
                    idx >= 0 &&
                        idx + newQueueEntryIds.size <= oldQueueEntryIds.size &&
                        oldQueueEntryIds.subList(idx, idx + newQueueEntryIds.size) == newQueueEntryIds
                }
            } else {
                null
            }
        val isWindowOfOldQueue = firstIndexInOld != null
        val structureChanged = !isWindowOfOldQueue && oldQueueEntryIds != newQueueEntryIds
        if (structureChanged) invalidatePlaybackWork(false)

        val index = player.currentMediaItemIndex.coerceIn(rebuilt.indices)
        val targetQueueEntryId = rebuilt[index].queueEntryId

        val liveQueue =
            if (isWindowOfOldQueue) {
                oldQueue
            } else if (structureChanged) {
                rebuilt.map { rebuiltItem ->
                    oldQueue.firstOrNull { it.queueEntryId == rebuiltItem.queueEntryId } ?: rebuiltItem
                }
            } else {
                oldQueue
            }

        if (isWindowOfOldQueue) {
            materializedStart = firstIndexInOld!!
            materializedEnd = firstIndexInOld + newQueueEntryIds.size
        } else {
            resetWindowBounds(liveQueue.size)
        }

        val liveCurrentItem = liveQueue.firstOrNull { it.queueEntryId == targetQueueEntryId } ?: rebuilt[index]
        val occurrenceChanged = getCurrentItem()?.queueEntryId != liveCurrentItem.queueEntryId

        setQueue(liveQueue)
        timelineMaterialized = true
        setLiveSessionHydrated(true)
        setLastMediaItemIndex(
            liveQueue
                .indexOfFirst { it.queueEntryId == targetQueueEntryId }
                .takeIf { it >= 0 } ?: index,
        )
        setPlaybackPositionMs(player.currentPosition.coerceAtLeast(0L))
        setCurrentItem(
            liveCurrentItem,
            occurrenceChanged,
            if (occurrenceChanged) {
                PlaybackChangeHint.NEW_PLAYBACK
            } else {
                PlaybackChangeHint.METADATA_UPDATE
            },
        )
        applyPendingExternalPlaybackModes()
        if (structureChanged) {
            persistPlaybackSession(true)
            restartAsyncPlaybackWork()
        }
    }
}
