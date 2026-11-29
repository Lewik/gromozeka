package com.gromozeka.presentation.ui

import com.gromozeka.domain.model.Conversation
import kotlin.test.Test
import kotlin.test.assertEquals

class ConversationTabReorderTest {
    private val first = Conversation.Id("first")
    private val second = Conversation.Id("second")
    private val third = Conversation.Id("third")
    private val order = listOf(first, second, third)

    @Test
    fun `drag follows the pointer while neighbours shift between fixed slots`() {
        val state = ConversationTabReorderState.start(first, order, listOf(100f, 200f, 300f))

        state.dragBy(99f)
        assertEquals(0, state.targetIndex)
        assertEquals(99f, state.translationX())
        assertEquals(0f, state.neighbourTargetOffset(1))

        state.dragBy(2f)
        assertEquals(1, state.targetIndex)
        assertEquals(101f, state.translationX())
        assertEquals(-100f, state.neighbourTargetOffset(1))

        state.dragBy(100f)
        assertEquals(2, state.targetIndex)
        assertEquals(201f, state.translationX())
        assertEquals(-100f, state.neighbourTargetOffset(1))
        assertEquals(-100f, state.neighbourTargetOffset(2))
    }

    @Test
    fun `physical slot centers preserve reorder direction in rtl layouts`() {
        val state = ConversationTabReorderState.start(first, order, listOf(300f, 200f, 100f))

        state.dragBy(-201f)

        assertEquals(2, state.targetIndex)
        assertEquals(-201f, state.translationX())
        assertEquals(100f, state.neighbourTargetOffset(1))
        assertEquals(100f, state.neighbourTargetOffset(2))
    }
}
