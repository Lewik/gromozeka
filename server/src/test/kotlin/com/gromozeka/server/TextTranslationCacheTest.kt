package com.gromozeka.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class TextTranslationCacheTest {
    @Test
    fun `concurrent misses share one load`() = runBlocking {
        val cache = TextTranslationCache()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var loads = 0

        coroutineScope {
            val first = async {
                cache.getOrLoad("key") {
                    loads++
                    started.complete(Unit)
                    release.await()
                    "translation"
                }
            }
            started.await()
            val second = async {
                cache.getOrLoad("key") {
                    loads++
                    "duplicate"
                }
            }
            yield()
            release.complete(Unit)

            assertEquals("translation", first.await())
            assertEquals("translation", second.await())
        }
        assertEquals(1, loads)
    }

    @Test
    fun `cancelled owner releases waiters and permits a retry`() = runBlocking {
        val cache = TextTranslationCache()
        val started = CompletableDeferred<Unit>()

        coroutineScope {
            val owner = launch {
                cache.getOrLoad("key") {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            started.await()
            val waiter = async {
                runCatching { cache.getOrLoad("key") { "duplicate" } }.exceptionOrNull()
            }
            yield()
            owner.cancelAndJoin()

            assertIs<IllegalStateException>(waiter.await())
            assertEquals("retry", cache.getOrLoad("key") { "retry" })
        }
    }

    @Test
    fun `idle TTL and LRU capacity bound retained values`() = runBlocking {
        var now = Instant.fromEpochSeconds(0)
        val cache = TextTranslationCache(
            maxEntries = 2,
            maxCharacters = 20,
            idleTtl = 1.hours,
            now = { now },
        )
        var loads = 0
        suspend fun value(key: String): String = cache.getOrLoad(key) {
            loads++
            "value-$key"
        }

        assertEquals("value-a", value("a"))
        now += 30.minutes
        assertEquals("value-a", value("a"))
        assertEquals("value-b", value("b"))
        assertEquals("value-c", value("c"))
        assertEquals(3, loads)

        assertEquals("value-a", value("a"))
        assertEquals(4, loads, "least-recently-used a was evicted by the entry bound")

        now += 61.minutes
        assertEquals("value-a", value("a"))
        assertEquals(5, loads, "idle entries expire even when capacity remains")
    }
}
