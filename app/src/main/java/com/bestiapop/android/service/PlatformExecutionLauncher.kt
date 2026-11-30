package com.bestiapop.android.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Shared reference-counted platform lifetime state machine for UIDT / FGS / background jobs.
 * Admission and closing share one lock so callers either join a running backend before it can
 * close, or observe it stopped and schedule a fresh backend.
 */
internal class PlatformExecutionLauncher<B : Enum<B>>(
    backends: Iterable<B>,
    private val startTimeoutMs: Long = BACKEND_START_TIMEOUT_MS,
    private val stopWaitTimeoutMs: Long = BACKEND_STOP_WAIT_TIMEOUT_MS,
) {
    sealed interface BackendStatus {
        data object Idle : BackendStatus

        data object Pending : BackendStatus

        data object Running : BackendStatus

        data object Stopping : BackendStatus

        data class Failed(
            val error: Throwable,
        ) : BackendStatus
    }

    private data class BackendState(
        val leaseCount: MutableStateFlow<Int> = MutableStateFlow(0),
        val status: MutableStateFlow<BackendStatus> = MutableStateFlow(BackendStatus.Idle),
    )

    private enum class AcquireStep {
        WAIT_FOR_STOP,
        START_BACKEND,
        WAIT_FOR_RUNNING,
    }

    private val lock = Any()
    private val states = backends.associateWith { BackendState() }

    suspend fun acquire(
        backend: B,
        deferredMessage: String,
        startBackend: () -> Unit,
    ) {
        val state = states.getValue(backend)
        while (true) {
            val step =
                synchronized(lock) {
                    when (state.status.value) {
                        BackendStatus.Stopping -> {
                            AcquireStep.WAIT_FOR_STOP
                        }

                        BackendStatus.Idle,
                        is BackendStatus.Failed,
                        -> {
                            state.leaseCount.value++
                            state.status.value = BackendStatus.Pending
                            AcquireStep.START_BACKEND
                        }

                        BackendStatus.Pending,
                        BackendStatus.Running,
                        -> {
                            state.leaseCount.value++
                            AcquireStep.WAIT_FOR_RUNNING
                        }
                    }
                }
            if (step == AcquireStep.WAIT_FOR_STOP) {
                val settled =
                    withTimeoutOrNull(stopWaitTimeoutMs) {
                        state.status.first { it != BackendStatus.Stopping }
                    }
                if (settled == null) {
                    synchronized(lock) {
                        if (state.status.value == BackendStatus.Stopping && state.leaseCount.value == 0) {
                            state.status.value = BackendStatus.Idle
                        }
                    }
                }
                continue
            }
            var leaseHeld = true
            try {
                if (step == AcquireStep.START_BACKEND) {
                    try {
                        startBackend()
                    } catch (error: Throwable) {
                        synchronized(lock) {
                            state.status.value = BackendStatus.Failed(error)
                        }
                        throw error
                    }
                }
                val resolved =
                    withTimeoutOrNull(startTimeoutMs) {
                        state.status.first {
                            it == BackendStatus.Running ||
                                it is BackendStatus.Failed ||
                                it == BackendStatus.Idle
                        }
                    }
                when (resolved) {
                    is BackendStatus.Failed -> {
                        throw resolved.error
                    }

                    BackendStatus.Idle -> {
                        leaseHeld = false
                        release(backend)
                        continue
                    }

                    null -> {
                        leaseHeld = false
                        synchronized(lock) {
                            val nextCount = (state.leaseCount.value - 1).coerceAtLeast(0)
                            state.leaseCount.value = nextCount
                            if (state.status.value == BackendStatus.Pending && nextCount == 0) {
                                state.status.value = BackendStatus.Idle
                            }
                        }
                        throw IllegalStateException(deferredMessage)
                    }

                    else -> {
                        leaseHeld = false
                        return
                    }
                }
            } catch (error: Throwable) {
                if (leaseHeld) {
                    release(backend)
                }
                throw error
            }
        }
    }

    suspend fun awaitNoLeases(backend: B) {
        states.getValue(backend).leaseCount.first { it == 0 }
    }

    suspend fun settleBackend(
        backend: B,
        finishPlatformService: () -> Unit = {},
    ) {
        do {
            awaitNoLeases(backend)
        } while (!tryBeginStop(backend))
        try {
            finishPlatformService()
        } finally {
            markStopped(backend)
        }
    }

    fun tryBeginStop(backend: B): Boolean =
        synchronized(lock) {
            val state = states.getValue(backend)
            if (state.leaseCount.value != 0) {
                false
            } else {
                state.status.value = BackendStatus.Stopping
                true
            }
        }

    fun closeIfIdle(backend: B): Boolean =
        synchronized(lock) {
            val state = states.getValue(backend)
            if (state.leaseCount.value != 0) {
                false
            } else {
                state.status.value = BackendStatus.Idle
                true
            }
        }

    fun markStopped(backend: B) {
        synchronized(lock) {
            val state = states.getValue(backend)
            if (state.status.value == BackendStatus.Stopping ||
                state.status.value == BackendStatus.Running
            ) {
                state.status.value = BackendStatus.Idle
            }
        }
    }

    fun markRunning(
        backend: B,
        running: Boolean,
    ) {
        synchronized(lock) {
            val state = states.getValue(backend)
            if (running) {
                state.status.value = BackendStatus.Running
            } else if (state.status.value == BackendStatus.Running ||
                state.status.value == BackendStatus.Stopping
            ) {
                state.status.value = BackendStatus.Idle
            }
        }
    }

    fun release(backend: B) {
        synchronized(lock) {
            val state = states.getValue(backend)
            state.leaseCount.value = (state.leaseCount.value - 1).coerceAtLeast(0)
        }
    }

    companion object {
        const val BACKEND_START_TIMEOUT_MS = 15_000L
        const val BACKEND_STOP_WAIT_TIMEOUT_MS = 5_000L
    }
}
