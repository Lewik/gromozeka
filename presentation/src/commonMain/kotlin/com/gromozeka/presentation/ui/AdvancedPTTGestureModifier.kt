package com.gromozeka.presentation.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import com.gromozeka.presentation.services.PttEventHandler
import com.gromozeka.presentation.services.UnifiedGestureDetector
import kotlinx.coroutines.CoroutineScope

val LocalPttGestureDetector = staticCompositionLocalOf<UnifiedGestureDetector?> { null }

fun Modifier.advancedPttGestures(
    pttEventRouter: PttEventHandler,
    coroutineScope: CoroutineScope,
): Modifier = composed {
    val sharedGestureDetector = LocalPttGestureDetector.current
    val gestureDetector = sharedGestureDetector ?: remember(pttEventRouter, coroutineScope) {
        UnifiedGestureDetector(pttEventRouter, coroutineScope)
    }
    val gestureOwner = remember { Any() }

    this.pointerInput(gestureDetector, gestureOwner) {
        awaitEachGesture {
            val down = awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial,
            )
            down.consume()
            val ownsGesture = gestureDetector.onGestureDown(
                owner = gestureOwner,
                classifyPermissionClicks = false,
            )

            var gestureFinished = false
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial)
                        .changes
                        .firstOrNull { it.id == down.id }
                    if (change == null) {
                        if (ownsGesture) gestureDetector.cancelGesture(gestureOwner)
                        gestureFinished = true
                        break
                    }
                    change.consume()
                    if (!change.pressed) {
                        if (ownsGesture) gestureDetector.onGestureUp(gestureOwner)
                        gestureFinished = true
                        break
                    }
                }
            } finally {
                if (ownsGesture && !gestureFinished) gestureDetector.cancelGesture(gestureOwner)
            }
        }
    }
}
