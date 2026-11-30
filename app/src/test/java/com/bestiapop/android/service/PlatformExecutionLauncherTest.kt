package com.bestiapop.android.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformExecutionLauncherTest {
    private enum class TestBackend {
        PRIMARY,
    }

    @Test
    fun multiWaiterTimeoutOnPending_resetsStateToIdleAfterLastWaiterLeaves() =
        runBlocking {
            val launcher =
                PlatformExecutionLauncher(
                    backends = TestBackend.entries,
                    startTimeoutMs = 60L,
                    stopWaitTimeoutMs = 60L,
                )
            var startCount = 0

            val results =
                (1..2)
                    .map {
                        async(Dispatchers.Default) {
                            runCatching {
                                launcher.acquire(
                                    backend = TestBackend.PRIMARY,
                                    deferredMessage = "deferred",
                                ) {
                                    startCount++
                                }
                            }
                        }
                    }.awaitAll()

            assertEquals(2, results.size)
            assertTrue(results.all { it.isFailure })
            assertEquals(1, startCount)

            // Subsequent acquire must be able to start a fresh backend cleanly instead of sticking on Pending.
            var recoveredStarts = 0
            launcher.acquire(
                backend = TestBackend.PRIMARY,
                deferredMessage = "deferred",
            ) {
                recoveredStarts++
                launcher.markRunning(TestBackend.PRIMARY, true)
            }
            assertEquals(1, recoveredStarts)
            launcher.release(TestBackend.PRIMARY)
            launcher.settleBackend(TestBackend.PRIMARY)
        }

    @Test
    fun identifyLauncher_settleBackendWaitsForFinishBeforeReturningToIdle() =
        runBlocking {
            val backend = IdentifyExecutionBackend.USER_INITIATED_JOB
            IdentifyExecutionLauncher.markRunning(backend, true)
            var finished = false
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val job =
                async(Dispatchers.Default) {
                    IdentifyExecutionLauncher.settleBackend(backend) {
                        started.complete(Unit)
                        runBlocking { release.await() }
                        finished = true
                    }
                }
            started.await()
            assertTrue(!finished)
            release.complete(Unit)
            job.await()
            assertTrue(finished)
            assertTrue(IdentifyExecutionLauncher.closeIfIdle(backend))
        }
}
