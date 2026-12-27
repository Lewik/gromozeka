package com.gromozeka.server

import com.gromozeka.domain.model.ai.AiUsage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

internal class TextTranslationCache(
    private val applicationScope: CoroutineScope,
    private val maxEntries: Int = 10_000,
    private val maxCharacters: Int = 16_000_000,
    private val idleTtl: Duration = 24.hours,
    private val now: () -> Instant = { Clock.System.now() },
) {
    init {
        require(maxEntries > 0) { "Text translation cache must retain at least one entry" }
        require(maxCharacters > 0) { "Text translation cache character budget must be positive" }
        require(idleTtl.isPositive()) { "Text translation cache TTL must be positive" }
    }

    data class Translation(val text: String, val usage: AiUsage? = null)

    private data class Entry(
        val text: String,
        val lastAccessedAt: Instant,
    )

    private class SharedLoad(val result: Deferred<Translation>, var waiters: Int = 1)

    private sealed interface Lookup {
        data class Hit(val text: String) : Lookup
        data class Pending(val shared: SharedLoad, val reportsUsage: Boolean) : Lookup
    }

    private val mutex = Mutex()
    private val entries = linkedMapOf<String, Entry>()
    private val inFlight = mutableMapOf<String, SharedLoad>()
    private var cachedCharacters = 0

    suspend fun getOrLoad(
        key: String,
        load: suspend () -> Translation,
    ): Translation {
        val lookup = mutex.withLock {
            val currentTime = now()
            pruneExpired(currentTime)
            entries.remove(key)?.let { entry ->
                entries[key] = entry.copy(lastAccessedAt = currentTime)
                return@withLock Lookup.Hit(entry.text)
            }
            val existing = inFlight[key]
            if (existing != null) {
                existing.waiters++
                Lookup.Pending(existing, reportsUsage = false)
            } else {
                val shared = SharedLoad(applicationScope.async(start = CoroutineStart.LAZY) { load() })
                inFlight[key] = shared
                Lookup.Pending(shared, reportsUsage = true)
            }
        }

        return when (lookup) {
            is Lookup.Hit -> Translation(lookup.text)
            is Lookup.Pending -> await(key, lookup)
        }
    }

    private suspend fun await(key: String, pending: Lookup.Pending): Translation {
        var completed: Translation? = null
        try {
            val translation = pending.shared.result.await()
            completed = translation
            return if (pending.reportsUsage) translation else Translation(translation.text)
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            val message = if (error is TimeoutCancellationException) {
                "Text translation timed out"
            } else {
                "Text translation was cancelled before completion"
            }
            throw IllegalStateException(message, error)
        } finally {
            releaseWaiter(key, pending.shared, completed)
        }
    }

    private suspend fun releaseWaiter(key: String, shared: SharedLoad, completed: Translation?) =
        withContext(NonCancellable) {
            val cancelLoad = mutex.withLock {
                check(shared.waiters > 0) { "Text translation load has no registered waiters" }
                shared.waiters--
                if (inFlight[key] !== shared) return@withLock false
                if (completed != null || shared.waiters == 0 || shared.result.isCancelled) {
                    inFlight.remove(key)
                    if (completed != null) store(key, completed.text)
                }
                shared.waiters == 0 && !shared.result.isCompleted
            }
            if (cancelLoad) shared.result.cancel()
        }

    private fun store(key: String, text: String) {
        val currentTime = now()
        pruneExpired(currentTime)
        entries.remove(key)?.let { cachedCharacters -= it.text.length }
        entries[key] = Entry(text, currentTime)
        cachedCharacters += text.length
        evictOverflow()
    }

    private fun pruneExpired(now: Instant) {
        while (true) {
            val oldest = entries.entries.firstOrNull() ?: return
            if (now - oldest.value.lastAccessedAt < idleTtl) return
            entries.remove(oldest.key)
            cachedCharacters -= oldest.value.text.length
        }
    }

    private fun evictOverflow() {
        while (entries.size > maxEntries || cachedCharacters > maxCharacters) {
            val oldest = entries.entries.firstOrNull() ?: return
            entries.remove(oldest.key)
            cachedCharacters -= oldest.value.text.length
        }
    }
}
