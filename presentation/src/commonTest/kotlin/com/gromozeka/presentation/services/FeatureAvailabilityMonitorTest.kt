package com.gromozeka.presentation.services

import com.gromozeka.presentation.services.translation.LocalizedText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class FeatureAvailabilityMonitorTest {
    @Test
    fun `periodic observation recovers from unavailable to available`() = runTest {
        var value = 1
        var reason: LocalizedText? = LocalizedText.Literal("Unavailable")
        val monitor = FeatureAvailabilityMonitor(
            initialValue = 0,
            initialUnavailableReason = LocalizedText.Literal("Checking"),
            refreshIntervalMillis = 100,
            failureText = { LocalizedText.Literal(requireNotNull(it.message)) },
        ) { FeatureAvailability(value, reason) }

        backgroundScope.launch { monitor.observe() }
        runCurrent()
        assertEquals(1, monitor.state.value.value)
        assertEquals(reason, monitor.unavailableReason.value)

        value = 2
        reason = null
        advanceTimeBy(100)
        runCurrent()

        assertEquals(2, monitor.state.value.value)
        assertNull(monitor.unavailableReason.value)
    }

    @Test
    fun `probe failure is unavailable and retains the last successful value`() = runTest {
        var failure: Throwable? = null
        var value = "first"
        val monitor = FeatureAvailabilityMonitor(
            initialValue = "initial",
            initialUnavailableReason = LocalizedText.Literal("Checking"),
            failureText = { LocalizedText.Literal("Failure: ${it.message}") },
        ) {
            failure?.let { throw it }
            FeatureAvailability(value, null)
        }

        assertEquals("first", monitor.refreshNow().value)
        failure = IllegalStateException("offline")
        val failed = monitor.refreshNow()

        assertEquals("first", failed.value)
        assertEquals(LocalizedText.Literal("Failure: offline"), failed.unavailableReason)

        failure = null
        value = "recovered"
        val recovered = monitor.refreshNow()
        assertEquals("recovered", recovered.value)
        assertNull(recovered.unavailableReason)
    }
}
