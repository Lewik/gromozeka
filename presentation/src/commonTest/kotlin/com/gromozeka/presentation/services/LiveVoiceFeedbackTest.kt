package com.gromozeka.presentation.services

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.remote.protocol.LiveVoiceTextKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class LiveVoiceFeedbackTest {
    @Test
    fun `full quiet context survives UTF8 splitting`() {
        val text = "Оператор: ${"ответ 🧩\n".repeat(386)}"
        val parts = text.liveContextParts()
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.encodeToByteArray().size <= 400 })
        assertEquals(text, parts.joinToString(""))
    }

    @Test
    fun `only visible Operator output travels from the bound thread and incremental repeats are not echoed`() {
        val conversation = Conversation.Id("operator")
        val thread = Conversation.Thread.Id("bound")
        val output = LiveOperatorOutput(thread)
        fun event(text: String, history: Conversation.Thread.Id = thread) = ConversationRuntimeEvent.MessageEmitted(
            conversationId = conversation,
            taskId = null,
            message = Conversation.Message(
                id = Conversation.Message.Id("progress"),
                conversationId = conversation,
                role = Conversation.Message.Role.ASSISTANT,
                author = Conversation.Message.Author.Agent(RuntimeCatalogTemplateDefaults.operatorAgentId, "Оператор"),
                content = listOf(Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText(text))),
                createdAt = Instant.parse("2026-12-25T00:00:00Z"),
            ),
            historyThreadId = history,
            hasMoreContent = true,
        )
        assertNull(output.newText(event("Not our thread", Conversation.Thread.Id("other"))))
        assertEquals("Оператор написал:\nChecking", output.newText(event("Checking")))
        assertEquals("Оператор продолжил:\n the result", output.newText(event("Checking the result")))
        assertNull(output.newText(event("Checking the result")))
    }

    @Test
    fun `a delegation consumes one staged caller transcript without replaying earlier instructions`() {
        val transcript = LiveVoiceTranscript()
        assertNull(transcript.append(LiveVoiceTextKind.CALLER_TRANSCRIPT, "Open", 0, 330))
        assertNull(transcript.append(LiveVoiceTextKind.CALLER_TRANSCRIPT, " it", 330, 430))
        assertEquals("Open it", transcript.flush()?.text)
        assertNull(transcript.takeCallerForDelegation(0L - 1))
        assertEquals("Open it", transcript.takeCallerForDelegation(500))
        assertNull(transcript.takeCallerForDelegation(800))
        transcript.append(LiveVoiceTextKind.CALLER_TRANSCRIPT, "Later", 1_000, 1_300)
        assertNull(transcript.takeCallerForDelegation(900))
        assertEquals("Later", transcript.takeCallerForDelegation(1_500))
    }
}
