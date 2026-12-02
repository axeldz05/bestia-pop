package com.bestiapop.android.domain.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** Thread-safe bounded LRU map replacing destructive `.clear()` caches. */
fun <K, V> boundedLruMap(
    maxEntries: Int,
    initialCapacity: Int = 32,
): MutableMap<K, V> =
    Collections.synchronizedMap(
        object : LinkedHashMap<K, V>(initialCapacity, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxEntries
        },
    )

/**
 * Coordinates concurrent suspend calls sharing the same [key] so only one [block]
 * executes in-flight while other callers await its result.
 * Cancelling an awaiting caller does not abort the shared flight; if the executing
 * coroutine cancels cleanly, the next waiter retries.
 */
class SingleFlightGroup<K : Any, V> {
    private val inFlight = ConcurrentHashMap<K, CompletableDeferred<Result<V>>>()

    suspend fun run(
        key: K,
        block: suspend () -> V,
    ): V {
        while (true) {
            val created = CompletableDeferred<Result<V>>()
            val existing = inFlight.putIfAbsent(key, created)
            if (existing != null) {
                val res = existing.await()
                if (res.isSuccess) return res.getOrThrow()
                val err = res.exceptionOrNull()
                if (err is CancellationException) continue
                throw err ?: IllegalStateException("SingleFlight failed")
            }

            return try {
                val value = block()
                inFlight.remove(key, created)
                created.complete(Result.success(value))
                value
            } catch (t: Throwable) {
                inFlight.remove(key, created)
                created.complete(Result.failure(t))
                throw t
            }
        }
    }

    fun clear() {
        inFlight.clear()
    }
}
