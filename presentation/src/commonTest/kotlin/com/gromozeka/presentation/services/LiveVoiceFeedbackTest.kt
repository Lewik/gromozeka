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
    fun `Operator output follows the conversation across history versions without replaying old text`() {
        val conversation = Conversation.Id("operator")
        val otherConversation = Conversation.Id("other-operator-conversation")
        val initial = Conversation.Thread.Id("initial")
        val compacted = Conversation.Thread.Id("compacted")
        val edited = Conversation.Thread.Id("edited")
        val output = LiveOperatorOutput(conversation)
        fun event(
            text: String,
            history: Conversation.Thread.Id = initial,
            source: Conversation.Id = conversation,
            messageId: String = "progress",
            author: Conversation.Message.Author = Conversation.Message.Author.Agent(RuntimeCatalogTemplateDefaults.operatorAgentId, "Оператор"),
        ) = ConversationRuntimeEvent.MessageEmitted(
            conversationId = source,
            taskId = null,
            message = Conversation.Message(
                id = Conversation.Message.Id(messageId),
                conversationId = source,
                role = Conversation.Message.Role.ASSISTANT,
                author = author,
                content = listOf(Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText(text))),
                createdAt = Instant.parse("2026-12-25T00:00:00Z"),
            ),
            historyThreadId = history,
            hasMoreContent = true,
        )
        assertNull(output.newText(event("Not our conversation", source = otherConversation)))
        assertNull(output.newText(event("Voice echo", author = Conversation.Message.Author.Runtime("Связной"))))
        assertEquals("Оператор написал:\nChecking", output.newText(event("Checking")))
        assertNull(output.newText(event("Checking", compacted)))
        assertEquals("Оператор продолжил:\n the result", output.newText(event("Checking the result", compacted)))
        assertNull(output.newText(event("Checking the result", edited)))
        assertEquals("Оператор написал:\nDone", output.newText(event("Done", edited, messageId = "final")))
    }

    @Test
    fun `delegation carries the full instruction even when Live speaks over it`() {
        val transcript = LiveVoiceTranscript()
        val caller = LiveVoiceTextKind.CALLER_TRANSCRIPT
        val live = LiveVoiceTextKind.LIVE_TRANSCRIPT
        transcript.append(caller, "Не меняй файл,", 0, 600)
        transcript.append(live, "Угу.", 580, 740)
        transcript.append(caller, " покажи только превью.", 680, 1_400)

        // The ongoing Operator turn gets the delegation before queued transcripts.
        assertEquals("Не меняй файл, покажи только превью.", transcript.takeCallerForDelegation(1_500))
        assertNull(transcript.takeCallerForDelegation(1_500))
        val remaining = transcript.flushRemaining().single()
        assertEquals(live, remaining.kind)
        assertEquals("Угу.", remaining.text)
    }

    @Test
    fun `an idle history flush does not cut adjacent caller speech out of the delegation`() {
        val transcript = LiveVoiceTranscript()
        val caller = LiveVoiceTextKind.CALLER_TRANSCRIPT
        transcript.append(caller, "Не меняй файл,", 0, 600)
        assertEquals("Не меняй файл,", transcript.flush(caller)?.text)

        transcript.append(caller, " покажи только превью.", 1_500, 2_200)
        assertEquals("Не меняй файл, покажи только превью.", transcript.takeCallerForDelegation(2_300))
        assertNull(transcript.flush(caller))
    }

    @Test
    fun `a pause above the utterance gap keeps the previous request separate`() {
        val transcript = LiveVoiceTranscript()
        val caller = LiveVoiceTextKind.CALLER_TRANSCRIPT
        transcript.append(caller, "Покажи календарь.", 0, 600)
        val earlier = transcript.append(caller, "Открой отчёт.", 1_501, 2_000)

        assertEquals("Покажи календарь.", earlier?.text)
        assertEquals("Открой отчёт.", transcript.takeCallerForDelegation(2_100))
    }

    @Test
    fun `a delegation consumes one staged caller transcript without replaying earlier instructions`() {
        val transcript = LiveVoiceTranscript()
        assertNull(transcript.append(LiveVoiceTextKind.CALLER_TRANSCRIPT, "Open", 0, 330))
        assertNull(transcript.append(LiveVoiceTextKind.CALLER_TRANSCRIPT, " it", 330, 430))
        assertEquals("Open it", transcript.flush(LiveVoiceTextKind.CALLER_TRANSCRIPT)?.text)
        assertNull(transcript.takeCallerForDelegation(0L - 1))
        assertEquals("Open it", transcript.takeCallerForDelegation(500))
        assertNull(transcript.takeCallerForDelegation(800))
        transcript.append(LiveVoiceTextKind.CALLER_TRANSCRIPT, "Later", 1_000, 1_300)
        assertNull(transcript.takeCallerForDelegation(900))
        assertEquals("Later", transcript.takeCallerForDelegation(1_500))
    }
}
