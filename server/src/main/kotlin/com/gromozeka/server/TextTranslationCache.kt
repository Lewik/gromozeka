package com.gromozeka.server

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

internal class TextTranslationCache(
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

    private data class Entry(
        val text: String,
        val lastAccessedAt: Instant,
    )

    private sealed interface Lookup {
        data class Hit(val text: String) : Lookup
        data class Await(val result: CompletableDeferred<String>) : Lookup
        data class Load(val result: CompletableDeferred<String>) : Lookup
    }

    private val mutex = Mutex()
    private val entries = linkedMapOf<String, Entry>()
    private val inFlight = mutableMapOf<String, CompletableDeferred<String>>()
    private var cachedCharacters = 0

    suspend fun getOrLoad(
        key: String,
        load: suspend () -> String,
    ): String {
        val lookup = mutex.withLock {
            val currentTime = now()
            pruneExpired(currentTime)
            entries.remove(key)?.let { entry ->
                entries[key] = entry.copy(lastAccessedAt = currentTime)
                return@withLock Lookup.Hit(entry.text)
            }
            inFlight[key]?.let { return@withLock Lookup.Await(it) }
            val result = CompletableDeferred<String>()
            inFlight[key] = result
            Lookup.Load(result)
        }

        return when (lookup) {
            is Lookup.Hit -> lookup.text
            is Lookup.Await -> lookup.result.await()
            is Lookup.Load -> loadAndStore(key, lookup.result, load)
        }
    }

    private suspend fun loadAndStore(
        key: String,
        result: CompletableDeferred<String>,
        load: suspend () -> String,
    ): String {
        val text = try {
            load()
        } catch (error: Throwable) {
            val sharedError = if (error is CancellationException) {
                IllegalStateException("Shared text translation load was cancelled; retry")
            } else {
                error
            }
            withContext(NonCancellable) {
                mutex.withLock {
                    if (inFlight[key] === result) inFlight.remove(key)
                }
                result.completeExceptionally(sharedError)
            }
            throw error
        }

        withContext(NonCancellable) {
            mutex.withLock {
                if (inFlight[key] === result) inFlight.remove(key)
                val currentTime = now()
                pruneExpired(currentTime)
                entries.remove(key)?.let { cachedCharacters -= it.text.length }
                entries[key] = Entry(text, currentTime)
                cachedCharacters += text.length
                evictOverflow()
            }
            result.complete(text)
        }
        return text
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
