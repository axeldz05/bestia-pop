package com.bestiapop.android.service

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.bestiapop.android.data.model.ActiveDownloadSource
import com.bestiapop.android.data.model.DownloadLane
import com.bestiapop.android.data.model.lane

internal enum class OnlineDownloadBackend {
    USER_INITIATED_JOB,
    FOREGROUND_SERVICE,
    BACKGROUND_JOB,
}

internal val OnlineDownloadBackend.lane: DownloadLane
    get() =
        when (this) {
            OnlineDownloadBackend.BACKGROUND_JOB -> DownloadLane.AUTOSAVE

            OnlineDownloadBackend.USER_INITIATED_JOB,
            OnlineDownloadBackend.FOREGROUND_SERVICE,
            -> DownloadLane.EXPLICIT
        }

internal fun onlineDownloadBackend(
    sdkInt: Int,
    source: ActiveDownloadSource,
): OnlineDownloadBackend =
    when {
        source.lane == DownloadLane.AUTOSAVE -> {
            OnlineDownloadBackend.BACKGROUND_JOB
        }

        sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
            OnlineDownloadBackend.USER_INITIATED_JOB
        }

        else -> {
            OnlineDownloadBackend.FOREGROUND_SERVICE
        }
    }

internal class OnlineDownloadLease(
    private val backend: OnlineDownloadBackend,
    private val release: (OnlineDownloadBackend) -> Unit,
) : AutoCloseable {
    private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        release(backend)
    }
}

/**
 * Reference-counted platform lifetimes. Admission and closing share one lock: a request either joins
 * a running backend before it can close, or observes it closed and schedules a fresh backend.
 */
internal object OnlineDownloadServiceLauncher {
    const val UIDT_JOB_ID = 0xB357
    const val AUTOMATIC_JOB_ID = 0xB358

    private val delegate = PlatformExecutionLauncher(OnlineDownloadBackend.entries)

    suspend fun acquire(
        context: Context,
        source: ActiveDownloadSource,
        allowMeteredBackgroundJob: Boolean = true,
    ): OnlineDownloadLease {
        val backend = onlineDownloadBackend(Build.VERSION.SDK_INT, source)
        val deferredMessage =
            if (backend == OnlineDownloadBackend.BACKGROUND_JOB) {
                "Descarga automática diferida por el sistema"
            } else {
                "El sistema pospuso el inicio de la descarga en segundo plano"
            }
        delegate.acquire(
            backend = backend,
            deferredMessage = deferredMessage,
        ) {
            startBackend(
                context = context.applicationContext,
                backend = backend,
                allowMeteredBackgroundJob = allowMeteredBackgroundJob,
            )
        }
        return OnlineDownloadLease(backend, delegate::release)
    }

    suspend fun awaitNoLeases(backend: OnlineDownloadBackend) {
        delegate.awaitNoLeases(backend)
    }

    suspend fun settleBackend(
        backend: OnlineDownloadBackend,
        finishPlatformService: () -> Unit = {},
    ) {
        delegate.settleBackend(backend, finishPlatformService)
    }

    /** Atomically moves an idle running backend into Stopping before terminating the platform service. */
    fun tryBeginStop(backend: OnlineDownloadBackend): Boolean = delegate.tryBeginStop(backend)

    /** Backward-compatible test seam closing directly to Idle when idle. */
    fun closeIfIdle(backend: OnlineDownloadBackend): Boolean = delegate.closeIfIdle(backend)

    fun markStopped(backend: OnlineDownloadBackend) {
        delegate.markStopped(backend)
    }

    fun markRunning(
        backend: OnlineDownloadBackend,
        running: Boolean,
    ) {
        delegate.markRunning(backend, running)
    }

    private fun startBackend(
        context: Context,
        backend: OnlineDownloadBackend,
        allowMeteredBackgroundJob: Boolean = true,
    ) {
        when (backend) {
            OnlineDownloadBackend.USER_INITIATED_JOB -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    scheduleUserInitiatedJob(context)
                } else {
                    error("UIDT requiere Android 14+")
                }
            }

            OnlineDownloadBackend.FOREGROUND_SERVICE -> {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, OnlineDownloadForegroundService::class.java),
                )
            }

            OnlineDownloadBackend.BACKGROUND_JOB -> {
                scheduleAutomaticJob(context, allowMetered = allowMeteredBackgroundJob)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun scheduleUserInitiatedJob(context: Context) {
        scheduleJob(
            context = context,
            jobId = UIDT_JOB_ID,
            serviceClass = OnlineDownloadJobService::class.java,
            requiredNetworkType = JobInfo.NETWORK_TYPE_ANY,
            failureMessage = "No se pudo iniciar la descarga en segundo plano",
        ) {
            setUserInitiated(true)
        }
    }

    fun scheduleDeferredAutomaticJob(context: Context) {
        scheduleAutomaticJob(context.applicationContext, allowMetered = false)
    }

    private fun scheduleAutomaticJob(
        context: Context,
        allowMetered: Boolean,
    ) {
        val networkType = requiredNetworkTypeForBackend(OnlineDownloadBackend.BACKGROUND_JOB, allowMetered)
        scheduleJob(
            context = context,
            jobId = AUTOMATIC_JOB_ID,
            serviceClass = OnlineAutomaticDownloadJobService::class.java,
            requiredNetworkType = networkType,
            failureMessage = "No se pudo programar Guardar al escuchar",
        )
    }

    internal fun requiredNetworkTypeForBackend(
        backend: OnlineDownloadBackend,
        allowMetered: Boolean,
    ): Int =
        if (backend == OnlineDownloadBackend.BACKGROUND_JOB && !allowMetered) {
            JobInfo.NETWORK_TYPE_UNMETERED
        } else {
            JobInfo.NETWORK_TYPE_ANY
        }

    private fun scheduleJob(
        context: Context,
        jobId: Int,
        serviceClass: Class<out JobService>,
        requiredNetworkType: Int,
        failureMessage: String,
        configure: JobInfo.Builder.() -> Unit = {},
    ) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        val info =
            JobInfo
                .Builder(
                    jobId,
                    ComponentName(context, serviceClass),
                ).setRequiredNetworkType(requiredNetworkType)
                .apply(configure)
                .build()
        check(scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS) {
            failureMessage
        }
    }
}
