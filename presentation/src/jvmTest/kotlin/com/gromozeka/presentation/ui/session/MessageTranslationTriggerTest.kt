package com.gromozeka.presentation.ui.session

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
class MessageTranslationTriggerTest {
    @Test
    fun visibleEffectRestartsForChangedContextAndCancelsWhenTheMessageHides() = runDesktopComposeUiTest {
        val request = mutableStateOf(listOf(translationRequest("prefix-1")))
        var starts = 0
        var cancellations = 0
        setContent {
            MaterialTheme {
                VisibleMessageTranslationEffects(request.value) { _, _, _, _, _, _ ->
                    starts += 1
                    try {
                        awaitCancellation()
                    } finally {
                        cancellations += 1
                    }
                }
            }
        }

        waitUntil { starts == 1 }
        runOnIdle { request.value = listOf(translationRequest("prefix-2")) }
        waitUntil { starts == 2 && cancellations == 1 }

        runOnIdle { request.value = emptyList() }
        waitUntil { cancellations == 2 }
    }

    private fun translationRequest(contextRevision: String): VisibleMessageTranslationRequest {
        val now = Instant.parse("2026-12-21T15:00:00Z")
        val conversation = Conversation(
            id = Conversation.Id("conversation"),
            projectId = Project.Id("project"),
            participants = setOf(
                Conversation.Participant.User(User.Id("user")),
                Conversation.Participant.Agent(AgentDefinition.Id("agent")),
            ),
            currentThread = Conversation.Thread.Id("thread"),
            createdAt = now,
            updatedAt = now,
        )
        val message = Conversation.Message(
            id = Conversation.Message.Id("translation-target"),
            conversationId = conversation.id,
            role = Conversation.Message.Role.USER,
            content = listOf(Conversation.Message.ContentItem.UserMessage("She approved it.")),
            createdAt = now,
        )
        return VisibleMessageTranslationRequest(
            conversationId = conversation.id,
            threadId = conversation.currentThread,
            message = message,
            agentDefinitionId = AgentDefinition.Id("agent"),
            targetLanguage = "ru",
            contextRevision = contextRevision,
        )
    }
}
