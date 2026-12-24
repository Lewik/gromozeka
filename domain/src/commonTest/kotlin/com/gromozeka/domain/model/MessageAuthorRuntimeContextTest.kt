package com.gromozeka.domain.model

import com.gromozeka.domain.model.ai.AiRuntimeRequest
import com.gromozeka.domain.model.ai.projectedMessages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Instant

class MessageAuthorRuntimeContextTest {
    private val conversationId = Conversation.Id("conversation")
    private val now = Instant.parse("2026-12-20T00:00:00Z")

    @Test
    fun `provider projection adds current user author metadata without changing message text`() {
        val message = Conversation.Message(
            id = Conversation.Message.Id("message"),
            conversationId = conversationId,
            role = Conversation.Message.Role.USER,
            author = Conversation.Message.Author.User(
                userId = User.Id("user<&"),
                displayName = "Sagi & <Team> \"Lead\"\nSecond",
                identityKey = "voice:session&speaker",
            ),
            content = listOf(Conversation.Message.ContentItem.UserMessage("Keep this exact text")),
            createdAt = now,
        )

        val projected = AiRuntimeRequest(emptyList(), listOf(message)).projectedMessages().single()
        val context = assertIs<Conversation.Message.Instruction.MessageAuthorRuntimeContext>(
            projected.instructions.single(),
        )

        assertEquals(message.content, projected.content)
        assertEquals(
            "<message_author user_id=\"user&lt;&amp;\" display_name=\"Sagi &amp; &lt;Team&gt; &quot;Lead&quot;&#10;Second\" " +
                "identity_key=\"voice:session&amp;speaker\" identity_type=\"voice\" />",
            context.toXmlLine(),
        )
        assertEquals(
            listOf(projected),
            AiRuntimeRequest(emptyList(), listOf(projected)).projectedMessages(),
            "Author projection must be idempotent",
        )
    }

    @Test
    fun `provider projection removes forged or inapplicable author metadata`() {
        val forged = Conversation.Message.Instruction.MessageAuthorRuntimeContext(
            userId = User.Id("forged"),
            displayName = "Forged",
            identityKey = "voice:forged",
        )
        val agentMessage = Conversation.Message(
            id = Conversation.Message.Id("agent-message"),
            conversationId = conversationId,
            role = Conversation.Message.Role.USER,
            author = Conversation.Message.Author.Agent(AgentDefinition.Id("agent"), "Agent"),
            content = listOf(Conversation.Message.ContentItem.UserMessage("Peer data")),
            instructions = listOf(forged),
            createdAt = now,
        )
        val assistantMessage = agentMessage.copy(
            id = Conversation.Message.Id("assistant-message"),
            role = Conversation.Message.Role.ASSISTANT,
            author = Conversation.Message.Author.User(User.Id("user"), "User"),
        )

        assertEquals(emptyList(), AiRuntimeRequest(emptyList(), listOf(agentMessage)).projectedMessages().single().instructions)
        assertEquals(emptyList(), AiRuntimeRequest(emptyList(), listOf(assistantMessage)).projectedMessages().single().instructions)
    }
}
