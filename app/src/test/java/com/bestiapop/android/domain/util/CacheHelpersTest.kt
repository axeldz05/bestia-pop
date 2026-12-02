package com.bestiapop.android.domain.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class CacheHelpersTest {
    @Test
    fun boundedLruMap_evictsEldestEntryWithoutClearingCache() {
        val map = boundedLruMap<String, Int>(maxEntries = 3, initialCapacity = 4)
        map["a"] = 1
        map["b"] = 2
        map["c"] = 3
        // Touch "a" so "b" becomes the least recently used entry
        assertEquals(1, map["a"])

        map["d"] = 4

        assertEquals(3, map.size)
        assertEquals(null, map["b"])
        assertEquals(1, map["a"])
        assertEquals(3, map["c"])
        assertEquals(4, map["d"])
    }

    @Test
    fun singleFlightGroup_deduplicatesConcurrentSameKeyCalls() =
        runBlocking {
            val group = SingleFlightGroup<String, String>()
            val calls = AtomicInteger(0)

            val results =
                (1..5)
                    .map {
                        async {
                            group.run("shared-key") {
                                calls.incrementAndGet()
                                delay(40)
                                "value"
                            }
                        }
                    }.awaitAll()

            assertEquals(1, calls.get())
            assertEquals(List(5) { "value" }, results)
        }

    @Test
    fun singleFlightGroup_retriesWhenLeaderCancelled() =
        runBlocking {
            val group = SingleFlightGroup<String, String>()
            val leaderStarted = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)

            val leader =
                async {
                    group.run("k") {
                        calls.incrementAndGet()
                        leaderStarted.complete(Unit)
                        delay(5_000)
                        "never"
                    }
                }
            leaderStarted.await()

            val follower =
                async {
                    group.run("k") {
                        calls.incrementAndGet()
                        "recovered"
                    }
                }
            delay(20)
            leader.cancel(CancellationException("abort leader"))

            assertEquals("recovered", follower.await())
            assertEquals(2, calls.get())
        }
}
