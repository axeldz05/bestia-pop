package com.bestiapop.android.service

import android.app.Notification
import com.bestiapop.android.data.model.LibraryJobProgress
import com.bestiapop.android.data.util.CrashReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private const val NOTIFY_MIN_INTERVAL_MS = 350L

internal fun CoroutineScope.collectIdentifyNotifications(
    progress: StateFlow<LibraryJobProgress?>,
    helper: IdentifyNotificationHelper,
    publish: (Notification) -> Unit,
): Job =
    launch {
        var lastPublishedAtMs = 0L
        progress.collect { current ->
            val notification = helper.build(current, ongoing = true) ?: return@collect
            val nowMs = System.nanoTime() / 1_000_000L
            val isTerminal = current != null && current.total > 0 && current.done >= current.total
            if (isTerminal || lastPublishedAtMs == 0L || (nowMs - lastPublishedAtMs) >= NOTIFY_MIN_INTERVAL_MS) {
                lastPublishedAtMs = nowMs
                publish(notification)
            }
        }
    }

internal suspend fun settleIdentifyLifetime(
    runtime: ProcessIdentifyRuntime,
    backend: IdentifyExecutionBackend,
    autoResume: Boolean,
    finishPlatformService: () -> Unit = {},
) {
    try {
        runtime.settle(autoResume)
        IdentifyExecutionLauncher.settleBackend(backend, finishPlatformService)
    } finally {
        IdentifyExecutionLauncher.markStopped(backend)
    }
}

internal fun handleIdentifyJobStop(
    backend: IdentifyExecutionBackend,
    userStopped: Boolean,
    cancelUser: () -> Unit,
    interruptNow: () -> Unit,
): Boolean {
    IdentifyExecutionLauncher.markRunning(backend, false)
    if (userStopped) {
        cancelUser()
    } else {
        interruptNow()
    }
    return !userStopped
}

internal fun reportIdentifyJobStop(stopReason: Int) {
    CrashReporter.setKey("identify_job_stop_reason", onlineDownloadStopReasonName(stopReason))
    CrashReporter.log("identify_job_stopped reason=${onlineDownloadStopReasonName(stopReason)}")
}
