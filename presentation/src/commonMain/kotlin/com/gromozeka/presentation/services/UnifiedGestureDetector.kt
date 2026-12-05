package com.gromozeka.presentation.services

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private var pressToken: PttPressToken? = null
    private var pressStart: Job? = null
    private var captureStart: Deferred<Boolean>? = null
    private var permissionRequest: Job? = null
    private var holdEligible = false
    private var clickEligible = false

    fun onGestureDown(
        owner: Any = defaultOwner,
        classifyPermissionClicks: Boolean = true,
    ): Boolean {
        if (pressedAt != null) return false // Key-repeat or another control is not another press.
        val permissionRequired = handler.microphonePermissionRequired
        activeOwner = owner
        pressedAt = currentTimeMillis()
        holdEligible = !permissionRequired
        clickEligible = !permissionRequired || classifyPermissionClicks
        if (permissionRequired && permissionRequest?.isActive != true) {
            permissionRequest = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                handler.requestMicrophonePermission()
            }
        }
        val token = if (holdEligible) PttPressToken() else null
        pressToken = token
        pressStart = if (token != null && handler.canRecord) {
            scope.launch { handler.handlePTTPress(token) }
        } else {
            null
        }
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
            holdEligible = false
            clickEligible = false
            finishHold(cancel = false)
            lastClickAt = null
            lastClickOwner = null
            return
        }

        holdEligible = false
        val classifyClick = clickEligible
        clickEligible = false
        val speculativeStart = pressStart
        pressStart = null
        val token = pressToken
        pressToken = null
        val doubleClick = classifyClick && lastClickOwner === owner &&
            lastClickAt?.let { now - it <= doubleClickWindow.inWholeMilliseconds } == true
        if (classifyClick) {
            lastClickAt = if (doubleClick) null else now
            lastClickOwner = if (doubleClick) null else owner
        }
        if (classifyClick) {
            scope.launch {
                handler.handlePTTEvent(if (doubleClick) PTTEvent.DOUBLE_CLICK else PTTEvent.SINGLE_CLICK)
            }
        }
        scope.launch {
            speculativeStart?.cancelAndJoin()
            if (token != null) handler.cancelPTTPress(token)
        }
    }

    fun cancelGesture(owner: Any = defaultOwner) {
        if (activeOwner !== owner) return
        activeOwner = null
        pressedAt = null
        holdEligible = false
        clickEligible = false
        lastClickAt = null
        lastClickOwner = null
        holdTimer?.cancel()
        holdTimer = null
        val token = pressToken
        pressToken = null
        if (captureStart != null) {
            finishHold(cancel = true)
        } else {
            val speculativeStart = pressStart
            pressStart = null
            scope.launch {
                speculativeStart?.cancelAndJoin()
                if (token != null) handler.cancelPTTPress(token)
            }
        }
    }

    private fun startHold() {
        if (!holdEligible || captureStart != null || pressToken == null) return
        val speculativeStart = pressStart
        pressStart = null
        val token = checkNotNull(pressToken)
        pressToken = null
        if (!handler.canRecord) {
            scope.launch {
                speculativeStart?.cancelAndJoin()
                handler.cancelPTTPress(token)
            }
            return
        }
        captureStart = scope.async {
            try {
                speculativeStart?.join()
                handler.handlePTTHold(token)
            } catch (error: CancellationException) {
                withContext(NonCancellable) {
                    speculativeStart?.cancelAndJoin()
                    handler.cancelPTTPress(token)
                }
                throw error
            }
        }
    }

    private fun finishHold(cancel: Boolean) {
        val start = captureStart ?: return
        captureStart = null
        if (cancel) start.cancel(CancellationException("PTT hold cancelled"))
        scope.launch {
            try {
                if (start.await()) {
                    if (cancel) handler.handlePTTCancel() else handler.handlePTTRelease()
                }
            } catch (error: CancellationException) {
                if (!cancel) throw error
            }
        }
    }
}
