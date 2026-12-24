package com.gromozeka.server

import com.gromozeka.domain.model.ai.AiUsage
import com.gromozeka.server.TextTranslationCache.Translation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class TextTranslationCacheTest {
    @Test
    fun `concurrent misses share one load without reporting usage twice`() = runBlocking {
        val cache = TextTranslationCache(this)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val translation = Translation("translation", AiUsage(promptTokens = 20, completionTokens = 10))

        withTimeout(5_000) {
            val first = async {
                cache.getOrLoad("key") {
                    started.complete(Unit)
                    release.await()
                    translation
                }
            }
            started.await()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                cache.getOrLoad("key") { error("The second request must join the shared load") }
            }
            release.complete(Unit)

            assertEquals(translation, first.await())
            assertEquals(Translation(translation.text), second.await())
            assertEquals(Translation(translation.text), cache.getOrLoad("key") { error("Expected a cache hit") })
        }
    }

    @Test
    fun `only the last waiter cancels the load and a later request can start again`() = runBlocking {
        val cache = TextTranslationCache(this)
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()

        withTimeout(5_000) {
            val first = launch {
                cache.getOrLoad("key") {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }
            }
            started.await()
            val last = launch(start = CoroutineStart.UNDISPATCHED) {
                cache.getOrLoad("key") { error("The second request must join the shared load") }
            }
            first.cancelAndJoin()
            assertFalse(stopped.isCompleted)
            last.cancelAndJoin()
            stopped.await()

            assertEquals(Translation("new translation"), cache.getOrLoad("key") { Translation("new translation") })
        }
    }

    @Test
    fun `a shared load timeout fails the requester and is not cached`() = runBlocking {
        val cache = TextTranslationCache(this)
        val failure = assertFailsWith<IllegalStateException> {
            cache.getOrLoad("key") { withTimeout(0L) { Translation("too late") } }
        }

        assertEquals("Text translation timed out", failure.message)
        assertEquals(Translation("retry"), cache.getOrLoad("key") { Translation("retry") })
    }

    @Test
    fun `idle TTL and LRU capacity bound retained values`() = runBlocking {
        var now = Instant.fromEpochSeconds(0)
        val cache = TextTranslationCache(
            applicationScope = this,
            maxEntries = 2,
            maxCharacters = 20,
            idleTtl = 1.hours,
            now = { now },
        )
        var loads = 0
        suspend fun value(key: String): String = cache.getOrLoad(key) {
            loads++
            Translation("value-$key")
        }.text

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
