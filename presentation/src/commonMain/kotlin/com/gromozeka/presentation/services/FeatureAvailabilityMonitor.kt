package com.gromozeka.presentation.services

import com.gromozeka.presentation.services.translation.LocalizedText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class FeatureAvailability<T>(
    val value: T,
    val unavailableReason: LocalizedText?,
)

/** Shared refresh/recovery policy for client-observed feature availability. */
internal class FeatureAvailabilityMonitor<T>(
    initialValue: T,
    initialUnavailableReason: LocalizedText,
    private val refreshIntervalMillis: Long = DEFAULT_REFRESH_INTERVAL_MILLIS,
    private val failureText: (Throwable) -> LocalizedText,
    private val probe: suspend (previousValue: T) -> FeatureAvailability<T>,
) {
    init {
        require(refreshIntervalMillis > 0) { "Availability refresh interval must be positive" }
    }

    private val refreshMutex = Mutex()
    private val mutableState = MutableStateFlow(FeatureAvailability(initialValue, initialUnavailableReason))
    private val mutableUnavailableReason = MutableStateFlow<LocalizedText?>(initialUnavailableReason)

    val state: StateFlow<FeatureAvailability<T>> = mutableState.asStateFlow()
    val unavailableReason: StateFlow<LocalizedText?> = mutableUnavailableReason.asStateFlow()

    suspend fun refreshNow(): FeatureAvailability<T> = refreshMutex.withLock {
        val previous = mutableState.value
        val next = try {
            probe(previous.value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            FeatureAvailability(previous.value, failureText(error))
        }
        publish(next)
        next
    }

    suspend fun markUnavailable(reason: LocalizedText): FeatureAvailability<T> = refreshMutex.withLock {
        mutableState.value.copy(unavailableReason = reason).also(::publish)
    }

    suspend fun observe(
        shouldRefresh: () -> Boolean = { true },
        onUpdated: (FeatureAvailability<T>) -> Unit = {},
    ) {
        while (currentCoroutineContext().isActive) {
            if (shouldRefresh()) onUpdated(refreshNow())
            delay(refreshIntervalMillis)
        }
    }

    private fun publish(next: FeatureAvailability<T>) {
        mutableState.value = next
        mutableUnavailableReason.value = next.unavailableReason
    }

    internal companion object {
        const val DEFAULT_REFRESH_INTERVAL_MILLIS: Long = 5_000
    }
}
