package com.gromozeka.presentation.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedGestureDetectorTest {
    @Test
    fun `short click stops speech immediately without touching capture`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        detector.click()
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_CLICK", "cancel"), handler.actions)
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_CLICK", "cancel"), handler.actions)
    }

    @Test
    fun `second click adds interruption without starting capture`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        detector.click()
        runCurrent()
        advanceTimeBy(100)
        detector.click()
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_CLICK", "cancel", "press", "event:DOUBLE_CLICK", "cancel"), handler.actions)
    }

    @Test
    fun `separate clicks do not become a double click`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        detector.click()
        runCurrent()
        advanceTimeBy(401)
        detector.click()
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_CLICK", "cancel", "press", "event:SINGLE_CLICK", "cancel"), handler.actions)
    }

    @Test
    fun `hold records until physical release`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        detector.onGestureDown()
        advanceTimeBy(150)
        runCurrent()
        detector.onGestureUp()
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_PUSH", "release"), handler.actions)
    }

    @Test
    fun `repeated key down does not restart a hold`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        detector.onGestureDown()
        advanceTimeBy(100)
        detector.onGestureDown()
        advanceTimeBy(100)
        runCurrent()
        detector.onGestureDown()
        detector.onGestureUp()
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_PUSH", "release"), handler.actions)
    }

    @Test
    fun `cancelled hold cancels capture instead of sending it`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        detector.onGestureDown()
        advanceTimeBy(150)
        runCurrent()
        detector.cancelGesture()
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_PUSH", "cancel"), handler.actions)
    }

    @Test
    fun `cancelled short press performs no action`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        detector.onGestureDown()
        detector.cancelGesture()
        detector.onGestureUp()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf("press", "cancel"), handler.actions)
    }

    @Test
    fun `cancelling a short press terminates an unfinished speculative start`() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val handler = RecordingPttEventHandler(
            pressAction = {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        )
        val detector = detector(handler)

        detector.onGestureDown()
        runCurrent()
        assertTrue(started.isCompleted)
        detector.cancelGesture()
        runCurrent()

        assertTrue(cancelled.isCompleted)
        assertEquals(listOf("press", "cancel"), handler.actions)
    }

    @Test
    fun `short click dispatches while cancelling an unfinished speculative start`() = runTest {
        val cancelled = CompletableDeferred<Unit>()
        val handler = RecordingPttEventHandler(
            pressAction = {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        )
        val detector = detector(handler)

        detector.onGestureDown()
        runCurrent()
        detector.onGestureUp()
        runCurrent()

        assertTrue(cancelled.isCompleted)
        assertEquals(listOf("press", "event:SINGLE_CLICK", "cancel"), handler.actions)
    }

    @Test
    fun `cancelling a hold terminates the speculative start it is awaiting`() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val handler = RecordingPttEventHandler(
            pressAction = {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            },
        )
        val detector = detector(handler)

        detector.onGestureDown()
        runCurrent()
        advanceTimeBy(150)
        runCurrent()
        detector.cancelGesture()
        runCurrent()

        assertTrue(started.isCompleted)
        assertTrue(cancelled.isCompleted)
        assertEquals(listOf("press", "cancel"), handler.actions)
    }

    @Test
    fun `release preserves hold when threshold timer is delayed`() = runTest {
        val handler = RecordingPttEventHandler()
        var now = 0L
        val detector = UnifiedGestureDetector(handler, this) { now }
        detector.onGestureDown()
        runCurrent()
        now = 180
        detector.onGestureUp()
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_PUSH", "release"), handler.actions)
    }

    @Test
    fun `another control cannot release or cancel the active hold`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        val first = Any()
        val second = Any()
        assertTrue(detector.onGestureDown(first))
        assertFalse(detector.onGestureDown(second))
        advanceTimeBy(150)
        runCurrent()
        detector.onGestureUp(second)
        detector.cancelGesture(second)
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_PUSH"), handler.actions)
        detector.onGestureUp(first)
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_PUSH", "release"), handler.actions)
    }

    @Test
    fun `clicks from different controls do not become a double click`() = runTest {
        val handler = RecordingPttEventHandler()
        val detector = detector(handler)
        val first = Any()
        val second = Any()
        detector.onGestureDown(first)
        detector.onGestureUp(first)
        runCurrent()
        advanceTimeBy(100)
        detector.onGestureDown(second)
        detector.onGestureUp(second)
        runCurrent()
        assertEquals(listOf("press", "event:SINGLE_CLICK", "cancel", "press", "event:SINGLE_CLICK", "cancel"), handler.actions)
    }

    @Test
    fun `permission-only hold requests access without entering PTT lifecycle`() = runTest {
        val handler = RecordingPttEventHandler(canRecord = false, microphonePermissionRequired = true)
        val detector = detector(handler)

        detector.onGestureDown()
        advanceTimeBy(500)
        detector.onGestureUp()
        runCurrent()

        assertEquals(listOf("permission"), handler.actions)
    }

    @Test
    fun `denied microphone permission preserves single click action`() = runTest {
        val handler = RecordingPttEventHandler(canRecord = false, microphonePermissionRequired = true)
        val detector = detector(handler)

        detector.click()
        runCurrent()

        assertEquals(listOf("permission", "event:SINGLE_CLICK"), handler.actions)
    }

    @Test
    fun `permission button click requests access without a PTT click action`() = runTest {
        val handler = RecordingPttEventHandler(canRecord = false, microphonePermissionRequired = true)
        val detector = detector(handler)

        detector.onGestureDown(classifyPermissionClicks = false)
        detector.onGestureUp()
        runCurrent()

        assertEquals(listOf("permission"), handler.actions)
    }

    @Test
    fun `denied microphone permission preserves double click action`() = runTest {
        val handler = RecordingPttEventHandler(canRecord = false, microphonePermissionRequired = true)
        val detector = detector(handler)

        detector.click()
        runCurrent()
        advanceTimeBy(100)
        detector.click()
        runCurrent()

        assertEquals(
            listOf("permission", "event:SINGLE_CLICK", "permission", "event:DOUBLE_CLICK"),
            handler.actions,
        )
    }

    @Test
    fun `unavailable microphone still allows single and double interruption gestures`() = runTest {
        val handler = RecordingPttEventHandler(canRecord = false)
        val detector = detector(handler)
        detector.click()
        advanceTimeBy(100)
        detector.click()
        runCurrent()
        assertEquals(listOf("event:SINGLE_CLICK", "event:DOUBLE_CLICK"), handler.actions)
    }

    @Test
    fun `hold with unavailable microphone does not start or release recording`() = runTest {
        val handler = RecordingPttEventHandler(canRecord = false)
        val detector = detector(handler)
        detector.onGestureDown()
        advanceTimeBy(500)
        runCurrent()
        detector.onGestureUp()
        runCurrent()
        assertEquals(emptyList(), handler.actions)
    }

    private fun UnifiedGestureDetector.click() {
        onGestureDown()
        onGestureUp()
    }

    private fun TestScope.detector(handler: PttEventHandler): UnifiedGestureDetector =
        UnifiedGestureDetector(handler, this) { testScheduler.currentTime }

    private class RecordingPttEventHandler(
        override val canRecord: Boolean = true,
        override val microphonePermissionRequired: Boolean = false,
        private val pressAction: suspend () -> Unit = { },
    ) : PttEventHandler {
        val actions = mutableListOf<String>()
        private val speculativeTokens = mutableSetOf<PttPressToken>()
        override suspend fun requestMicrophonePermission() { actions += "permission" }
        override fun initialize() = Unit
        override suspend fun handlePTTPress(token: PttPressToken) {
            speculativeTokens += token
            actions += "press"
            pressAction()
        }
        override suspend fun handlePTTHold(token: PttPressToken): Boolean {
            speculativeTokens.remove(token)
            handlePTTEvent(PTTEvent.SINGLE_PUSH)
            return true
        }
        override suspend fun cancelPTTPress(token: PttPressToken) {
            if (speculativeTokens.remove(token)) actions += "cancel"
        }
        override suspend fun handlePTTEvent(event: PTTEvent) { actions += "event:$event" }
        override suspend fun handlePTTRelease() { actions += "release" }
        override suspend fun handlePTTCancel() { actions += "cancel" }
    }
}
