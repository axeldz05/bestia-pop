package com.bestiapop.android.service

import com.bestiapop.android.data.model.ActiveDownload
import com.bestiapop.android.data.model.ActiveDownloadSource
import com.bestiapop.android.data.model.CandidateDownloadState
import com.bestiapop.android.data.model.DownloadMessages
import com.bestiapop.android.data.model.DownloadPhase
import com.bestiapop.android.data.model.DownloadPlaylistDestination
import com.bestiapop.android.data.model.OnlineCatalogTrack
import com.bestiapop.android.data.model.Song
import com.bestiapop.android.data.model.TrackIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ProcessDownloadRuntimeTest {
    @Test
    fun submittedTransfer_survivesWaitingCallerCancellation() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fixture =
                fixture(
                    download = { track, _, progress ->
                        progress(DownloadPhase.Downloading(track.title))
                        entered.complete(Unit)
                        release.await()
                        Result.success(song(track, 41L))
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val caller =
                    launch {
                        fixture.runtime.submit(request("one")).await()
                    }
                withTimeout(TIMEOUT_MS) { entered.await() }

                caller.cancel()
                caller.join()
                release.complete(Unit)
                withTimeout(TIMEOUT_MS) { fixture.runtime.awaitIdle() }

                val row =
                    fixture.coordinator.downloads.value
                        .single()
                assertEquals(CandidateDownloadState.SUCCESS, row.state)
                assertEquals(41L, row.resultSongId)
            } finally {
                release.complete(Unit)
                fixture.close()
            }
        }

    @Test
    fun transferWaitsForPlatformExecutionLease() =
        runBlocking {
            val leaseRequested = CompletableDeferred<Unit>()
            val releaseLease = CompletableDeferred<Unit>()
            val transfers = AtomicInteger(0)
            val leaseReleases = AtomicInteger(0)
            val fixture =
                fixture(
                    acquireExecutionLease = {
                        leaseRequested.complete(Unit)
                        releaseLease.await()
                        AutoCloseable { leaseReleases.incrementAndGet() }
                    },
                    download = { track, _, _ ->
                        transfers.incrementAndGet()
                        Result.success(song(track, 43L))
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val result = fixture.runtime.submit(request("lease"))
                withTimeout(TIMEOUT_MS) { leaseRequested.await() }
                assertEquals(0, transfers.get())

                releaseLease.complete(Unit)
                assertTrue(withTimeout(TIMEOUT_MS) { result.await() }.isSuccess)
                assertEquals(1, transfers.get())
                assertEquals(1, leaseReleases.get())
            } finally {
                releaseLease.complete(Unit)
                fixture.close()
            }
        }

    @Test
    fun durableRegistrationFailure_preventsTransferStart() =
        runBlocking {
            val leases = AtomicInteger(0)
            val transfers = AtomicInteger(0)
            val fixture =
                fixture(
                    failPersistence = true,
                    acquireExecutionLease = {
                        leases.incrementAndGet()
                        AutoCloseable {}
                    },
                    download = { track, _, _ ->
                        transfers.incrementAndGet()
                        Result.success(song(track, 44L))
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()

                val result = fixture.runtime.submit(request("persist-failure")).await()

                assertTrue(result.isFailure)
                assertEquals(0, leases.get())
                assertEquals(0, transfers.get())
                assertEquals(
                    CandidateDownloadState.ERROR,
                    fixture.coordinator.downloads.value
                        .single()
                        .state,
                )
            } finally {
                fixture.close()
            }
        }

    @Test
    fun resumeInterrupted_skipsHardErrorsAndConflicts() =
        runBlocking {
            val interrupted =
                row(
                    id = "interrupted",
                    state = CandidateDownloadState.ERROR,
                    interrupted = true,
                    error = DownloadMessages.interrupted,
                )
            val hardError =
                row(
                    id = "hard-error",
                    state = CandidateDownloadState.ERROR,
                    interrupted = false,
                    error = "HTTP 500",
                )
            val conflict = row(id = "conflict", state = CandidateDownloadState.IDLE)
            val executions = AtomicInteger(0)
            val fixture =
                fixture(
                    initial = listOf(interrupted, hardError, conflict),
                    download = { track, _, _ ->
                        executions.incrementAndGet()
                        Result.success(song(track, 50L))
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()

                fixture.runtime.resumeInterrupted().join()

                val rows =
                    fixture.coordinator.downloads.value
                        .associateBy(ActiveDownload::id)
                assertEquals(1, executions.get())
                assertEquals(CandidateDownloadState.SUCCESS, rows.getValue("interrupted").state)
                assertEquals(CandidateDownloadState.ERROR, rows.getValue("hard-error").state)
                assertEquals(CandidateDownloadState.IDLE, rows.getValue("conflict").state)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun concurrentForegroundResumes_doNotDuplicateInterruptedTransfer() =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val executions = AtomicInteger(0)
            val fixture =
                fixture(
                    initial =
                        listOf(
                            row(
                                id = "interrupted",
                                state = CandidateDownloadState.ERROR,
                                interrupted = true,
                                error = DownloadMessages.interrupted,
                            ),
                        ),
                    download = { track, _, _ ->
                        executions.incrementAndGet()
                        entered.complete(Unit)
                        release.await()
                        Result.success(song(track, 51L))
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()

                val first = fixture.runtime.resumeInterrupted()
                withTimeout(TIMEOUT_MS) { entered.await() }
                val second = fixture.runtime.resumeInterrupted()
                release.complete(Unit)
                withTimeout(TIMEOUT_MS) {
                    first.join()
                    second.join()
                }

                assertEquals(1, executions.get())
                assertEquals(
                    CandidateDownloadState.SUCCESS,
                    fixture.coordinator.downloads.value
                        .single()
                        .state,
                )
            } finally {
                release.complete(Unit)
                fixture.close()
            }
        }

    @Test
    fun resumeAllErrors_retriesEveryErrorThroughSharedPermit() =
        runBlocking {
            val executions = AtomicInteger(0)
            val fixture =
                fixture(
                    initial =
                        listOf(
                            row("interrupted", CandidateDownloadState.ERROR, interrupted = true),
                            row("hard-error", CandidateDownloadState.ERROR, interrupted = false),
                            row("success", CandidateDownloadState.SUCCESS),
                        ),
                    download = { track, _, _ ->
                        val id = executions.incrementAndGet().toLong()
                        Result.success(song(track, id))
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()

                fixture.runtime.resumeAllErrors().join()

                assertEquals(2, executions.get())
                assertTrue(
                    fixture.coordinator.downloads.value
                        .filter { it.id != "success" }
                        .all { it.state == CandidateDownloadState.SUCCESS },
                )
            } finally {
                fixture.close()
            }
        }

    @Test
    fun interruptedAfterCommit_reconcilesExistingSongWithoutRedownload() =
        runBlocking {
            val existingTrack = track("committed")
            val existingSong = song(existingTrack, 88L)
            val executions = AtomicInteger(0)
            val fixture =
                fixture(
                    initial =
                        listOf(
                            row(
                                id = "committed",
                                state = CandidateDownloadState.ERROR,
                                interrupted = true,
                                error = DownloadMessages.interrupted,
                            ).copy(downloadStarted = true, storageCommitted = true),
                        ),
                    findSong = { _, _ -> existingSong },
                    download = { _, _, _ ->
                        executions.incrementAndGet()
                        error("A committed transfer must not download again")
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()

                fixture.runtime.resumeInterrupted().join()

                val restored =
                    fixture.coordinator.downloads.value
                        .single()
                assertEquals(0, executions.get())
                assertEquals(CandidateDownloadState.SUCCESS, restored.state)
                assertEquals(existingSong.id, restored.resultSongId)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun meteredGate_blocksAfterRegistrationAndLeavesRetryableError() =
        runBlocking {
            val fixture =
                fixture(
                    isMetered = true,
                    allowMetered = false,
                    download = { _, _, _ -> error("network transfer must not start") },
                )
            try {
                fixture.coordinator.awaitHydrated()

                val result = fixture.runtime.submit(request("metered")).await()

                assertTrue(result.isFailure)
                val row =
                    fixture.coordinator.downloads.value
                        .single()
                assertEquals(CandidateDownloadState.ERROR, row.state)
                assertEquals(DownloadMessages.blockedOnMetered, row.errorMessage)
                assertFalse(row.interrupted)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun successIsPublishedOnlyAfterPlaylistTargetsCommit() =
        runBlocking {
            val callbackEntered = CompletableDeferred<Unit>()
            val releaseCallback = CompletableDeferred<Unit>()
            val fixture =
                fixture(
                    onPlaylistTargetCompleted = { _, _ ->
                        callbackEntered.complete(Unit)
                        releaseCallback.await()
                    },
                    download = { track, _, _ -> Result.success(song(track, 77L)) },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val lookup = track("playlist").identity
                val result =
                    fixture.runtime.submit(
                        request("playlist").copy(
                            targetPlaylistId = 12L,
                            playlistTargets = listOf(DownloadPlaylistDestination(12L, lookup)),
                        ),
                    )
                withTimeout(TIMEOUT_MS) { callbackEntered.await() }

                assertEquals(
                    CandidateDownloadState.DOWNLOADING,
                    fixture.coordinator.downloads.value
                        .single()
                        .state,
                )
                assertTrue(
                    fixture.persistence
                        .saved()
                        .single()
                        .storageCommitted,
                )

                releaseCallback.complete(Unit)
                assertTrue(withTimeout(TIMEOUT_MS) { result.await() }.isSuccess)
                assertEquals(
                    CandidateDownloadState.SUCCESS,
                    fixture.coordinator.downloads.value
                        .single()
                        .state,
                )
            } finally {
                releaseCallback.complete(Unit)
                fixture.close()
            }
        }

    @Test
    fun failedPlaylistCallback_keepsCommittedAudioResumable() =
        runBlocking {
            var failCallback = true
            var librarySong: Song? = null
            val fixture =
                fixture(
                    findSong = { _, _ -> librarySong },
                    onPlaylistTargetCompleted = { _, _ ->
                        if (failCallback) error("playlist unavailable")
                    },
                    download = { track, _, progress ->
                        progress(DownloadPhase.Completed)
                        val saved = song(track, 91L)
                        librarySong = saved
                        Result.success(saved)
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val lookup = track("callback-retry").identity
                val request =
                    request("callback-retry").copy(
                        targetPlaylistId = 15L,
                        playlistTargets = listOf(DownloadPlaylistDestination(15L, lookup)),
                    )

                val first = fixture.runtime.submit(request).await()

                assertTrue(first.isFailure)
                assertTrue(
                    fixture.coordinator.downloads.value
                        .single()
                        .interrupted,
                )

                failCallback = false
                fixture.runtime.resumeInterrupted().join()

                assertEquals(
                    CandidateDownloadState.SUCCESS,
                    fixture.coordinator.downloads.value
                        .single()
                        .state,
                )
            } finally {
                fixture.close()
            }
        }

    @Test
    fun concurrentBatchConflicts_areQueuedWithoutStrandingRows() =
        runBlocking {
            val existing = song(track("existing"), 101L)
            val fixture =
                fixture(
                    findSong = { _, _ -> existing },
                    download = { _, _, _ -> error("conflicted rows must not download") },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val requests =
                    listOf("conflict-a", "conflict-b").map { id ->
                        request(id).copy(
                            source = ActiveDownloadSource.BATCH,
                            batchId = "batch-conflicts",
                        )
                    }

                requests.map { fixture.runtime.submit(it) }.forEach {
                    assertTrue(it.await().isFailure)
                }

                val first = fixture.runtime.downloadConflict.value
                assertTrue(first?.downloadId in requests.map { it.downloadId })
                fixture.runtime.cancelConflict()
                val second = fixture.runtime.downloadConflict.value
                assertTrue(second != null && second.downloadId != first?.downloadId)
                fixture.runtime.cancelConflict()

                assertEquals(null, fixture.runtime.downloadConflict.value)
                assertTrue(
                    fixture.coordinator.downloads.value
                        .isEmpty(),
                )
            } finally {
                fixture.close()
            }
        }

    @Test
    fun streamingSongInLibrary_doesNotBlockDownloadAsDuplicate() =
        runBlocking {
            val remoteStreamSong =
                Song(
                    id = 55L,
                    uriString = "remote://catalog/abc123hash/1/trackhash",
                    title = "Song test-streaming",
                    artist = "Artist",
                    album = "Album",
                )
            val downloadedSong =
                Song(
                    id = 55L,
                    uriString = "/music/test-streaming.m4a",
                    title = "Song test-streaming",
                    artist = "Artist",
                    album = "Album",
                )
            val downloadExecuted = AtomicInteger(0)
            val fixture =
                fixture(
                    findSong = { _, _ -> remoteStreamSong },
                    download = { _, _, _ ->
                        downloadExecuted.incrementAndGet()
                        Result.success(downloadedSong)
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val result = fixture.runtime.submit(request("test-streaming")).await()
                assertTrue(result.isSuccess)
                assertEquals(1, downloadExecuted.get())
                assertEquals(null, fixture.runtime.downloadConflict.value)
                val completed =
                    fixture.coordinator.downloads.value
                        .single()
                assertEquals(CandidateDownloadState.SUCCESS, completed.state)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun dismiss_clearsPendingConflictDialogForDismissedDownload() =
        runBlocking {
            val existingLocal =
                Song(
                    id = 40L,
                    uriString = "/music/existing.m4a",
                    title = "Song c1",
                    artist = "Artist",
                    album = "Album",
                )
            val fixture =
                fixture(
                    findSong = { _, _ -> existingLocal },
                    download = { track, _, _ -> Result.success(song(track, 99L)) },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val res = fixture.runtime.submit(request("c1")).await()
                assertTrue(res.isFailure)
                assertEquals(
                    "c1",
                    fixture.runtime.downloadConflict.value
                        ?.downloadId,
                )

                fixture.runtime.dismiss("c1")

                assertEquals(null, fixture.runtime.downloadConflict.value)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun reconcileCommittedAsSuccess_resolvesByResultSongIdFirst() =
        runBlocking {
            val renamedSaved =
                Song(
                    id = 99L,
                    uriString = "/music/renamed.m4a",
                    title = "Different Title",
                    artist = "Different Artist",
                    album = "Album",
                )
            val downloadExecuted = AtomicInteger(0)
            val fixture =
                fixture(
                    initial =
                        listOf(
                            row("r1", CandidateDownloadState.ERROR, interrupted = true).copy(
                                storageCommitted = true,
                                resultSongId = 99L,
                            ),
                        ),
                    findSong = { _, _ -> null },
                    findSongById = { id -> if (id == 99L) renamedSaved else null },
                    download = { _, _, _ ->
                        downloadExecuted.incrementAndGet()
                        error("Should reconcile by resultSongId without downloading")
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()
                fixture.runtime.resumeInterrupted().join()
                val reconciled =
                    fixture.coordinator.downloads.value
                        .single()
                assertEquals(CandidateDownloadState.SUCCESS, reconciled.state)
                assertEquals(renamedSaved.id, reconciled.resultSongId)
                assertEquals(0, downloadExecuted.get())
            } finally {
                fixture.close()
            }
        }

    @Test
    fun meteredBlock_abortsBeforeAcquiringExecutionLease() =
        runBlocking {
            val leaseAcquired = AtomicInteger(0)
            val deferredScheduled = AtomicInteger(0)
            val fixture =
                fixture(
                    isMetered = true,
                    allowMetered = false,
                    acquireExecutionLease = {
                        leaseAcquired.incrementAndGet()
                        AutoCloseable {}
                    },
                    scheduleDeferredAutosave = {
                        deferredScheduled.incrementAndGet()
                    },
                    download = { _, _, _ -> error("must not download on blocked metered network") },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val res =
                    fixture.runtime
                        .submit(request("m1").copy(source = ActiveDownloadSource.SAVE_WHILE_LISTENING))
                        .await()
                assertTrue(res.isFailure)
                assertTrue(res.exceptionOrNull() is MeteredDownloadDeferredException)
                assertEquals(0, leaseAcquired.get())
                assertEquals(1, deferredScheduled.get())
                val row =
                    fixture.coordinator.downloads.value
                        .single()
                assertTrue(row.interrupted)
                assertEquals(
                    DownloadMessages.blockedOnMetered,
                    row.errorMessage,
                )
            } finally {
                fixture.close()
            }
        }

    @Test
    fun batchSaveAsPolicy_doesNotRenameNonConflictingTracks_andRespectsUncheckedBatchToggle() =
        runBlocking {
            val existingA = song(track("dup-a"), 101L)
            val recordedTitles = mutableListOf<String>()
            val fixture =
                fixture(
                    findSong = { _, title -> if (title == "Song dup-a") existingA else null },
                    download = { track, policy, _ ->
                        val effectiveTitle =
                            (policy as? com.bestiapop.android.data.model.DownloadConflictPolicy.SaveAs)?.newTitle ?: track.title
                        recordedTitles.add(effectiveTitle)
                        Result.success(song(track, 200L + recordedTitles.size).copy(title = effectiveTitle))
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()
                // Simulate initial conflict on dup-a
                val reqA = request("dup-a").copy(source = ActiveDownloadSource.BATCH, batchId = "b1")
                assertTrue(
                    fixture.runtime
                        .submit(reqA)
                        .await()
                        .isFailure,
                )
                // User checks applyToRemainingBatch = true with SaveAs
                fixture.runtime.resolveConflictSaveAs("Song dup-a (2)", applyToRemainingBatch = true)
                // Wait for dup-a to finish
                withTimeout(5000) {
                    while (fixture.coordinator.downloads.value
                            .firstOrNull { it.id == "dup-a" }
                            ?.state != CandidateDownloadState.SUCCESS
                    ) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                // Next track in same batch has NO conflict in library: must keep original title
                val reqB = request("clean-b").copy(source = ActiveDownloadSource.BATCH, batchId = "b1")
                val resB = fixture.runtime.submit(reqB).await()
                assertTrue(resB.isSuccess)
                assertEquals(listOf("Song dup-a (2)", "Song clean-b"), recordedTitles)
            } finally {
                fixture.close()
            }
        }

    @Test
    fun retryCommittedInterruptedRow_preservesResultSongIdAcrossCancelAndJoin() =
        runBlocking {
            val renamedSaved =
                Song(
                    id = 99L,
                    uriString = "/music/renamed.m4a",
                    title = "Different Title",
                    artist = "Different Artist",
                    album = "Album",
                )
            val downloadExecuted = AtomicInteger(0)
            val fixture =
                fixture(
                    initial =
                        listOf(
                            row("r2", CandidateDownloadState.ERROR, interrupted = true).copy(
                                storageCommitted = true,
                                resultSongId = 99L,
                            ),
                        ),
                    findSong = { _, _ -> null },
                    findSongById = { id -> if (id == 99L) renamedSaved else null },
                    download = { _, _, _ ->
                        downloadExecuted.incrementAndGet()
                        error("Should reconcile by preserved committedSongId")
                    },
                )
            try {
                fixture.coordinator.awaitHydrated()
                val res = fixture.runtime.retry("r2")!!.await()
                assertTrue(res.isSuccess)
                assertEquals(renamedSaved.id, res.getOrNull()?.id)
                assertEquals(0, downloadExecuted.get())
            } finally {
                fixture.close()
            }
        }

    private fun fixture(
        initial: List<ActiveDownload> = emptyList(),
        isMetered: Boolean = false,
        allowMetered: Boolean = true,
        failPersistence: Boolean = false,
        findSong: suspend (String, String) -> Song? = { _, _ -> null },
        findSongById: suspend (Long) -> Song? = { null },
        onPlaylistTargetCompleted: suspend (DownloadPlaylistDestination, Song) -> Unit = { _, _ -> },
        acquireExecutionLease: suspend (ActiveDownloadSource) -> AutoCloseable = {
            AutoCloseable {}
        },
        scheduleDeferredAutosave: () -> Unit = {},
        download: suspend (
            OnlineCatalogTrack,
            com.bestiapop.android.data.model.DownloadConflictPolicy?,
            (DownloadPhase) -> Unit,
        ) -> Result<Song>,
    ): Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val persistence = FakePersistence(initial, failPersistence)
        val coordinator =
            ProcessDownloadCoordinator(
                scope = scope,
                persistence = persistence,
                onPlaylistTargetCompleted = onPlaylistTargetCompleted,
            )
        val runtime =
            ProcessDownloadRuntime(
                scope = scope,
                processDownloads = coordinator,
                dependencies =
                    ProcessDownloadRuntime.Dependencies(
                        findSong = findSong,
                        findSongById = findSongById,
                        download = download,
                        isMetered = { isMetered },
                        downloadOnMeteredNetwork = { allowMetered },
                        acquireExecutionLease = acquireExecutionLease,
                        scheduleDeferredAutosave = scheduleDeferredAutosave,
                    ),
            )
        return Fixture(scope, coordinator, runtime, persistence)
    }

    private fun request(id: String) =
        ProcessDownloadRequest(
            downloadId = id,
            source = ActiveDownloadSource.CATALOG,
            track = track(id),
            lookupIdentity = track(id).identity,
        )

    private fun row(
        id: String,
        state: CandidateDownloadState,
        interrupted: Boolean = false,
        error: String? = if (state == CandidateDownloadState.ERROR) "error" else null,
    ) = ActiveDownload(
        id = id,
        source = ActiveDownloadSource.CATALOG,
        candidates = listOf(track(id)),
        state = state,
        errorMessage = error,
        lookupIdentity = TrackIdentity(title = "Song $id", artist = "Artist"),
        interrupted = interrupted,
        resultSongId = if (state == CandidateDownloadState.SUCCESS) 99L else null,
    )

    private fun track(id: String) =
        OnlineCatalogTrack(
            identity = TrackIdentity(title = "Song $id", artist = "Artist", album = "Album"),
            id = "video-$id",
            provider = "YouTube",
        )

    private fun song(
        track: OnlineCatalogTrack,
        id: Long,
    ) = Song(
        id = id,
        uriString = "/music/${track.id}.m4a",
        title = track.title,
        artist = track.artist,
        album = track.album,
    )

    private data class Fixture(
        val scope: CoroutineScope,
        val coordinator: ProcessDownloadCoordinator,
        val runtime: ProcessDownloadRuntime,
        val persistence: FakePersistence,
    ) {
        fun close() {
            scope.cancel()
        }
    }

    private class FakePersistence(
        initial: List<ActiveDownload>,
        private val failSaves: Boolean,
    ) : ActiveDownloadsPersistence {
        @Volatile
        private var rows = initial

        override suspend fun load(): List<ActiveDownload> = rows

        override suspend fun save(downloads: List<ActiveDownload>) {
            if (failSaves) error("persistence unavailable")
            rows = downloads
        }

        fun saved(): List<ActiveDownload> = rows
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
