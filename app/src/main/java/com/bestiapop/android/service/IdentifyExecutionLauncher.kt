package com.bestiapop.android.service

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

internal enum class IdentifyExecutionBackend {
    USER_INITIATED_JOB,
    FOREGROUND_SERVICE,
}

internal fun identifyExecutionBackend(sdkInt: Int): IdentifyExecutionBackend =
    if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        IdentifyExecutionBackend.USER_INITIATED_JOB
    } else {
        IdentifyExecutionBackend.FOREGROUND_SERVICE
    }

internal class IdentifyExecutionLease(
    private val backend: IdentifyExecutionBackend,
    private val release: (IdentifyExecutionBackend) -> Unit,
) : AutoCloseable {
    private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        release(backend)
    }
}

internal object IdentifyExecutionLauncher {
    const val UIDT_JOB_ID = 0xB359

    private val delegate = PlatformExecutionLauncher(IdentifyExecutionBackend.entries)

    suspend fun acquire(context: Context): IdentifyExecutionLease {
        val backend = identifyExecutionBackend(Build.VERSION.SDK_INT)
        delegate.acquire(
            backend = backend,
            deferredMessage = "El sistema pospuso la identificación en segundo plano",
        ) {
            startBackend(context.applicationContext, backend)
        }
        return IdentifyExecutionLease(backend, delegate::release)
    }

    suspend fun awaitNoLeases(backend: IdentifyExecutionBackend) {
        delegate.awaitNoLeases(backend)
    }

    suspend fun settleBackend(
        backend: IdentifyExecutionBackend,
        finishPlatformService: () -> Unit = {},
    ) {
        delegate.settleBackend(backend, finishPlatformService)
    }

    fun tryBeginStop(backend: IdentifyExecutionBackend): Boolean = delegate.tryBeginStop(backend)

    fun closeIfIdle(backend: IdentifyExecutionBackend): Boolean = delegate.closeIfIdle(backend)

    fun markStopped(backend: IdentifyExecutionBackend) {
        delegate.markStopped(backend)
    }

    fun markRunning(
        backend: IdentifyExecutionBackend,
        running: Boolean,
    ) {
        delegate.markRunning(backend, running)
    }

    private fun startBackend(
        context: Context,
        backend: IdentifyExecutionBackend,
    ) {
        when (backend) {
            IdentifyExecutionBackend.USER_INITIATED_JOB -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    scheduleUserInitiatedJob(context)
                } else {
                    error("UIDT requiere Android 14+")
                }
            }

            IdentifyExecutionBackend.FOREGROUND_SERVICE -> {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, IdentifyForegroundService::class.java),
                )
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun scheduleUserInitiatedJob(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val info =
            JobInfo
                .Builder(
                    UIDT_JOB_ID,
                    ComponentName(context, IdentifyJobService::class.java),
                ).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setUserInitiated(true)
                .build()
        check(scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS) {
            "No se pudo iniciar la identificación en segundo plano"
        }
    }
}
