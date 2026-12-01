package com.gromozeka.presentation.services

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/** One gesture vocabulary for pointer and keyboard: click, double click, hold. */
class UnifiedGestureDetector(
    private val handler: PttEventHandler,
    private val scope: CoroutineScope,
    private val currentTimeMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val holdThreshold = 150.milliseconds
    private val doubleClickWindow = 400.milliseconds
    private val defaultOwner = Any()
    private var activeOwner: Any? = null
    private var pressedAt: Long? = null
    private var lastClickAt: Long? = null
    private var lastClickOwner: Any? = null
    private var holdTimer: Job? = null
    private var captureStart: Job? = null

    fun onGestureDown(owner: Any = defaultOwner): Boolean {
        if (pressedAt != null) return false // Key-repeat or another control is not another press.
        activeOwner = owner
        pressedAt = currentTimeMillis()
        holdTimer = scope.launch {
            delay(holdThreshold)
            startHold()
        }
        return true
    }

    fun onGestureUp(owner: Any = defaultOwner) {
        if (activeOwner !== owner) return
        activeOwner = null
        val startedAt = pressedAt ?: return
        val now = currentTimeMillis()
        pressedAt = null
        holdTimer?.cancel()
        holdTimer = null
        if (captureStart != null || now - startedAt >= holdThreshold.inWholeMilliseconds) {
            startHold()
            finishHold(cancel = false)
            lastClickAt = null
            lastClickOwner = null
            return
        }

        val doubleClick = lastClickOwner === owner &&
            lastClickAt?.let { now - it <= doubleClickWindow.inWholeMilliseconds } == true
        lastClickAt = if (doubleClick) null else now
        lastClickOwner = if (doubleClick) null else owner
        scope.launch {
            handler.handlePTTEvent(if (doubleClick) PTTEvent.DOUBLE_CLICK else PTTEvent.SINGLE_CLICK)
        }
    }

    fun cancelGesture(owner: Any = defaultOwner) {
        if (activeOwner !== owner) return
        activeOwner = null
        pressedAt = null
        lastClickAt = null
        lastClickOwner = null
        holdTimer?.cancel()
        holdTimer = null
        finishHold(cancel = true)
    }

    private fun startHold() {
        if (captureStart != null || !handler.canRecord) return
        captureStart = scope.launch { handler.handlePTTEvent(PTTEvent.SINGLE_PUSH) }
    }

    private fun finishHold(cancel: Boolean) {
        val start = captureStart ?: return
        captureStart = null
        scope.launch {
            start.join()
            if (cancel) handler.handlePTTCancel() else handler.handlePTTRelease()
        }
    }
}
