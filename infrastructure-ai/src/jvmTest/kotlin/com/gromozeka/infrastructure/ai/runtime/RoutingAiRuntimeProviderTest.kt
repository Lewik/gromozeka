package com.gromozeka.infrastructure.ai.runtime

import com.gromozeka.domain.model.AiProvider
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.ai.*
import com.gromozeka.domain.service.AiRuntime
import com.gromozeka.domain.service.ResolvedAiRuntime
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RoutingAiRuntimeProviderTest {
    @Test
    fun appliesModelDefaultsWhenCallOptionsAreAbsent() {
        val defaults = AiModelConfiguration.DefaultParameters(
            maxOutputTokens = 8192,
            reasoning = AiReasoningConfig(effort = AiReasoningEffort.MAX),
        )

        val request = request().withModelDefaults(defaults)

        assertEquals(8192, request.options.maxOutputTokens)
        assertEquals(AiReasoningEffort.MAX, request.options.reasoning?.effort)
    }

    @Test
    fun preservesExplicitCallOptionsOverModelDefaults() {
        val defaults = AiModelConfiguration.DefaultParameters(
            maxOutputTokens = 8192,
            reasoning = AiReasoningConfig(effort = AiReasoningEffort.MAX),
        )
        val explicitReasoning = AiReasoningConfig(effort = AiReasoningEffort.LOW)

        val request = request(
            options = AiRuntimeOptions(
                maxOutputTokens = 1024,
                reasoning = explicitReasoning,
            )
        ).withModelDefaults(defaults)

        assertEquals(1024, request.options.maxOutputTokens)
        assertEquals(explicitReasoning, request.options.reasoning)
    }

    @Test
    fun `routing adds author metadata to portable and Claude Code requests`() = runBlocking {
        for (kind in listOf(AiConnection.Kind.OPENAI_COMPATIBLE, AiConnection.Kind.CLAUDE_CODE)) {
            val connection = when (kind) {
                AiConnection.Kind.OPENAI_COMPATIBLE -> AiConnection.OpenAiCompatible(
                    AiConnection.Id("connection"),
                    "Connection",
                    baseUrl = "https://example.invalid/api/llm",
                )
                AiConnection.Kind.CLAUDE_CODE -> AiConnection.ClaudeCode(
                    AiConnection.Id("connection"),
                    "Connection",
                    executionTarget = AiExecutionTarget.Worker("worker"),
                )
                else -> error("Unsupported fixture kind")
            }
            val configuration = AiModelConfiguration(
                AiModelConfiguration.Id("configuration"),
                connection.id,
                "model",
                "Model",
            )
            val spec = AiModelSpec(
                id = "model",
                provider = if (kind == AiConnection.Kind.CLAUDE_CODE) AiProvider.ANTHROPIC else AiProvider.CUSTOM,
                capabilities = setOf(AiModelCapability.TEXT_GENERATION),
                limits = AiModelSpec.Limits(AiModelSpec.Limits.TextGeneration(100_000, 32_000)),
            )
            var observed: AiRuntimeRequest? = null
            val backend = object : AiRuntimeBackend {
                override fun supports(connectionKind: AiConnection.Kind) = connectionKind == kind
                override fun createRuntime(runtime: ResolvedAiRuntime, workspaceRootPath: String?): AiRuntime =
                    object : AiRuntime {
                        override suspend fun call(request: AiRuntimeRequest): AiRuntimeResponse {
                            observed = request
                            return AiRuntimeResponse(emptyList(), outcome = AiStepOutcome.COMPLETE)
                        }

                        override fun stream(request: AiRuntimeRequest): Flow<AiRuntimeResponse> =
                            flowOf(AiRuntimeResponse(emptyList(), outcome = AiStepOutcome.COMPLETE))
                    }
            }
            val message = Conversation.Message(
                id = Conversation.Message.Id("message"),
                conversationId = Conversation.Id("conversation"),
                role = Conversation.Message.Role.USER,
                author = Conversation.Message.Author.User(User.Id("user"), "Sagi", "voice:identity"),
                content = listOf(Conversation.Message.ContentItem.UserMessage("Hello")),
                createdAt = kotlin.time.Instant.parse("2026-12-20T00:00:00Z"),
            )

            RoutingAiRuntimeProvider(listOf(backend))
                .getRuntime(ResolvedAiRuntime(connection, configuration, spec), null)
                .call(AiRuntimeRequest(emptyList(), listOf(message)))

            val context = assertIs<Conversation.Message.Instruction.MessageAuthorRuntimeContext>(
                observed!!.messages.single().instructions.single(),
                kind.name,
            )
            assertEquals(User.Id("user"), context.userId, kind.name)
            assertEquals("voice:identity", context.identityKey, kind.name)
        }
    }

    private fun request(options: AiRuntimeOptions = AiRuntimeOptions()) =
        AiRuntimeRequest(
            systemPrompts = emptyList(),
            messages = emptyList(),
            options = options,
        )
}
