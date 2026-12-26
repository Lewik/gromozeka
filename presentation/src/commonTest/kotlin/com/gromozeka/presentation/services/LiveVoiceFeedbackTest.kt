package com.gromozeka.presentation.services

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults
import com.gromozeka.domain.model.User
import com.gromozeka.domain.service.ConversationRuntimeCompletion
import com.gromozeka.domain.service.ConversationRuntimeEvent
import com.gromozeka.domain.service.ConversationRuntimeTask
import com.gromozeka.domain.service.ConversationRuntimeTurnId
import com.gromozeka.remote.protocol.LiveVoiceTextKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
        val feedback = LiveOperatorFeedback(conversation)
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
        assertNull(feedback.onEvent(event("Not our conversation", source = otherConversation)))
        assertNull(feedback.onEvent(event("Voice echo", author = Conversation.Message.Author.Runtime("Связной"))))
        assertEquals("Оператор написал:\nChecking", feedback.onEvent(event("Checking"))?.text)
        assertNull(feedback.onEvent(event("Checking", compacted)))
        assertEquals("Оператор продолжил:\n the result", feedback.onEvent(event("Checking the result", compacted))?.text)
        assertNull(feedback.onEvent(event("Checking the result", edited)))
        assertEquals("Оператор написал:\nDone", feedback.onEvent(event("Done", edited, messageId = "final"))?.text)
    }

    @Test
    fun `a new turn routes its child model reply to the submitted delegation`() {
        val conversation = Conversation.Id("operator")
        val turn = ConversationRuntimeTurnId("submitted-message")
        val feedback = LiveOperatorFeedback(conversation)
        feedback.registerDelegation(Conversation.Message.Id("submitted-message"), "live-1")

        assertNull(feedback.onEvent(turnMessage(conversation, turn, "submitted-message", "submitted-message", fromOperator = false)))
        val reply = assertNotNull(feedback.onEvent(turnMessage(conversation, turn, "submitted-message:llm:1", "reply")))
        assertEquals(listOf("live-1"), reply.delegationIds)
        assertEquals("Оператор написал:\nDone", reply.text)
    }

    @Test
    fun `steer gets replies from the receiving turn only after it actually joins that turn`() {
        val conversation = Conversation.Id("operator")
        val turn = ConversationRuntimeTurnId("already-running")
        val feedback = LiveOperatorFeedback(conversation)
        feedback.registerDelegation(Conversation.Message.Id("steer-message"), "live-steer")
        feedback.registerDelegation(Conversation.Message.Id("waiting-message"), "live-waiting")

        val before = assertNotNull(feedback.onEvent(turnMessage(conversation, turn, "already-running:llm:1", "old-reply")))
        assertTrue(before.delegationIds.isEmpty())
        assertNull(feedback.onEvent(turnMessage(conversation, turn, "already-running:tool:1", "steer-message", fromOperator = false)))
        val after = assertNotNull(feedback.onEvent(turnMessage(conversation, turn, "already-running:llm:2", "new-reply")))
        assertEquals(listOf("live-steer"), after.delegationIds)
    }

    @Test
    fun `a model failure without any Operator text goes only to delegations in that turn once`() {
        val conversation = Conversation.Id("operator")
        val turn = ConversationRuntimeTurnId("already-running")
        val feedback = LiveOperatorFeedback(conversation)
        feedback.registerDelegation(Conversation.Message.Id("steer-message"), "live-steer")
        feedback.registerDelegation(Conversation.Message.Id("waiting-message"), "live-waiting")
        feedback.onEvent(turnMessage(conversation, turn, "already-running:tool:1", "steer-message", fromOperator = false))
        val failure = ConversationRuntimeEvent.AgentTurnFailed(
            conversation, turn, ConversationRuntimeTask.Id("already-running:llm:2"), ConversationRuntimeCompletion.Reason.MODEL_ERROR,
        )

        assertNull(feedback.onEvent(failure.copy(conversationId = Conversation.Id("other"))))
        assertEquals(
            LiveOperatorFeedback.Update("Запрос к модели Оператора завершился ошибкой.", listOf("live-steer")),
            feedback.onEvent(failure),
        )
        assertNull(feedback.onEvent(failure))
    }

    @Test
    fun `a failure after a complete reply reaches only the next steer in the same turn`() {
        val conversation = Conversation.Id("operator")
        val turn = ConversationRuntimeTurnId("receiving-turn")
        val feedback = LiveOperatorFeedback(conversation)
        val requestA = Conversation.Message.Id("request-a")
        val requestB = Conversation.Message.Id("request-b")
        feedback.registerDelegation(requestA, "live-a")
        feedback.registerDelegation(requestB, "live-b")

        val completedStep = ConversationRuntimeTask.Id("reply-step")
        assertNull(feedback.onEvent(turnMessage(conversation, turn, "submission-a", requestA.value, fromOperator = false)))
        assertEquals(listOf("live-a"), feedback.onEvent(turnMessage(conversation, turn, completedStep.value, "reply-a"))?.delegationIds)
        assertNull(feedback.onEvent(ConversationRuntimeEvent.AgentResponseCompleted(conversation, turn, completedStep)))
        assertTrue(feedback.awaitsDelivery(requestB))
        assertNull(feedback.onEvent(turnMessage(conversation, turn, completedStep.value, requestB.value, fromOperator = false)))

        val failure = ConversationRuntimeEvent.AgentTurnFailed(
            conversation, turn, ConversationRuntimeTask.Id("next-model-step"), ConversationRuntimeCompletion.Reason.MODEL_ERROR,
        )
        assertEquals(listOf("live-b"), feedback.onEvent(failure)?.delegationIds)
        assertNull(feedback.onEvent(failure))
    }

    @Test
    fun `intermediate text does not close a delegation before a tool or model failure`() {
        val conversation = Conversation.Id("operator")
        val turn = ConversationRuntimeTurnId("receiving-turn")
        val feedback = LiveOperatorFeedback(conversation)
        val request = Conversation.Message.Id("request")
        feedback.registerDelegation(request, "live-request")
        assertNull(feedback.onEvent(turnMessage(conversation, turn, "submission", request.value, fromOperator = false)))
        assertEquals(listOf("live-request"), feedback.onEvent(turnMessage(conversation, turn, "step-one", "progress"))?.delegationIds)

        val failure = ConversationRuntimeEvent.AgentTurnFailed(
            conversation, turn, ConversationRuntimeTask.Id("step-two"), ConversationRuntimeCompletion.Reason.MODEL_ERROR,
        )
        assertEquals(listOf("live-request"), feedback.onEvent(failure)?.delegationIds)
    }

    @Test
    fun `a failure before a delegation enters history must identify its submission task`() {
        val conversation = Conversation.Id("operator")
        val feedback = LiveOperatorFeedback(conversation)
        val messageId = Conversation.Message.Id("unstarted-message")
        feedback.registerDelegation(messageId, "live-unstarted")
        assertTrue(feedback.awaitsDelivery(messageId))
        val failed = ConversationRuntimeEvent.AgentTurnFailed(
            conversation, ConversationRuntimeTurnId("unstarted-message"), ConversationRuntimeTask.Id("unstarted-message"),
            ConversationRuntimeCompletion.Reason.DELIVERY_FAILED,
        )

        assertNull(feedback.onEvent(failed.copy(taskId = ConversationRuntimeTask.Id("another-task"))))
        assertEquals(listOf("live-unstarted"), feedback.onEvent(failed)?.delegationIds)
        assertFalse(feedback.awaitsDelivery(messageId))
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

    private fun turnMessage(
        conversationId: Conversation.Id,
        turnId: ConversationRuntimeTurnId,
        taskId: String,
        messageId: String,
        fromOperator: Boolean = true,
    ) = ConversationRuntimeEvent.MessageEmitted(
        conversationId = conversationId,
        taskId = ConversationRuntimeTask.Id(taskId),
        turnId = turnId,
        message = Conversation.Message(
            id = Conversation.Message.Id(messageId),
            conversationId = conversationId,
            role = if (fromOperator) Conversation.Message.Role.ASSISTANT else Conversation.Message.Role.USER,
            author = if (fromOperator) Conversation.Message.Author.Agent(RuntimeCatalogTemplateDefaults.operatorAgentId, "Оператор")
            else Conversation.Message.Author.User(User.Id("user"), "User"),
            content = if (fromOperator) listOf(Conversation.Message.ContentItem.AssistantMessage(Conversation.Message.StructuredText("Done")))
            else listOf(Conversation.Message.ContentItem.UserMessage("A request")),
            createdAt = Instant.parse("2026-12-25T00:00:00Z"),
        ),
    )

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
