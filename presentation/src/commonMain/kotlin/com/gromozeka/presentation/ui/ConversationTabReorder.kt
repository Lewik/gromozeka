package com.gromozeka.presentation.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import com.gromozeka.domain.model.Conversation
import kotlin.math.abs

private const val TAB_REORDER_ANIMATION_MILLIS = 220

internal class ConversationTabReorderState private constructor(
    val conversationId: Conversation.Id,
    val originalOrder: List<Conversation.Id>,
    private val slotCenters: List<Float>,
    val sourceIndex: Int,
) {
    var targetIndex by mutableIntStateOf(sourceIndex)
        private set
    var settling by mutableStateOf(false)
        private set

    private var distance by mutableFloatStateOf(0f)
    private val settlingTranslation = Animatable(0f)

    val changed: Boolean
        get() = targetIndex != sourceIndex

    fun dragBy(delta: Float) {
        check(!settling) { "Cannot drag a settling conversation tab" }
        distance += delta
        val projectedCenter = slotCenters[sourceIndex] + distance
        var candidateIndex = targetIndex
        while (true) {
            val candidateCenter = slotCenters[candidateIndex]
            val nextIndex = when {
                projectedCenter > candidateCenter -> slotCenters.indices
                    .filter { slotCenters[it] > candidateCenter }
                    .minByOrNull { slotCenters[it] }
                projectedCenter < candidateCenter -> slotCenters.indices
                    .filter { slotCenters[it] < candidateCenter }
                    .maxByOrNull { slotCenters[it] }
                else -> null
            } ?: break
            val crossed = if (projectedCenter > candidateCenter) {
                projectedCenter > slotCenters[nextIndex]
            } else {
                projectedCenter < slotCenters[nextIndex]
            }
            if (!crossed) break
            candidateIndex = nextIndex
        }
        targetIndex = candidateIndex
    }

    fun translationX(): Float = if (settling) settlingTranslation.value else distance

    fun neighbourTargetOffset(index: Int): Float = when {
        sourceIndex < targetIndex && index in (sourceIndex + 1)..targetIndex ->
            slotCenters[index - 1] - slotCenters[index]
        targetIndex < sourceIndex && index in targetIndex until sourceIndex ->
            slotCenters[index + 1] - slotCenters[index]
        else -> 0f
    }

    suspend fun beginSettling() {
        settlingTranslation.snapTo(distance)
        settling = true
    }

    suspend fun settleIntoTarget() {
        settlingTranslation.animateTo(
            targetValue = slotCenters[targetIndex] - slotCenters[sourceIndex],
            animationSpec = tween(TAB_REORDER_ANIMATION_MILLIS),
        )
    }

    suspend fun returnToSource() {
        targetIndex = sourceIndex
        settlingTranslation.animateTo(
            targetValue = 0f,
            animationSpec = tween(TAB_REORDER_ANIMATION_MILLIS),
        )
    }

    companion object {
        fun start(
            conversationId: Conversation.Id,
            order: List<Conversation.Id>,
            slotCenters: List<Float>,
        ): ConversationTabReorderState {
            require(order.size == slotCenters.size) { "Conversation tab order and slots must have equal sizes" }
            val sourceIndex = order.indexOf(conversationId)
            require(sourceIndex >= 0) { "Dragged conversation tab is missing from the displayed order" }
            return ConversationTabReorderState(
                conversationId = conversationId,
                originalOrder = order,
                slotCenters = slotCenters,
                sourceIndex = sourceIndex,
            )
        }
    }
}

internal suspend fun PointerInputScope.detectConversationTabHorizontalDragGestures(
    minimumDragDistance: Float,
    onDragStart: (Offset) -> Boolean,
    onHorizontalDrag: (PointerInputChange, Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
) {
    require(minimumDragDistance > 0f) { "Conversation tab drag distance must be positive" }
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var previousPosition = down.position
        var dragging = false
        var finished = false
        try {
            while (true) {
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                if (change == null) {
                    if (dragging) onDragCancel()
                    finished = true
                    break
                }
                if (!change.pressed) {
                    if (dragging) onDragEnd()
                    finished = true
                    break
                }

                val eventDeltaX = change.position.x - previousPosition.x
                previousPosition = change.position
                if (!dragging) {
                    val distanceFromDownX = change.position.x - down.position.x
                    if (abs(distanceFromDownX) < minimumDragDistance) continue
                    dragging = onDragStart(down.position)
                    if (!dragging) {
                        finished = true
                        break
                    }
                    change.consume()
                    onHorizontalDrag(change, distanceFromDownX)
                } else {
                    change.consume()
                    onHorizontalDrag(change, eventDeltaX)
                }
            }
        } finally {
            if (dragging && !finished) onDragCancel()
        }
    }
}

@Composable
internal fun rememberConversationTabOffset(target: Float, animate: Boolean): State<Float> =
    animateFloatAsState(
        targetValue = target,
        animationSpec = if (animate) tween(TAB_REORDER_ANIMATION_MILLIS) else snap(),
        label = "conversation-tab-offset",
    )
