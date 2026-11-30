package com.bestiapop.android.service

import android.app.job.JobInfo
import com.bestiapop.android.data.model.ActiveDownloadSource
import com.bestiapop.android.data.model.DownloadLane
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineDownloadServiceLauncherTest {
    @Test
    fun android14ExplicitDownload_usesUserInitiatedJob() {
        assertEquals(
            OnlineDownloadBackend.USER_INITIATED_JOB,
            onlineDownloadBackend(34, ActiveDownloadSource.CATALOG),
        )
    }

    @Test
    fun android13ExplicitDownload_usesForegroundService() {
        assertEquals(
            OnlineDownloadBackend.FOREGROUND_SERVICE,
            onlineDownloadBackend(33, ActiveDownloadSource.BATCH),
        )
    }

    @Test
    fun saveWhileListening_usesConstraintAwareBackgroundJob() {
        assertEquals(
            OnlineDownloadBackend.BACKGROUND_JOB,
            onlineDownloadBackend(36, ActiveDownloadSource.SAVE_WHILE_LISTENING),
        )
    }

    @Test
    fun backendOwnsItsDownloadLane() {
        assertEquals(DownloadLane.AUTOSAVE, OnlineDownloadBackend.BACKGROUND_JOB.lane)
        assertEquals(DownloadLane.EXPLICIT, OnlineDownloadBackend.USER_INITIATED_JOB.lane)
        assertEquals(DownloadLane.EXPLICIT, OnlineDownloadBackend.FOREGROUND_SERVICE.lane)
    }

    @Test
    fun leaseRelease_isIdempotent() {
        var releases = 0
        val lease =
            OnlineDownloadLease(OnlineDownloadBackend.USER_INITIATED_JOB) {
                releases++
            }

        lease.close()
        lease.close()

        assertEquals(1, releases)
    }

    @Test
    fun settleBackend_waitsForFinishBeforeReturningToIdle() =
        runBlocking {
            val backend = OnlineDownloadBackend.USER_INITIATED_JOB
            OnlineDownloadServiceLauncher.markRunning(backend, true)
            var finishedPlatform = false
            val startedFinish = CompletableDeferred<Unit>()
            val releaseFinish = CompletableDeferred<Unit>()
            val job =
                async(Dispatchers.Default) {
                    OnlineDownloadServiceLauncher.settleBackend(backend) {
                        startedFinish.complete(Unit)
                        runBlocking { releaseFinish.await() }
                        finishedPlatform = true
                    }
                }
            startedFinish.await()
            assertFalse(finishedPlatform)
            releaseFinish.complete(Unit)
            job.await()
            assertTrue(finishedPlatform)
            // After settle finishes, clean Idle allows immediate fresh begin/close
            assertTrue(OnlineDownloadServiceLauncher.closeIfIdle(backend))
        }

    @Test
    fun requiredNetworkTypeForBackend_respectsMeteredPreferenceOnBackgroundJobOnly() {
        assertEquals(
            JobInfo.NETWORK_TYPE_UNMETERED,
            OnlineDownloadServiceLauncher.requiredNetworkTypeForBackend(
                OnlineDownloadBackend.BACKGROUND_JOB,
                allowMetered = false,
            ),
        )
        assertEquals(
            JobInfo.NETWORK_TYPE_ANY,
            OnlineDownloadServiceLauncher.requiredNetworkTypeForBackend(
                OnlineDownloadBackend.BACKGROUND_JOB,
                allowMetered = true,
            ),
        )
        assertEquals(
            JobInfo.NETWORK_TYPE_ANY,
            OnlineDownloadServiceLauncher.requiredNetworkTypeForBackend(
                OnlineDownloadBackend.USER_INITIATED_JOB,
                allowMetered = false,
            ),
        )
    }
}
